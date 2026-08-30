"""Generate the application icon.

Kept as a script rather than a checked-in binary so the icon can be adjusted
without a drawing tool, and so it is obvious how it was made.

The mark is a colour wheel: the app's whole job is putting screen colour onto a
bulb, and a wheel stays readable right down to the 16px taskbar size where a
bulb silhouette would turn to mush.
"""

from __future__ import annotations

import colorsys
from pathlib import Path

from PIL import Image, ImageDraw

SIZES = [16, 24, 32, 48, 64, 128, 256]
SEGMENTS = 12
# Rendered large and downsampled; drawing pie slices directly at 16px leaves
# visibly ragged edges.
SUPERSAMPLE = 8


def render(size: int) -> Image.Image:
    big = size * SUPERSAMPLE
    image = Image.new("RGBA", (big, big), (0, 0, 0, 0))
    draw = ImageDraw.Draw(image)

    margin = big * 0.06
    box = (margin, margin, big - margin, big - margin)

    step = 360 / SEGMENTS
    for i in range(SEGMENTS):
        r, g, b = colorsys.hsv_to_rgb(i / SEGMENTS, 0.85, 1.0)
        # Overlap each slice slightly so no seam shows after downsampling.
        draw.pieslice(
            box,
            start=i * step - 0.5,
            end=(i + 1) * step + 0.5,
            fill=(int(r * 255), int(g * 255), int(b * 255), 255),
        )

    # A dark hole in the middle keeps the wheel from reading as a muddy blob
    # once the colours blur together at small sizes.
    hole = big * 0.30
    centre = big / 2
    draw.ellipse(
        (centre - hole, centre - hole, centre + hole, centre + hole),
        fill=(28, 28, 32, 255),
    )

    return image.resize((size, size), Image.LANCZOS)


def main() -> None:
    out_dir = Path(__file__).resolve().parent.parent / "assets"
    out_dir.mkdir(exist_ok=True)

    frames = [render(s) for s in SIZES]
    ico_path = out_dir / "wipro-lights.ico"
    frames[-1].save(ico_path, format="ICO", sizes=[(s, s) for s in SIZES])

    png_path = out_dir / "wipro-lights.png"
    frames[-1].save(png_path, format="PNG")

    print(f"wrote {ico_path} ({ico_path.stat().st_size} bytes)")
    print(f"wrote {png_path} ({png_path.stat().st_size} bytes)")


if __name__ == "__main__":
    main()
