"""Command line interface. Run with: python -m wipro_lights <command>"""

from __future__ import annotations

import argparse
import json
import sys
import time

from . import discovery
from .bulb import BulbController, BulbError
from .capture import BACKENDS, ScreenCapturer
from .colour import NAMED_COLOURS, parse_colour, rgb_to_hex
from .config import PROJECT_ROOT, BulbConfig, ConfigError, load_config
from .discovery import TUYA_PORT
from .extract import MODES, extract
from .sync import ScreenSync, SyncSettings


def cmd_discover(args: argparse.Namespace) -> int:
    """Find Tuya devices on the LAN by TCP sweep."""
    base = discovery.local_subnet()
    print(f"Sweeping {base}.0/24 for Tuya devices on port {TUYA_PORT}...\n")
    found = discovery.sweep(base)

    if not found:
        print("No Tuya devices found. Check that:")
        print("  - the bulb is powered on and paired in the Wipro app")
        print("  - this PC is on the same network as the bulb (not a guest SSID)")
        print("  - the router does not have AP/client isolation enabled")
        return 1

    print(f"Found {len(found)} Tuya device(s):")
    for ip in found:
        print(f"  {ip}:{TUYA_PORT}")

    devices_file = PROJECT_ROOT / "devices.json"
    if devices_file.exists():
        print(f"\nCross-referencing {devices_file.name}:")
        try:
            for entry in json.loads(devices_file.read_text(encoding="utf-8-sig")):
                print(f"  {entry.get('name', '?')}")
                print(f"    id  : {entry.get('id')}")
                print(f"    key : {entry.get('key')}")
        except (OSError, json.JSONDecodeError) as exc:
            print(f"  could not read devices.json: {exc}")
    else:
        print()
        print("No devices.json yet. Run `python -m tinytuya wizard` to fetch the")
        print("device ids and local keys, then run `python -m wipro_lights setup`.")
    return 0

def cmd_monitors(_args: argparse.Namespace) -> int:
    capturer = ScreenCapturer()
    print("Available monitors:\n")
    for info in capturer.list_monitors():
        default = " (default)" if info.index == capturer.default_monitor() else ""
        print(f"  {info}{default}")
    capturer.close()
    print("\nUse --monitor N with the sync and tray commands.")
    return 0


def cmd_preview(args: argparse.Namespace) -> int:
    """Show what each algorithm extracts, without touching the bulb.

    Useful for comparing modes on real content before committing to one.
    """
    capturer = ScreenCapturer(
        args.monitor or ScreenCapturer().default_monitor(), args.stride, args.capture
    )
    frame = capturer.grab()
    print(
        f"Captured {frame.shape[1]}x{frame.shape[0]} sample from monitor "
        f"{capturer.monitor} via {capturer.active_backend}\n"
    )
    for mode in MODES:
        start = time.perf_counter()
        colour = extract(frame, mode)
        ms = (time.perf_counter() - start) * 1000
        print(f"  {mode:<10} {rgb_to_hex(colour)}  {str(colour):<18} ({ms:.2f}ms)")
    capturer.close()
    return 0


def _connect(args: argparse.Namespace) -> BulbController:
    config = load_config()
    if getattr(args, "ip", None):
        config = BulbConfig(
            device_id=config.device_id,
            local_key=config.local_key,
            ip=args.ip,
            version=config.version,
        )
    return BulbController(config, verbose=getattr(args, "verbose", False)).connect()


def cmd_status(args: argparse.Namespace) -> int:
    with _connect(args) as bulb:
        print(bulb.describe())
    return 0


def cmd_on(args: argparse.Namespace) -> int:
    with _connect(args) as bulb:
        bulb.on()
        print("Bulb on")
    return 0


def cmd_off(args: argparse.Namespace) -> int:
    with _connect(args) as bulb:
        bulb.off()
        print("Bulb off")
    return 0


def cmd_set(args: argparse.Namespace) -> int:
    rgb = parse_colour(args.colour)
    with _connect(args) as bulb:
        bulb.on()
        bulb.set_rgb(rgb)
        if args.brightness is not None:
            bulb.set_brightness_percent(args.brightness)
        extra = f" at {args.brightness}%" if args.brightness is not None else ""
        print(f"Set {rgb_to_hex(rgb)} {rgb}{extra}")
    return 0


def cmd_white(args: argparse.Namespace) -> int:
    with _connect(args) as bulb:
        bulb.on()
        bulb.set_white(args.brightness, args.temp)
        print(f"White at {args.brightness}% brightness, {args.temp}% temperature")
    return 0


def cmd_demo(args: argparse.Namespace) -> int:
    """The Phase 1 smoke test: if this cycles, local control works."""
    sequence = [
        ("red", (255, 0, 0)),
        ("green", (0, 255, 0)),
        ("blue", (0, 0, 255)),
        ("magenta", (255, 0, 255)),
        ("cyan", (0, 255, 255)),
        ("yellow", (255, 255, 0)),
        ("white", (255, 255, 255)),
    ]
    with _connect(args) as bulb:
        bulb.on()
        for name, rgb in sequence:
            print(f"  {name:<8} {rgb_to_hex(rgb)}")
            bulb.set_rgb(rgb)
            time.sleep(args.delay)
    print("\nDemo complete.")
    return 0


def cmd_latency(args: argparse.Namespace) -> int:
    with _connect(args) as bulb:
        print(f"Timing {args.samples} commands of each kind...")
        results = bulb.measure_latency(args.samples)

    def stats(values: list[float]) -> tuple[float, float, float]:
        ordered = sorted(values)
        return ordered[0], ordered[len(ordered) // 2], ordered[-1]

    ack_min, ack_med, ack_max = stats(results["ack"])
    send_min, send_med, send_max = stats(results["send"])

    print()
    print("                          median      min      max")
    print(f"  acknowledged round-trip {ack_med:7.1f}  {ack_min:7.1f}  {ack_max:7.1f} ms")
    print(f"  fire-and-forget send    {send_med:7.1f}  {send_min:7.1f}  {send_max:7.1f} ms")
    print()

    budget = send_med / 100 * 100
    print(f"Screen sync uses fire-and-forget, so it pays {send_med:.0f}ms per frame")
    print(f"({budget:.0f}% of the 100ms budget at 10fps).")
    print()

    if ack_med < 60:
        print("Link to the bulb is excellent.")
    elif ack_med < 250:
        print("Link to the bulb is workable but not fast. Expect the light")
        print("to trail the screen by roughly a fifth of a second.")
        print()
        print("This is the WiFi hop to the bulb, not the cloud - cloud control")
        print("could not work at all with a local key. Moving the bulb closer to")
        print("the router, or off a congested 2.4GHz channel, is the only fix.")
    else:
        print("Link to the bulb is poor. Sync will visibly lag; try a lower")
        print("--fps and check the WiFi signal where the bulb is fitted.")
    return 0


def cmd_sync(args: argparse.Namespace) -> int:
    settings = SyncSettings(
        monitor=args.monitor or ScreenCapturer().default_monitor(),
        mode=args.mode,
        fps=args.fps,
        alpha=args.alpha,
        threshold=args.threshold,
        stride=args.stride,
        backend=args.capture,
        brightness_follow=args.brightness_follow,
    )
    with _connect(args) as bulb:
        bulb.on()
        syncer = ScreenSync(bulb, settings)
        try:
            syncer.run(verbose=True)
        except KeyboardInterrupt:
            syncer.stop()
            print("\nInterrupted.")
    return 0


def cmd_tray(args: argparse.Namespace) -> int:
    from .config import load_app_config
    from .tray import run_tray

    # Start from the saved settings so the CLI and the installed app agree,
    # then let any explicitly passed flags win for this run.
    config = load_app_config()
    if args.monitor is not None:
        config.sync.monitor = args.monitor
    for name in ("mode", "fps", "alpha", "threshold", "stride"):
        value = getattr(args, name, None)
        if value is not None:
            setattr(config.sync, name, value)
    config.sync.backend = args.capture
    config.sync.brightness_follow = args.brightness_follow
    if args.paused:
        config.sync_enabled = False
    return run_tray(config)


def _add_sync_options(parser: argparse.ArgumentParser) -> None:
    parser.add_argument("--monitor", type=int, default=None,
                        help="monitor index (see the `monitors` command); default is primary")
    parser.add_argument("--mode", choices=MODES, default="dominant",
                        help="colour extraction algorithm (default: dominant)")
    parser.add_argument("--fps", type=float, default=5.0,
                        help="updates per second (default: 5, try raising toward 10)")
    parser.add_argument("--alpha", type=float, default=0.35,
                        help="smoothing 0-1; lower is calmer (default: 0.35)")
    parser.add_argument("--threshold", type=float, default=2.0,
                        help="skip sends below this colour change (default: 2.0)")
    parser.add_argument("--stride", type=int, default=8,
                        help="sample every Nth pixel (default: 8)")
    parser.add_argument("--brightness-follow", action="store_true",
                        help="also track screen luminance with bulb brightness")
    parser.add_argument("--capture", choices=BACKENDS, default="auto",
                        help="screen capture backend (default: auto, prefers dxcam)")


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="python -m wipro_lights",
        description="Control a Wipro (Tuya) smart bulb over the local network.",
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog=(
            "examples:\n"
            "  python -m wipro_lights discover\n"
            "  python -m wipro_lights setup\n"
            "  python -m wipro_lights status\n"
            "  python -m wipro_lights set red\n"
            '  python -m wipro_lights set "#ff8800" --brightness 80\n'
            "  python -m wipro_lights set 255 136 0\n"
            "  python -m wipro_lights demo\n"
            "  python -m wipro_lights latency\n"
            "  python -m wipro_lights preview\n"
            "  python -m wipro_lights sync --mode dominant --fps 8\n"
            "  python -m wipro_lights tray\n\n"
            f"colour names: {', '.join(sorted(NAMED_COLOURS))}"
        ),
    )
    parser.add_argument("--ip", help="override the bulb IP from .env")
    parser.add_argument("-v", "--verbose", action="store_true")

    sub = parser.add_subparsers(dest="command", required=True)

    sub.add_parser("discover", help="find Tuya devices on the LAN").set_defaults(
        func=cmd_discover
    )
    p_setup = sub.add_parser(
        "setup", help="match devices.json against the LAN and write .env"
    )
    p_setup.add_argument("--device", help="device id or name, if several match")
    p_setup.add_argument("--force", action="store_true", help="overwrite .env")
    p_setup.set_defaults(func=cmd_setup)

    sub.add_parser("monitors", help="list monitors available for sync").set_defaults(
        func=cmd_monitors
    )
    sub.add_parser("status", help="show the bulb's current state").set_defaults(
        func=cmd_status
    )
    sub.add_parser("on", help="turn the bulb on").set_defaults(func=cmd_on)
    sub.add_parser("off", help="turn the bulb off").set_defaults(func=cmd_off)

    p_set = sub.add_parser("set", help="set a colour by name, hex, or R G B")
    p_set.add_argument("colour", nargs="+")
    p_set.add_argument("--brightness", type=float, default=None, help="0-100")
    p_set.set_defaults(func=cmd_set)

    p_white = sub.add_parser("white", help="switch to white mode")
    p_white.add_argument("--brightness", type=float, default=100, help="0-100")
    p_white.add_argument("--temp", type=float, default=50, help="0=warm, 100=cool")
    p_white.set_defaults(func=cmd_white)

    p_demo = sub.add_parser("demo", help="cycle through colours (smoke test)")
    p_demo.add_argument("--delay", type=float, default=1.0)
    p_demo.set_defaults(func=cmd_demo)

    p_lat = sub.add_parser("latency", help="measure command round-trip time")
    p_lat.add_argument("-n", "--samples", type=int, default=10)
    p_lat.set_defaults(func=cmd_latency)

    p_prev = sub.add_parser("preview", help="compare extraction modes, no bulb needed")
    p_prev.add_argument("--monitor", type=int, default=None)
    p_prev.add_argument("--stride", type=int, default=8)
    p_prev.add_argument("--capture", choices=BACKENDS, default="auto")
    p_prev.set_defaults(func=cmd_preview)

    p_sync = sub.add_parser("sync", help="drive the bulb from the screen")
    _add_sync_options(p_sync)
    p_sync.set_defaults(func=cmd_sync)

    p_tray = sub.add_parser("tray", help="run the system tray app")
    _add_sync_options(p_tray)
    p_tray.add_argument("--paused", action="store_true",
                        help="start with sync off")
    p_tray.set_defaults(func=cmd_tray)

    return parser


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    try:
        return args.func(args)
    except (ConfigError, BulbError) as exc:
        print(f"\n{exc}\n", file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        print("\nInterrupted.")
        return 130


if __name__ == "__main__":
    raise SystemExit(main())
