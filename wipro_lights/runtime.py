"""Process-level concerns for the installed app: logging and single instance.

A windowed executable has no console, so anything printed vanishes and an
unhandled exception disappears with it. Everything of interest therefore goes
to a rotating log file next to the config, which is also the first thing to
look at when the app misbehaves on someone else's machine.
"""

from __future__ import annotations

import logging
import logging.handlers
import sys
from contextlib import suppress

from .config import LOG_PATH, ensure_config_dir

LOGGER_NAME = "wipro_lights"
# No "Global" prefix: one instance per login session is what we want, and a
# session-local mutex needs no special privileges.
_MUTEX_NAME = "WiproLightsSingleInstance"

# Held for the lifetime of the process; releasing it would let a second copy start.
_mutex_handle = None


def setup_logging(verbose: bool = False) -> logging.Logger:
    """Configure file logging, plus console output when there is a console."""
    ensure_config_dir()
    logger = logging.getLogger(LOGGER_NAME)
    if logger.handlers:
        return logger

    logger.setLevel(logging.DEBUG if verbose else logging.INFO)
    formatter = logging.Formatter(
        "%(asctime)s %(levelname)-7s %(name)s: %(message)s", "%Y-%m-%d %H:%M:%S"
    )

    # Cap the log so a long-running startup app cannot fill the disk.
    handler = logging.handlers.RotatingFileHandler(
        LOG_PATH, maxBytes=512 * 1024, backupCount=2, encoding="utf-8"
    )
    handler.setFormatter(formatter)
    logger.addHandler(handler)

    # A PyInstaller windowed build has sys.stderr set to None.
    if sys.stderr is not None:
        console = logging.StreamHandler()
        console.setFormatter(formatter)
        logger.addHandler(console)

    logger.propagate = False
    return logger


def log_exceptions(logger: logging.Logger) -> None:
    """Route otherwise-unhandled exceptions into the log rather than nowhere."""

    def handler(exc_type, exc_value, exc_tb):
        if issubclass(exc_type, KeyboardInterrupt):
            sys.__excepthook__(exc_type, exc_value, exc_tb)
            return
        logger.critical("Unhandled exception", exc_info=(exc_type, exc_value, exc_tb))

    sys.excepthook = handler

    # Threads get their own hook; without this a crash in the sync thread is
    # silent in a windowed build.
    def thread_handler(args):
        if issubclass(args.exc_type, KeyboardInterrupt):
            return
        logger.critical(
            "Unhandled exception in thread %s",
            args.thread.name if args.thread else "?",
            exc_info=(args.exc_type, args.exc_value, args.exc_traceback),
        )

    with suppress(Exception):
        import threading

        threading.excepthook = thread_handler


def claim_single_instance() -> bool:
    """True if this process is the only copy running.

    Startup registration plus a manual launch would otherwise leave two tray
    icons fighting over the same bulb. A named mutex is the standard Windows
    answer and is released automatically if the process dies, so a crash cannot
    lock the user out of restarting.
    """
    global _mutex_handle
    if not sys.platform.startswith("win"):
        return True
    try:
        import ctypes
        from ctypes import wintypes

        ERROR_ALREADY_EXISTS = 183
        kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
        kernel32.CreateMutexW.argtypes = [wintypes.LPCVOID, wintypes.BOOL, wintypes.LPCWSTR]
        kernel32.CreateMutexW.restype = wintypes.HANDLE

        _mutex_handle = kernel32.CreateMutexW(None, True, _MUTEX_NAME)
        return ctypes.get_last_error() != ERROR_ALREADY_EXISTS
    except Exception:  # noqa: BLE001 - never block startup over this
        return True


def asset_path(name: str):
    """Locate a bundled asset, whether frozen or running from a checkout.

    PyInstaller unpacks bundled data to a temporary directory it advertises as
    sys._MEIPASS, so that is checked first and the source tree second.
    """
    from pathlib import Path

    bases = []
    meipass = getattr(sys, "_MEIPASS", None)
    if meipass:
        bases.append(Path(meipass) / "assets")
    bases.append(Path(__file__).resolve().parent.parent / "assets")

    for base in bases:
        candidate = base / name
        if candidate.exists():
            return candidate
    return None
