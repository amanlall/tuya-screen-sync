"""Entry point for the installed desktop app.

Distinct from the `wipro_lights` CLI: this is what the Start Menu shortcut and
the login startup entry run. It has no console, so everything goes to the log
file, and it takes only the couple of switches the shortcuts need.
"""

from __future__ import annotations

import argparse
import sys

from .config import load_app_config
from .runtime import claim_single_instance, log_exceptions, setup_logging


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="WiproLights", description="Sync a Wipro smart bulb to your screen."
    )
    parser.add_argument(
        "--settings", action="store_true", help="open the settings window and exit"
    )
    parser.add_argument(
        "--tray", action="store_true", help="run the tray app (the default)"
    )
    parser.add_argument("-v", "--verbose", action="store_true", help="debug logging")
    parser.add_argument(
        "--selftest",
        action="store_true",
        help="check the installation and write the result to the log",
    )
    return parser


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)

    logger = setup_logging(args.verbose)
    log_exceptions(logger)

    if args.selftest:
        return _selftest(logger)

    if args.settings:
        from .settings_ui import run_settings_window

        run_settings_window()
        return 0

    # Startup registration plus a manual launch would otherwise leave two tray
    # icons fighting over the same bulb.
    if not claim_single_instance():
        logger.info("Another copy is already running; exiting quietly")
        return 0

    config = load_app_config()

    # First run after install: there is nothing to connect to yet, so ask
    # before showing a tray icon that could only report failure.
    if not config.bulb.configured:
        logger.info("No bulb configured; opening settings first")
        from .settings_ui import run_settings_window

        if not run_settings_window():
            logger.info("Setup cancelled; exiting")
            return 0
        config = load_app_config()

    from .tray import run_tray

    return run_tray(config)


def _selftest(logger) -> int:
    """Verify a build can actually do its job, and log what it found.

    A windowed executable has no stdout, so a packaging mistake - a missing
    hidden import, an asset that did not get bundled - would otherwise only
    show up as an app that silently fails to start. This writes the evidence
    to the log file instead.
    """
    import sys

    from .capture import ScreenCapturer
    from .config import CONFIG_DIR, load_app_config
    from .extract import MODES, extract
    from .runtime import asset_path

    ok = True
    logger.info("--- self-test starting ---")
    logger.info("frozen=%s executable=%s", getattr(sys, "frozen", False), sys.executable)
    logger.info("config dir: %s", CONFIG_DIR)

    icon = asset_path("wipro-lights.ico")
    logger.info("icon asset: %s", icon or "MISSING")
    ok &= icon is not None

    try:
        capturer = ScreenCapturer()
        monitors = capturer.list_monitors()
        logger.info("monitors: %s", [str(m) for m in monitors])
        frame = capturer.grab()
        logger.info(
            "capture backend=%s frame=%sx%s",
            capturer.active_backend, frame.shape[1], frame.shape[0],
        )
        for mode in MODES:
            logger.info("extract %s -> %s", mode, extract(frame, mode))
        capturer.close()
    except Exception:
        logger.exception("capture failed")
        ok = False

    try:
        import tkinter  # noqa: F401

        logger.info("tkinter import: ok")
    except Exception:
        logger.exception("tkinter missing - the settings window will not open")
        ok = False

    try:
        import pystray  # noqa: F401

        logger.info("pystray import: ok")
    except Exception:
        logger.exception("pystray missing - the tray icon will not appear")
        ok = False

    config = load_app_config()
    logger.info(
        "bulb configured=%s ip=%s", config.bulb.configured, config.bulb.ip or "-"
    )

    logger.info("--- self-test %s ---", "PASSED" if ok else "FAILED")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
