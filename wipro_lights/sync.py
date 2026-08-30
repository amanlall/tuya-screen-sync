"""The screen-sync loop: capture -> extract -> smooth -> threshold -> send."""

from __future__ import annotations

import threading
import time
from collections.abc import Callable
from dataclasses import dataclass, field

from .bulb import BulbController
from .capture import ScreenCapturer
from .colour import RGB, distance, luminance, rgb_to_hex
from .extract import extract


@dataclass
class SyncSettings:
    monitor: int = 1
    mode: str = "dominant"
    # Deliberately conservative. Tuya bulbs get sluggish or drop their socket
    # when flooded, so this starts low and is meant to be tuned upward while
    # watching for dropped commands.
    fps: float = 5.0
    # Exponential smoothing factor. Lower is calmer; 1.0 disables smoothing.
    alpha: float = 0.35
    # Skip the send entirely below this perceptual distance (0-100 scale).
    # On a static screen this drops network traffic to almost nothing.
    threshold: float = 2.0
    stride: int = 8
    backend: str = "auto"
    brightness_follow: bool = False
    min_brightness: float = 25.0


@dataclass
class SyncStats:
    frames: int = 0
    sends: int = 0
    skips: int = 0
    errors: int = 0
    # Reset on every success. A run of failures means the bulb has gone away
    # rather than that one packet was unlucky.
    consecutive_errors: int = 0
    capture_ms: list[float] = field(default_factory=list)

    def summary(self) -> str:
        avg_capture = (
            sum(self.capture_ms) / len(self.capture_ms) if self.capture_ms else 0.0
        )
        return (
            f"frames={self.frames} sends={self.sends} skips={self.skips} "
            f"errors={self.errors} avg_capture={avg_capture:.1f}ms"
        )


class ScreenSync:
    """Drives a bulb from the screen contents until stopped.

    Safe to run on a background thread; stop() is thread-safe and the loop
    always restores the bulb's original colour on the way out.
    """

    def __init__(
        self,
        bulb: BulbController,
        settings: SyncSettings,
        on_colour: Callable[[RGB], None] | None = None,
        on_failure: Callable[[], None] | None = None,
        max_consecutive_errors: int = 12,
    ) -> None:
        self.bulb = bulb
        self.settings = settings
        self.on_colour = on_colour
        # Somewhere to report that the connection looks dead, so a long-running
        # tray app can reconnect instead of spinning on a broken socket.
        self.on_failure = on_failure
        self.max_consecutive_errors = max_consecutive_errors
        self.stats = SyncStats()
        self._stop = threading.Event()
        self._smoothed: tuple[float, float, float] | None = None
        self._last_sent: RGB | None = None
        self._last_brightness: float | None = None

    def stop(self) -> None:
        self._stop.set()

    @property
    def running(self) -> bool:
        return not self._stop.is_set()

    def _smooth(self, target: RGB) -> RGB:
        """Blend toward the target so the light eases rather than strobes."""
        alpha = self.settings.alpha
        if self._smoothed is None:
            self._smoothed = (float(target[0]), float(target[1]), float(target[2]))
        else:
            self._smoothed = tuple(
                alpha * new + (1 - alpha) * old
                for new, old in zip(target, self._smoothed)
            )
        return (
            int(round(self._smoothed[0])),
            int(round(self._smoothed[1])),
            int(round(self._smoothed[2])),
        )

    def _maybe_follow_brightness(self, raw: RGB) -> None:
        """Track screen luminance with bulb brightness, if enabled.

        Brightness is a separate datapoint write, so sending it every frame
        would double the command rate for a barely visible benefit. Only
        meaningful changes are pushed.
        """
        if not self.settings.brightness_follow:
            return
        target = self.settings.min_brightness + luminance(raw) * (
            100 - self.settings.min_brightness
        )
        if self._last_brightness is None or abs(target - self._last_brightness) > 8:
            try:
                self.bulb.set_brightness_percent(target, nowait=True)
                self._last_brightness = target
            except Exception:  # noqa: BLE001 - a dropped frame must not kill the loop
                self.stats.errors += 1

    def run(self, *, verbose: bool = False) -> SyncStats:
        capturer = ScreenCapturer(
            self.settings.monitor, self.settings.stride, self.settings.backend
        )
        interval = 1.0 / max(0.1, self.settings.fps)

        # Remember where the bulb started so Ctrl+C leaves the room as it was.
        original: RGB | None = None
        try:
            original = tuple(self.bulb.device.colour_rgb())  # type: ignore[arg-type]
        except Exception:  # noqa: BLE001 - not worth failing over
            pass

        self.bulb.ensure_colour_mode()
        if verbose:
            print(
                f"Syncing monitor {self.settings.monitor} | mode={self.settings.mode}"
                f" | {self.settings.fps}fps | capture={capturer.active_backend}"
                f" | Ctrl+C to stop\n"
            )

        try:
            while self.running:
                cycle_start = time.perf_counter()

                try:
                    frame = capturer.grab()
                    raw = extract(frame, self.settings.mode)
                    self.stats.capture_ms.append(
                        (time.perf_counter() - cycle_start) * 1000
                    )
                    self.stats.frames += 1
                except Exception as exc:  # noqa: BLE001
                    self.stats.errors += 1
                    if verbose:
                        print(f"capture failed: {exc}")
                    self._stop.wait(interval)
                    continue

                colour = self._smooth(raw)

                if (
                    self._last_sent is not None
                    and distance(colour, self._last_sent) < self.settings.threshold
                ):
                    self.stats.skips += 1
                else:
                    try:
                        self.bulb.set_rgb(colour, nowait=True)
                        self._last_sent = colour
                        self.stats.sends += 1
                        self.stats.consecutive_errors = 0
                        if self.on_colour:
                            self.on_colour(colour)
                        if verbose:
                            print(
                                f"\r{rgb_to_hex(colour)} {str(colour):<18} "
                                f"{self.stats.summary()}",
                                end="",
                                flush=True,
                            )
                    except Exception as exc:  # noqa: BLE001
                        self.stats.errors += 1
                        self.stats.consecutive_errors += 1
                        if verbose:
                            print(f"\nsend failed: {exc}")
                        if self.stats.consecutive_errors >= self.max_consecutive_errors:
                            self._stop.set()
                            if self.on_failure:
                                self.on_failure()
                            break

                self._maybe_follow_brightness(raw)

                elapsed = time.perf_counter() - cycle_start
                self._stop.wait(max(0.0, interval - elapsed))
        finally:
            capturer.close()
            if original:
                with_suppressed_errors(lambda: self.bulb.set_rgb(original))
            if verbose:
                print(f"\n\nStopped. {self.stats.summary()}")

        return self.stats


def with_suppressed_errors(fn: Callable[[], object]) -> None:
    """Run a best-effort cleanup action, ignoring any failure."""
    try:
        fn()
    except Exception:  # noqa: BLE001
        pass
