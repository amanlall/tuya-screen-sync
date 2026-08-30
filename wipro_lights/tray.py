"""System tray front end for screen sync.

The tray icon is drawn in whatever colour the bulb is currently showing, so a
glance at the taskbar says both that the app is alive and what it is doing. A
hollow grey ring means it cannot reach the bulb.
"""

from __future__ import annotations

import logging
import subprocess
import sys
import threading
import time
from contextlib import suppress
from dataclasses import asdict

import pystray
from PIL import Image, ImageDraw

from .bulb import BulbController, BulbError
from .capture import ScreenCapturer
from .colour import RGB
from .config import AppConfig, ConfigError, load_app_config, save_app_config
from .extract import MODES
from .sync import ScreenSync, SyncSettings

log = logging.getLogger("wipro_lights.tray")

ICON_SIZE = 64
# Repainting the tray icon costs more than a colour command and the eye cannot
# follow it at sync speed anyway, so cap it well below the update rate.
ICON_UPDATE_INTERVAL = 0.4
# Backoff between reconnection attempts. At login the network stack is often
# not ready yet, so the app must wait rather than give up the way the CLI can.
RECONNECT_DELAYS = (3, 5, 10, 20, 30, 60)


def _icon_image(rgb: RGB, connected: bool = True) -> Image.Image:
    image = Image.new("RGBA", (ICON_SIZE, ICON_SIZE), (0, 0, 0, 0))
    draw = ImageDraw.Draw(image)
    box = (4, 4, ICON_SIZE - 4, ICON_SIZE - 4)
    if connected:
        draw.ellipse(box, fill=(*rgb, 255), outline=(255, 255, 255, 120), width=3)
    else:
        draw.ellipse(box, outline=(150, 150, 150, 230), width=5)
    return image


def _settings_command() -> list[str]:
    """How to launch the settings window as a separate process.

    Tk and pystray each want to own a thread's message loop, so the settings
    window runs in its own process rather than inside the tray app.
    """
    if getattr(sys, "frozen", False):
        return [sys.executable, "--settings"]
    return [sys.executable, "-m", "wipro_lights.app", "--settings"]


class TrayApp:
    def __init__(self, config: AppConfig) -> None:
        self.config = config
        self.settings = SyncSettings(**asdict(config.sync))
        self.bulb: BulbController | None = None
        self.syncer: ScreenSync | None = None
        self.thread: threading.Thread | None = None
        self.icon: pystray.Icon | None = None
        self.colour: RGB = (255, 255, 255)
        self.connected = False
        self.status = "Starting..."
        self._last_icon_update = 0.0
        self._lock = threading.RLock()
        self._shutdown = threading.Event()
        self._settings_proc: subprocess.Popen | None = None

    # ------------------------------------------------------------------ icon

    def _refresh_icon(self) -> None:
        if not self.icon:
            return
        with suppress(Exception):  # cosmetic only; never break the app over it
            self.icon.icon = _icon_image(self.colour, self.connected)
            self.icon.title = f"Wipro Lights - {self.status}"

    def _refresh_menu(self) -> None:
        if self.icon:
            with suppress(Exception):
                self.icon.update_menu()

    def _set_status(self, status: str) -> None:
        self.status = status
        log.info(status)
        self._refresh_icon()
        self._refresh_menu()

    def _on_colour(self, rgb: RGB) -> None:
        self.colour = rgb
        now = time.monotonic()
        if now - self._last_icon_update >= ICON_UPDATE_INTERVAL:
            self._last_icon_update = now
            self._refresh_icon()

    # ------------------------------------------------------------ connection

    def _connect_worker(self) -> None:
        """Connect to the bulb, retrying with backoff until it answers."""
        attempt = 0
        while not self._shutdown.is_set():
            if not self.config.bulb.configured:
                self._set_status("Not configured - open Settings")
                return
            try:
                controller = BulbController(self.config.bulb).connect()
            except (BulbError, ConfigError) as exc:
                delay = RECONNECT_DELAYS[min(attempt, len(RECONNECT_DELAYS) - 1)]
                attempt += 1
                log.warning("Connect failed (%s); retrying in %ss", exc, delay)
                self._set_status(f"Bulb unreachable - retrying in {delay}s")
                self._shutdown.wait(delay)
                continue

            with self._lock:
                self.bulb = controller
                self.connected = True
            self._set_status(f"Connected ({self.config.bulb.ip})")
            with suppress(BulbError):
                controller.on()
            if self.config.sync_enabled:
                self.start_sync()
            else:
                self._refresh_menu()
            return

    def _begin_connect(self) -> None:
        threading.Thread(target=self._connect_worker, daemon=True).start()

    def _on_sync_failure(self) -> None:
        """Called by the sync loop when the bulb has stopped responding."""
        log.warning("Sync gave up after repeated send failures; reconnecting")
        with self._lock:
            self.connected = False
            if self.bulb:
                with suppress(Exception):
                    self.bulb.close()
            self.bulb = None
        self._set_status("Lost the bulb - reconnecting")
        self._begin_connect()

    # ------------------------------------------------------------ sync control

    @property
    def syncing(self) -> bool:
        return self.thread is not None and self.thread.is_alive()

    def start_sync(self) -> None:
        with self._lock:
            if self.syncing or self.bulb is None:
                return
            self.syncer = ScreenSync(
                self.bulb,
                self.settings,
                on_colour=self._on_colour,
                on_failure=self._on_sync_failure,
            )
            self.thread = threading.Thread(
                target=self.syncer.run, kwargs={"verbose": False}, daemon=True
            )
            self.thread.start()
        self._set_status(f"Syncing monitor {self.settings.monitor}")

    def stop_sync(self) -> None:
        with self._lock:
            if self.syncer:
                self.syncer.stop()
            thread, self.thread, self.syncer = self.thread, None, None
        if thread:
            thread.join(timeout=3)

    def toggle_sync(self) -> None:
        if self.syncing:
            self.stop_sync()
            self.config.sync_enabled = False
            self._set_status("Sync paused")
        else:
            self.config.sync_enabled = True
            self.start_sync()
        self._persist()
        self._refresh_menu()

    def _restart_if_running(self) -> None:
        """Apply a settings change, restarting the loop only if it is active."""
        if self.syncing:
            self.stop_sync()
            self.start_sync()
        self._persist()
        self._refresh_menu()

    # --------------------------------------------------------------- settings

    @staticmethod
    def _bind(setter, value):
        """Build a menu action bound to `value`.

        pystray decides how to call a callback from its argument count, and
        `co_argcount` includes parameters that have defaults. A lambda written
        as `lambda _icon, v=value: ...` therefore looks like a two-argument
        action, so pystray calls it as `action(icon, item)` and the MenuItem
        lands in `v`, replacing the default. Capturing the value in a closure
        keeps it out of the signature entirely.
        """

        def action(_icon, _item):
            setter(value)

        return action

    @staticmethod
    def _is_current(getter, value):
        """Build a `checked` predicate bound to `value`, for the same reason."""

        def checked(_item):
            return getter() == value

        return checked

    def set_mode(self, mode: str) -> None:
        if mode not in MODES:
            raise ValueError(f"unknown mode {mode!r}; expected one of {MODES}")
        self.settings.mode = mode
        self._restart_if_running()

    def set_monitor(self, index: int) -> None:
        self.settings.monitor = int(index)
        self._restart_if_running()

    def set_fps(self, fps: float) -> None:
        self.settings.fps = float(fps)
        self._restart_if_running()

    def _persist(self) -> None:
        """Store the current settings so the next login restores them."""
        for field_name, value in asdict(self.settings).items():
            if hasattr(self.config.sync, field_name):
                setattr(self.config.sync, field_name, value)
        try:
            save_app_config(self.config)
        except OSError as exc:
            log.warning("Could not save settings: %s", exc)

    def open_settings(self) -> None:
        """Launch the settings window, and adopt whatever it saves."""
        if self._settings_proc and self._settings_proc.poll() is None:
            return  # already open

        try:
            self._settings_proc = subprocess.Popen(_settings_command())
        except OSError as exc:
            log.error("Could not open settings: %s", exc)
            return

        def wait_and_reload() -> None:
            proc = self._settings_proc
            if proc is None:
                return
            proc.wait()
            self._reload_config()

        threading.Thread(target=wait_and_reload, daemon=True).start()

    def _reload_config(self) -> None:
        """Re-read settings after the settings window closes and apply them."""
        was_syncing = self.syncing
        self.stop_sync()

        previous = self.config.bulb
        self.config = load_app_config()
        self.settings = SyncSettings(**asdict(self.config.sync))

        # Reconnect only if the bulb itself changed; otherwise keep the socket.
        if self.config.bulb != previous or not self.connected:
            with self._lock:
                if self.bulb:
                    with suppress(Exception):
                        self.bulb.close()
                self.bulb = None
                self.connected = False
            self._set_status("Applying new settings")
            self._begin_connect()
        elif was_syncing or self.config.sync_enabled:
            self.start_sync()
        self._refresh_menu()

    # ------------------------------------------------------------ bulb + menu

    def bulb_on(self) -> None:
        with self._lock:
            if self.bulb:
                with suppress(BulbError):
                    self.bulb.on()

    def bulb_off(self) -> None:
        self.stop_sync()
        self.config.sync_enabled = False
        with self._lock:
            if self.bulb:
                with suppress(BulbError):
                    self.bulb.off()
        self._persist()
        self._set_status("Bulb off")

    def quit(self) -> None:
        self._shutdown.set()
        self.stop_sync()
        self._persist()
        with self._lock:
            if self.bulb:
                with suppress(Exception):
                    self.bulb.close()
        if self.icon:
            self.icon.stop()

    def build_menu(self) -> pystray.Menu:
        monitors = ScreenCapturer().list_monitors()

        mode_items = [
            pystray.MenuItem(
                mode.capitalize(),
                self._bind(self.set_mode, mode),
                checked=self._is_current(lambda: self.settings.mode, mode),
                radio=True,
            )
            for mode in MODES
        ]

        monitor_items = [
            pystray.MenuItem(
                f"{info.width}x{info.height} at ({info.left}, {info.top})",
                self._bind(self.set_monitor, info.index),
                checked=self._is_current(lambda: self.settings.monitor, info.index),
                radio=True,
            )
            for info in monitors
        ]

        fps_items = [
            pystray.MenuItem(
                f"{value:g} per second",
                self._bind(self.set_fps, value),
                checked=self._is_current(lambda: self.settings.fps, value),
                radio=True,
            )
            for value in (2, 5, 8, 10, 15)
        ]

        return pystray.Menu(
            # Shown greyed out; it is the status line, not a control.
            pystray.MenuItem(lambda _i: self.status, None, enabled=False),
            pystray.Menu.SEPARATOR,
            pystray.MenuItem(
                "Sync screen",
                lambda _i: self.toggle_sync(),
                checked=lambda _i: self.syncing,
                enabled=lambda _i: self.connected,
                default=True,
            ),
            pystray.Menu.SEPARATOR,
            pystray.MenuItem("Mode", pystray.Menu(*mode_items)),
            pystray.MenuItem("Monitor", pystray.Menu(*monitor_items)),
            pystray.MenuItem("Update rate", pystray.Menu(*fps_items)),
            pystray.Menu.SEPARATOR,
            pystray.MenuItem(
                "Turn bulb on",
                lambda _i: self.bulb_on(),
                enabled=lambda _i: self.connected,
            ),
            pystray.MenuItem(
                "Turn bulb off",
                lambda _i: self.bulb_off(),
                enabled=lambda _i: self.connected,
            ),
            pystray.Menu.SEPARATOR,
            pystray.MenuItem("Settings...", lambda _i: self.open_settings()),
            pystray.MenuItem("Quit", lambda _i: self.quit()),
        )

    def run(self) -> int:
        self.icon = pystray.Icon(
            "wipro_lights",
            icon=_icon_image(self.colour, connected=False),
            title="Wipro Lights - starting",
            menu=self.build_menu(),
        )

        # Connecting happens in the background so a missing or unreachable bulb
        # still leaves a usable tray icon, with Settings reachable from it.
        self._begin_connect()

        log.info("Tray app started")
        self.icon.run()

        self._shutdown.set()
        self.stop_sync()
        with self._lock:
            if self.bulb:
                with suppress(Exception):
                    self.bulb.close()
        log.info("Tray app stopped")
        return 0


def run_tray(config: AppConfig | None = None) -> int:
    return TrayApp(config or load_app_config()).run()
