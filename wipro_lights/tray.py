"""System tray front end for screen sync.

The tray icon is redrawn in whatever colour the bulb is currently showing, so
a glance at the taskbar tells you the sync is alive and what it is doing.
"""

from __future__ import annotations

import threading
import time

import pystray
from PIL import Image, ImageDraw

from .bulb import BulbController, BulbError
from .capture import ScreenCapturer
from .colour import RGB
from .config import ConfigError, load_config
from .extract import MODES
from .sync import ScreenSync, SyncSettings

ICON_SIZE = 64
# Repainting the tray icon is comparatively expensive and the eye cannot
# follow it at sync speed anyway, so cap it well below the sync rate.
ICON_UPDATE_INTERVAL = 0.4


def _icon_image(rgb: RGB) -> Image.Image:
    """A filled circle in the given colour, with a soft outline."""
    image = Image.new("RGBA", (ICON_SIZE, ICON_SIZE), (0, 0, 0, 0))
    draw = ImageDraw.Draw(image)
    draw.ellipse((4, 4, ICON_SIZE - 4, ICON_SIZE - 4), fill=(*rgb, 255),
                 outline=(255, 255, 255, 120), width=3)
    return image


class TrayApp:
    def __init__(self, settings: SyncSettings, autostart: bool = True) -> None:
        self.settings = settings
        self.autostart = autostart
        self.bulb: BulbController | None = None
        self.syncer: ScreenSync | None = None
        self.thread: threading.Thread | None = None
        self.icon: pystray.Icon | None = None
        self.colour: RGB = (255, 255, 255)
        self._last_icon_update = 0.0
        self._lock = threading.Lock()

    # ------------------------------------------------------------ sync control

    def _on_colour(self, rgb: RGB) -> None:
        self.colour = rgb
        now = time.monotonic()
        if self.icon and now - self._last_icon_update >= ICON_UPDATE_INTERVAL:
            self._last_icon_update = now
            try:
                self.icon.icon = _icon_image(rgb)
            except Exception:  # noqa: BLE001 - a cosmetic update must never crash sync
                pass

    @property
    def syncing(self) -> bool:
        return self.thread is not None and self.thread.is_alive()

    def start_sync(self) -> None:
        with self._lock:
            if self.syncing or self.bulb is None:
                return
            self.syncer = ScreenSync(self.bulb, self.settings, on_colour=self._on_colour)
            self.thread = threading.Thread(
                target=self.syncer.run, kwargs={"verbose": False}, daemon=True
            )
            self.thread.start()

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
        else:
            self.start_sync()
        self._refresh()

    def _restart_if_running(self) -> None:
        """Apply a settings change, restarting the loop only if it is active."""
        if self.syncing:
            self.stop_sync()
            self.start_sync()
        self._refresh()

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

    def _refresh(self) -> None:
        if self.icon:
            self.icon.update_menu()

    # -------------------------------------------------------------- bulb menu

    def bulb_on(self) -> None:
        if self.bulb:
            try:
                self.bulb.on()
            except BulbError:
                pass

    def bulb_off(self) -> None:
        self.stop_sync()
        if self.bulb:
            try:
                self.bulb.off()
            except BulbError:
                pass
        self._refresh()

    def quit(self) -> None:
        self.stop_sync()
        if self.bulb:
            self.bulb.close()
        if self.icon:
            self.icon.stop()

    # ------------------------------------------------------------------- menu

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
            pystray.MenuItem(
                "Sync screen",
                lambda _i: self.toggle_sync(),
                checked=lambda _i: self.syncing,
                default=True,
            ),
            pystray.Menu.SEPARATOR,
            pystray.MenuItem("Mode", pystray.Menu(*mode_items)),
            pystray.MenuItem("Monitor", pystray.Menu(*monitor_items)),
            pystray.MenuItem("Update rate", pystray.Menu(*fps_items)),
            pystray.Menu.SEPARATOR,
            pystray.MenuItem("Turn bulb on", lambda _i: self.bulb_on()),
            pystray.MenuItem("Turn bulb off", lambda _i: self.bulb_off()),
            pystray.Menu.SEPARATOR,
            pystray.MenuItem("Quit", lambda _i: self.quit()),
        )

    def run(self) -> int:
        try:
            self.bulb = BulbController(load_config()).connect()
        except (ConfigError, BulbError) as exc:
            print(f"\n{exc}\n")
            return 1

        try:
            self.bulb.on()
        except BulbError:
            pass

        self.icon = pystray.Icon(
            "wipro_lights",
            icon=_icon_image(self.colour),
            title="Wipro Lights - screen sync",
            menu=self.build_menu(),
        )

        if self.autostart:
            self.start_sync()

        print("Tray app running. Right-click the tray icon for options.")
        self.icon.run()
        self.stop_sync()
        self.bulb.close()
        return 0


def run_tray(settings: SyncSettings, autostart: bool = True) -> int:
    return TrayApp(settings, autostart).run()
