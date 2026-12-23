"""Builds src/main/resources/images/field/PurdueSurface.jpg from the Purdue field artwork.

Designer draws performers on a 2635 x 1155 image that covers the field exactly: end line to end line
(120 yards = 192 steps, the 50 in the middle) and home sideline (y = 0 steps, bottom) to visitor
sideline (y = 84 steps, top), with the hashes at y = 32 (home) and 52 (visitor), as DrillParser reads
them. See FootballFieldPanel (x/160 of 5/6 of the width from the 50, y/84 of the height up from the
bottom).

The artwork has a border and its hashes are drawn about a third of the way in from each sideline,
not where a college field has them. So it is cropped to the field and stretched in three bands
(home sideline to home hash, between the hashes, visitor hash to visitor sideline), so that the
sidelines, hashes and yard lines in the picture are where Designer puts a performer standing on them.

Measured on the 2047 x 1141 artwork (pixel rows/columns; see the comments):
  goal lines at x = 262.5 and 1783.5 (5-yard lines every 76.05 px), so 9.50625 px per step, 50 at 1023
  visitor sideline: field starts below row 116.5; home sideline: field ends above row 1028.5
  hash marks: rows 420-441 (visitor) and 706-727 (home); their middles 430.5 and 716.5

The artwork's light grass green is then darkened to Emrick Designer's turf green (Surface.png), so the
performers' colours stand out as well as they do on Designer's own field. Only grass pixels change: how
much a pixel moves depends on how green it is, so white lines, the gold and black and the edges of the
lines stay as drawn.

Usage: python make_purdue_surface.py <artwork.jpg|png> [output]
       python make_purdue_surface.py --turf-only <PurdueSurface.jpg> [output]   (darken the grass only)
"""
import sys
import numpy as np
from PIL import Image

OUT_W, OUT_H = 2635, 1155          # Designer's field frame (same as Surface.png)
STEPS_W, STEPS_H = 192, 84         # end line to end line; sideline to sideline

CENTER_X = 1023.0                  # the 50
PX_PER_STEP_X = (1783.5 - 262.5) / 160

# (steps up from the home sideline, artwork row), top of the output first
BANDS_Y = [(84, 116.5), (52, 430.5), (32, 716.5), (0, 1028.5)]


# Grass colour in the artwork, and Emrick Designer's turf green (most common colour in Surface.png)
ARTWORK_GRASS = (94, 146, 48)
EMRICK_GRASS = (28, 118, 32)


def darken_turf(img):
    """Moves grass pixels from the artwork's green to Emrick's, by how green each pixel is."""
    a = np.asarray(img, dtype=np.float32)
    r, g, b = a[..., 0], a[..., 1], a[..., 2]
    greenness = (g - np.maximum(r, b)) / np.maximum(g, 1)        # grass about 0.36, white/gold/black <= 0
    weight = np.clip((greenness - 0.05) / 0.25, 0, 1)[..., None]
    shift = np.array(EMRICK_GRASS, np.float32) - np.array(ARTWORK_GRASS, np.float32)
    return Image.fromarray(np.clip(a + weight * shift, 0, 255).round().astype(np.uint8))


def main():
    if sys.argv[1] == "--turf-only":
        out_path = sys.argv[3] if len(sys.argv) > 3 else sys.argv[2]
        darken_turf(Image.open(sys.argv[2]).convert("RGB")).save(out_path, quality=92)
        print("wrote", out_path)
        return

    src = Image.open(sys.argv[1]).convert("RGB")
    out_path = sys.argv[2] if len(sys.argv) > 2 else "PurdueSurface.jpg"

    left = CENTER_X - STEPS_W / 2 * PX_PER_STEP_X
    right = CENTER_X + STEPS_W / 2 * PX_PER_STEP_X

    out = Image.new("RGB", (OUT_W, OUT_H))
    top_out = 0
    for (steps_top, row_top), (steps_bottom, row_bottom) in zip(BANDS_Y, BANDS_Y[1:]):
        bottom_out = round((STEPS_H - steps_bottom) / STEPS_H * OUT_H)
        band = src.resize((OUT_W, bottom_out - top_out), Image.LANCZOS, box=(left, row_top, right, row_bottom))
        out.paste(band, (0, top_out))
        top_out = bottom_out
    out = darken_turf(out)
    out.save(out_path, quality=92)
    print("wrote", out_path, out.size, "from columns %.1f-%.1f" % (left, right))


if __name__ == "__main__":
    main()
