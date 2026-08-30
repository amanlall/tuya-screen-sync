"""Registering the app to launch when the user logs in.

Uses the per-user Run key rather than the machine-wide one or a scheduled
task: it needs no administrator rights, it is what users expect to find when
they look in Task Manager's Startup tab, and it disappears cleanly with the
user profile.
"""

from __future__ import annotations

import sys
from pathlib import Path

RUN_KEY = r"Software\Microsoft\Windows\CurrentVersion\Run"
VALUE_NAME = "WiproLights"


def launch_command() -> str:
    """The command line that should run at login.

    A frozen build is its own launcher. From a source checkout the interpreter
    has to be named explicitly, and pythonw is preferred so no console window
    flashes up at login.
    """
    if getattr(sys, "frozen", False):
        return f'"{Path(sys.executable).resolve()}"'

    exe = Path(sys.executable)
    windowless = exe.with_name("pythonw.exe")
    interpreter = windowless if windowless.exists() else exe
    package_root = Path(__file__).resolve().parent.parent
    return f'"{interpreter}" -m wipro_lights.app --tray'


def _key():
    import winreg

    return winreg.OpenKey(
        winreg.HKEY_CURRENT_USER, RUN_KEY, 0, winreg.KEY_READ | winreg.KEY_WRITE
    )


def is_enabled() -> bool:
    if not sys.platform.startswith("win"):
        return False
    import winreg

    try:
        with _key() as key:
            value, _ = winreg.QueryValueEx(key, VALUE_NAME)
            return bool(value)
    except FileNotFoundError:
        return False
    except OSError:
        return False


def current_command() -> str | None:
    if not sys.platform.startswith("win"):
        return None
    import winreg

    try:
        with _key() as key:
            value, _ = winreg.QueryValueEx(key, VALUE_NAME)
            return str(value)
    except (FileNotFoundError, OSError):
        return None


def enable() -> str:
    """Register for login startup and return the command written."""
    import winreg

    command = launch_command()
    with _key() as key:
        winreg.SetValueEx(key, VALUE_NAME, 0, winreg.REG_SZ, command)
    return command


def disable() -> None:
    import winreg

    try:
        with _key() as key:
            winreg.DeleteValue(key, VALUE_NAME)
    except (FileNotFoundError, OSError):
        pass  # already absent


def set_enabled(enabled: bool) -> None:
    if enabled:
        enable()
    else:
        disable()
