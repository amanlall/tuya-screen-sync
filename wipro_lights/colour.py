"""Colour parsing, conversion and comparison. Pure functions, no I/O."""

from __future__ import annotations

import colorsys
import re

RGB = tuple[int, int, int]

NAMED_COLOURS: dict[str, RGB] = {
    "red": (255, 0, 0),
    "green": (0, 255, 0),
    "blue": (0, 0, 255),
    "cyan": (0, 255, 255),
    "magenta": (255, 0, 255),
    "yellow": (255, 255, 0),
    "orange": (255, 120, 0),
    "pink": (255, 80, 160),
    "purple": (150, 0, 255),
    "violet": (190, 90, 255),
    "lime": (170, 255, 0),
    "teal": (0, 200, 180),
    "gold": (255, 190, 0),
    "crimson": (220, 20, 60),
    "white": (255, 255, 255),
    "warmwhite": (255, 190, 120),
    "coolwhite": (200, 225, 255),
}

_HEX_RE = re.compile(r"^#?(?:[0-9a-fA-F]{3}|[0-9a-fA-F]{6})$")


def clamp(value: float, low: float = 0, high: float = 255) -> int:
    return int(max(low, min(high, round(value))))


def hex_to_rgb(value: str) -> RGB:
    text = value.lstrip("#")
    if len(text) == 3:  # #f80 -> #ff8800
        text = "".join(ch * 2 for ch in text)
    return (int(text[0:2], 16), int(text[2:4], 16), int(text[4:6], 16))


def rgb_to_hex(rgb: RGB) -> str:
    return "#{:02x}{:02x}{:02x}".format(*(clamp(c) for c in rgb))


def rgb_to_hsv(rgb: RGB) -> tuple[float, float, float]:
    """-> (hue 0-360, saturation 0-1, value 0-1)."""
    h, s, v = colorsys.rgb_to_hsv(*(c / 255 for c in rgb))
    return h * 360, s, v


def hsv_to_rgb(h: float, s: float, v: float) -> RGB:
    """(hue 0-360, sat 0-1, val 0-1) -> RGB 0-255."""
    r, g, b = colorsys.hsv_to_rgb((h % 360) / 360, max(0.0, min(1.0, s)), max(0.0, min(1.0, v)))
    return (clamp(r * 255), clamp(g * 255), clamp(b * 255))


def parse_colour(tokens: list[str]) -> RGB:
    """Accept a name, a hex string, or three 0-255 components.

    Lets the CLI take `set red`, `set "#ff8800"` and `set 255 136 0` without
    the caller having to say which form it is using.
    """
    if not tokens:
        raise ValueError("no colour given")

    if len(tokens) == 3:
        try:
            values = [int(t) for t in tokens]
        except ValueError as exc:
            raise ValueError(f"expected three integers 0-255, got {tokens}") from exc
        if not all(0 <= v <= 255 for v in values):
            raise ValueError(f"RGB components must be 0-255, got {values}")
        return (values[0], values[1], values[2])

    if len(tokens) != 1:
        raise ValueError(
            "give a colour name, a hex code, or three numbers - "
            f"got {len(tokens)} values"
        )

    token = tokens[0].strip()
    key = token.lower().replace(" ", "").replace("-", "").replace("_", "")
    if key in NAMED_COLOURS:
        return NAMED_COLOURS[key]
    if _HEX_RE.match(token):
        return hex_to_rgb(token)

    raise ValueError(
        f"unrecognised colour {token!r}. Try a hex code like #ff8800, three "
        f"numbers like '255 136 0', or one of: {', '.join(sorted(NAMED_COLOURS))}"
    )


def boost_saturation(rgb: RGB, factor: float = 1.6, min_value: float = 0.35) -> RGB:
    """Push a colour toward vividness.

    Screen averages tend to be desaturated and dim; sent to a bulb as-is they
    read as muddy grey. Raising saturation and flooring the value keeps the
    hue that was actually on screen while making it visible in a room.
    """
    h, s, v = rgb_to_hsv(rgb)
    return hsv_to_rgb(h, min(1.0, s * factor), max(min_value, v))


def distance(a: RGB, b: RGB) -> float:
    """Perceptual-ish distance between two colours, normalised to roughly 0-100.

    Uses the "redmean" weighting, which approximates human colour sensitivity
    far better than plain Euclidean RGB distance while staying cheap enough to
    run on every captured frame.
    """
    rmean = (a[0] + b[0]) / 2
    dr, dg, db = a[0] - b[0], a[1] - b[1], a[2] - b[2]
    raw = (
        (2 + rmean / 256) * dr * dr
        + 4 * dg * dg
        + (2 + (255 - rmean) / 256) * db * db
    ) ** 0.5
    return raw / 764.83 * 100  # 764.83 is the max possible (black vs white)


def luminance(rgb: RGB) -> float:
    """Rec.709 relative luminance, 0-1."""
    r, g, b = (c / 255 for c in rgb)
    return 0.2126 * r + 0.7152 * g + 0.0722 * b
