"""Reducing a screenful of pixels to the one colour the bulb should show.

Three strategies, each a different point on the accuracy/liveliness trade-off.
Pick between them at runtime with --mode.
"""

from __future__ import annotations

import numpy as np

from .colour import RGB, boost_saturation, clamp, hsv_to_rgb

MODES = ("average", "boosted", "dominant")


def _rgb_to_hsv_array(frame: np.ndarray) -> tuple[np.ndarray, np.ndarray, np.ndarray]:
    """Vectorised RGB -> HSV for a whole frame.

    colorsys works on one pixel at a time, which is far too slow for tens of
    thousands of pixels per frame. This is the same maths done in numpy.
    Returns hue in turns (0-1), saturation and value both 0-1.
    """
    rgb = frame.astype(np.float32).reshape(-1, 3) / 255.0
    r, g, b = rgb[:, 0], rgb[:, 1], rgb[:, 2]

    maxc = rgb.max(axis=1)
    minc = rgb.min(axis=1)
    delta = maxc - minc
    safe_delta = np.maximum(delta, 1e-12)

    value = maxc
    saturation = np.where(maxc > 0, delta / np.maximum(maxc, 1e-12), 0.0)

    rc = (maxc - r) / safe_delta
    gc = (maxc - g) / safe_delta
    bc = (maxc - b) / safe_delta

    hue = np.zeros_like(maxc)
    hue = np.where(maxc == r, bc - gc, hue)
    hue = np.where((maxc == g) & (maxc != r), 2.0 + rc - bc, hue)
    hue = np.where((maxc == b) & (maxc != r) & (maxc != g), 4.0 + gc - rc, hue)
    hue = np.where(delta > 0, (hue / 6.0) % 1.0, 0.0)

    return hue, saturation, value


def extract_average(frame: np.ndarray) -> RGB:
    """Plain mean of every pixel.

    Fast and rock-steady, but mixed content averages toward grey-brown.
    """
    mean = frame.reshape(-1, 3).mean(axis=0)
    return (clamp(mean[0]), clamp(mean[1]), clamp(mean[2]))


def extract_boosted(frame: np.ndarray, boost: float = 1.8) -> RGB:
    """Mean pixel colour, then pushed toward full saturation."""
    return boost_saturation(extract_average(frame), factor=boost)


def extract_dominant(
    frame: np.ndarray,
    bins: int = 36,
    min_saturation: float = 0.12,
    min_value: float = 0.10,
) -> RGB:
    """The most visually prominent hue on screen.

    Buckets pixels into hue bins weighted by saturation x value, so a small
    patch of vivid colour beats a large expanse of grey, which is what the eye
    does too. Falls back to the boosted average when the screen has no real
    colour in it (a text document, a dark scene) and any "dominant hue" would
    be noise amplified into a random colour.
    """
    hue, saturation, value = _rgb_to_hsv_array(frame)

    # Ignore near-grey and near-black pixels entirely; their hue is meaningless.
    interesting = (saturation >= min_saturation) & (value >= min_value)
    if not interesting.any():
        return extract_boosted(frame)

    hue_i = hue[interesting]
    sat_i = saturation[interesting]
    val_i = value[interesting]

    # Squaring saturation biases harder toward genuinely vivid pixels.
    weights = (sat_i**2) * val_i

    idx = np.minimum((hue_i * bins).astype(np.int32), bins - 1)
    histogram = np.bincount(idx, weights=weights, minlength=bins)

    # If even the winning hue carries little weight, the screen is essentially
    # colourless and the average is the more honest answer.
    if histogram.sum() <= 0 or histogram.max() / max(frame.size / 3, 1) < 1e-4:
        return extract_boosted(frame)

    peak = int(histogram.argmax())
    # Include the neighbouring bins so a hue sitting on a bin boundary is not
    # split in half, which would make the output flicker between two bins.
    neighbours = {(peak - 1) % bins, peak, (peak + 1) % bins}
    mask = np.isin(idx, list(neighbours))

    w = weights[mask]
    total = w.sum()
    if total <= 0:
        return extract_boosted(frame)

    # Hue is circular, so average it as unit vectors rather than as scalars -
    # otherwise reds either side of 0/360 would average to cyan.
    angles = hue_i[mask] * 2 * np.pi
    mean_hue = float(np.arctan2((np.sin(angles) * w).sum(), (np.cos(angles) * w).sum()))
    mean_hue = (mean_hue / (2 * np.pi)) % 1.0

    mean_sat = float((sat_i[mask] * w).sum() / total)
    mean_val = float((val_i[mask] * w).sum() / total)

    # Lift toward something a bulb can actually render as a colour.
    return hsv_to_rgb(mean_hue * 360, min(1.0, mean_sat * 1.25), max(0.45, mean_val))


_EXTRACTORS = {
    "average": extract_average,
    "boosted": extract_boosted,
    "dominant": extract_dominant,
}


def extract(frame: np.ndarray, mode: str) -> RGB:
    try:
        return _EXTRACTORS[mode](frame)
    except KeyError:
        raise ValueError(f"unknown mode {mode!r}; expected one of {MODES}") from None
