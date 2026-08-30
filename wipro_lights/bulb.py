"""The hardware layer: a friendly wrapper around tinytuya's BulbDevice.

Everything that knows about DPS codes, protocol versions and socket tuning
lives here, so the rest of the package can just say "make it orange".
"""

from __future__ import annotations

import time
from contextlib import suppress

import tinytuya

from .colour import RGB, clamp, rgb_to_hex
from .config import VALID_VERSIONS, BulbConfig

# Tuya datapoint ids for a colour bulb (protocol 3.3+ "v2" layout).
DP_SWITCH = "20"
DP_MODE = "21"
DP_BRIGHTNESS = "22"
DP_COLOURTEMP = "23"
DP_COLOUR = "24"


class BulbError(RuntimeError):
    """Raised when the bulb cannot be reached or rejects a command."""


class BulbController:
    """Connects to one Tuya bulb over the LAN and sets its colour."""

    def __init__(
        self,
        config: BulbConfig,
        *,
        verbose: bool = False,
        timeout: float = 3.0,
        retries: int = 2,
    ) -> None:
        self.config = config
        self.verbose = verbose
        # Setup/probing wants short, single-shot attempts; normal use wants
        # patience. Both go through the same class, so make it configurable.
        self.timeout = timeout
        self.retries = retries
        self.version: float | None = config.version
        self._device: tinytuya.BulbDevice | None = None
        # The bulb silently ignores colour commands while in white mode, so we
        # track the mode and only pay for a switch when it actually changes.
        self._mode: str | None = None

    def _build(self, version: float) -> tinytuya.BulbDevice:
        device = tinytuya.BulbDevice(
            dev_id=self.config.device_id,
            address=self.config.ip,
            local_key=self.config.local_key,
            version=version,
        )
        # Keeping one TCP socket open is the biggest latency win: it avoids a
        # fresh handshake (and for 3.4/3.5 a key negotiation) on every command.
        device.set_socketPersistent(True)
        device.set_socketNODELAY(True)
        device.set_socketTimeout(self.timeout)
        device.set_socketRetryLimit(self.retries)
        return device

    @staticmethod
    def _is_good(status: object) -> bool:
        return isinstance(status, dict) and "dps" in status and "Error" not in status

    def connect(self) -> "BulbController":
        """Open the connection, probing for the protocol version if needed."""
        if self.version:
            versions = [self.version]
        else:
            # 3.3 and 3.4 cover the vast majority of current bulbs, so try
            # those first and auto-detection usually succeeds immediately.
            versions = [3.3, 3.4, 3.5, 3.1, 3.2]

        errors: list[str] = []
        for version in versions:
            device = self._build(version)
            try:
                status = device.status()
            except Exception as exc:  # noqa: BLE001 - probing, any failure is a miss
                errors.append(f"  v{version}: {type(exc).__name__}: {exc}")
                with suppress(Exception):
                    device.close()
                continue

            if self._is_good(status):
                self._device = device
                self.version = version
                self._mode = status["dps"].get(DP_MODE)
                if self.verbose:
                    print(f"Connected to {self.config.ip} using protocol v{version}")
                # Let tinytuya work out this bulb's DPS layout from the response.
                with suppress(Exception):
                    device.detect_bulb(status)
                return self

            errors.append(f"  v{version}: {status}")
            with suppress(Exception):
                device.close()

        raise BulbError(
            f"Could not talk to the bulb at {self.config.ip}.\n"
            + "\n".join(errors)
            + "\n\nMost likely causes:\n"
            "  - BULB_LOCAL_KEY is wrong or stale. It is regenerated every time\n"
            "    the bulb is re-paired. Re-run: python -m tinytuya wizard\n"
            "  - BULB_IP points at a different Tuya device on the network.\n"
            "  - BULB_DEVICE_ID does not match the bulb at that IP."
        )

    @property
    def device(self) -> tinytuya.BulbDevice:
        if self._device is None:
            raise BulbError("Not connected - call connect() first.")
        return self._device

    def close(self) -> None:
        if self._device is not None:
            with suppress(Exception):
                self._device.close()
            self._device = None

    def __enter__(self) -> "BulbController":
        return self.connect()

    def __exit__(self, *_exc: object) -> None:
        self.close()

    def status(self) -> dict:
        status = self.device.status()
        if not self._is_good(status):
            raise BulbError(f"Bad status response: {status}")
        self._mode = status["dps"].get(DP_MODE, self._mode)
        return status

    def describe(self) -> str:
        """Human-readable summary of the bulb's current state."""
        dps = self.status()["dps"]
        lines = [
            f"IP           : {self.config.ip}",
            f"Device id    : {self.config.device_id}",
            f"Protocol     : v{self.version}",
            f"Power        : {'on' if dps.get(DP_SWITCH) else 'off'}",
            f"Mode         : {dps.get(DP_MODE, '?')}",
            f"Brightness   : {dps.get(DP_BRIGHTNESS, '?')} (of 1000)",
            f"Colour temp  : {dps.get(DP_COLOURTEMP, '?')}",
        ]
        with suppress(Exception):
            rgb = self.device.colour_rgb()
            if rgb:
                lines.append(f"Colour       : {rgb_to_hex(tuple(rgb))} {tuple(rgb)}")
        lines.append(f"Raw DPS      : {dps}")
        return "\n".join(lines)

    def _check(self, result: object, action: str) -> None:
        if isinstance(result, dict) and "Error" in result:
            raise BulbError(f"{action} failed: {result}")

    def on(self) -> None:
        self._check(self.device.turn_on(), "turn_on")

    def off(self) -> None:
        self._check(self.device.turn_off(), "turn_off")

    def ensure_colour_mode(self) -> None:
        """Switch to colour mode if we are not already in it."""
        if self._mode != "colour":
            self._check(self.device.set_mode("colour"), "set_mode(colour)")
            self._mode = "colour"

    def set_rgb(self, rgb: RGB, *, nowait: bool = False) -> None:
        """Set the bulb colour.

        nowait=True skips waiting for the device acknowledgement. That is
        essential for screen sync: blocking on a reply caps throughput at the
        round-trip time and makes the light visibly trail the screen.
        """
        self.ensure_colour_mode()
        r, g, b = (clamp(c) for c in rgb)
        result = self.device.set_colour(r, g, b, nowait=nowait)
        if not nowait:
            self._check(result, f"set_colour({r},{g},{b})")

    def set_brightness_percent(self, percent: float, *, nowait: bool = False) -> None:
        """Set brightness as 0-100 percent. DPS 22 expects 10-1000."""
        raw = clamp(percent / 100 * 990 + 10, 10, 1000)
        result = self.device.set_value(DP_BRIGHTNESS, raw, nowait=nowait)
        if not nowait:
            self._check(result, f"set_brightness({percent}%)")

    def set_white(self, brightness: float = 100, colourtemp: float = 50) -> None:
        """Switch to white mode. Both arguments are percentages."""
        self._check(
            self.device.set_white_percentage(brightness, colourtemp), "set_white"
        )
        self._mode = "white"

    def measure_latency(self, samples: int = 10) -> dict[str, list[float]]:
        """Measure both timings that matter, in milliseconds.

        "ack" is the full round-trip waiting for the bulb to confirm, which
        tracks the quality of the WiFi link to the bulb. "send" is the cost of
        a fire-and-forget command, which is what the screen-sync loop actually
        pays per frame. The two differ by an order of magnitude, so quoting
        only the first makes a perfectly healthy local setup look broken.

        The acknowledged pass runs first, deliberately. Fire-and-forget sends
        leave unread replies queued on the socket, and a later waiting call
        picks one of those up immediately - which looks fast but is measuring
        a stale response rather than a real round-trip.
        """
        self.ensure_colour_mode()

        ack: list[float] = []
        for i in range(samples):
            rgb = ((i * 37) % 256, (i * 91) % 256, (i * 53) % 256)
            start = time.perf_counter()
            self.device.set_colour(*rgb, nowait=False)
            ack.append((time.perf_counter() - start) * 1000)

        send: list[float] = []
        for i in range(samples):
            rgb = ((i * 53) % 256, (i * 29) % 256, (i * 71) % 256)
            start = time.perf_counter()
            self.device.set_colour(*rgb, nowait=True)
            send.append((time.perf_counter() - start) * 1000)

        return {"ack": ack, "send": send}
