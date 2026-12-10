#!/usr/bin/env python3
"""Generate a ChaOS-style wallpaper (dark field, glitch noise, faint logo). Usage: make_wallpaper.py out.png [--text T]"""
import argparse
import random
import sys
from pathlib import Path

from PIL import Image, ImageDraw, ImageFilter

sys.path.insert(0, str(Path(__file__).resolve().parent))
from make_bootanimation import PALETTE, glitch, text_mask  # noqa: E402

ap = argparse.ArgumentParser()
ap.add_argument("out", type=Path)
ap.add_argument("--text", default="ChaOS")
ap.add_argument("--size", type=int, default=2880)
a = ap.parse_args()
S, rng = a.size, random.Random(0xC4A05)

img = Image.new("RGB", (S, S))
d = ImageDraw.Draw(img)
for y in range(S):  # deep vertical gradient
    t = y / S
    d.line([(0, y), (S, y)], fill=(int(6 + 10 * t), int(8 + 4 * t), int(18 + 22 * t)))
glow = Image.new("RGB", (S, S))
gd = ImageDraw.Draw(glow)
for _ in range(2600):  # scattered particles, same palette as the boot animation
    x, y, r = rng.randrange(S), rng.randrange(S), rng.choice([2, 3, 4, 6])
    c = rng.choice(PALETTE)
    gd.rectangle([x, y, x + r, y + r], fill=tuple(int(v * rng.uniform(0.25, 0.8)) for v in c))
img = Image.composite(glow, img, glow.convert("L").point(lambda v: 255 if v else 0))
img = Image.blend(img, img.filter(ImageFilter.GaussianBlur(6)), 0.35)
logo = text_mask(a.text, S).point(lambda v: v * 0.16)  # faint
img.paste((200, 255, 230), (0, 0), logo)
img = glitch(img, 6, rng, slices=18)
img.save(a.out, "PNG", optimize=True)
print(f"wrote {a.out} {S}x{S}")
