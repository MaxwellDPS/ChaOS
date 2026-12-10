#!/usr/bin/env python3
"""Set (or reset) the ChaOS default wallpaper.

Writes PNGs into vendor/chaos/overlay/frameworks/base/core/res/res/drawable-*nodpi/,
overriding AOSP's default_wallpaper for phones (nodpi) and tablets (sw600dp/sw720dp).
Pixel 9 Pro is 1280x2856 and Pixel 8 is 1080x2400. Use an image at least
2856 px on its long side. A square or taller-than-wide image works best, since
the launcher pans across it.
"""
import argparse
import shutil
import sys
from pathlib import Path

from PIL import Image

ROOT = Path(__file__).resolve().parent.parent / "vendor" / "chaos" / "overlay"
RES = ROOT / "frameworks" / "base" / "core" / "res" / "res"
DIRS = ["drawable-nodpi", "drawable-sw600dp-nodpi", "drawable-sw720dp-nodpi"]
MAX_EDGE = 4096


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("image", nargs="?")
    ap.add_argument("--reset", action="store_true", help="go back to the stock wallpaper")
    a = ap.parse_args()

    if a.reset:
        for d in DIRS:
            (RES / d / "default_wallpaper.png").unlink(missing_ok=True)
        # drop empty overlay dirs so chaos.mk stops adding the overlay
        for p in sorted(ROOT.rglob("*"), reverse=True) if ROOT.exists() else []:
            if p.is_dir() and not any(p.iterdir()):
                p.rmdir()
        if ROOT.exists() and not any(ROOT.iterdir()):
            ROOT.rmdir()
        print("default wallpaper reset to stock")
        return
    if not a.image:
        ap.error("give an image or --reset")

    img = Image.open(a.image)
    img.load()
    img = img.convert("RGB")
    w, h = img.size
    if max(w, h) > MAX_EDGE:
        s = MAX_EDGE / max(w, h)
        img = img.resize((round(w * s), round(h * s)), Image.LANCZOS)
    if max(img.size) < 2400:
        print(f"WARNING: {img.size[0]}x{img.size[1]} is small for these phones; it will look soft", file=sys.stderr)
    out = RES / DIRS[0] / "default_wallpaper.png"
    out.parent.mkdir(parents=True, exist_ok=True)
    img.save(out, "PNG", optimize=True)
    for d in DIRS[1:]:
        (RES / d).mkdir(parents=True, exist_ok=True)
        shutil.copy2(out, RES / d / "default_wallpaper.png")
    print(f"default wallpaper set: {img.size[0]}x{img.size[1]}, {out.stat().st_size / 1e6:.1f} MB")


if __name__ == "__main__":
    main()
