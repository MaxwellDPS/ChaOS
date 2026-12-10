#!/usr/bin/env python3
"""Build an Android bootanimation.zip for ChaOS.

Default: a generated animation. Coloured noise particles swirl in from random
positions and lock into the word "ChaOS" (part0, plays once), then the logo
idles with an RGB-split glitch (part1, loops until boot completes).

Or pass --video to convert your own clip (needs ffmpeg). The first --intro
seconds become part0 and the rest loops as part1.

Frames are square (default 1080x1080) on black. bootanimation centres them, so
one zip suits both the Pixel 8 (1080x2400) and the Pixel 9 Pro (1280x2856).
"""
import argparse
import io
import math
import random
import shutil
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

from PIL import Image, ImageChops, ImageDraw, ImageFont

FONT_CANDIDATES = [
    ("/System/Library/Fonts/Menlo.ttc", 1),          # Menlo Bold
    ("/System/Library/Fonts/SFNSMono.ttf", 0),
    ("/usr/share/fonts/truetype/dejavu/DejaVuSansMono-Bold.ttf", 0),
]
PALETTE = [(0, 255, 170), (255, 0, 140), (120, 80, 255), (255, 255, 255)]


def load_font(size):
    for path, idx in FONT_CANDIDATES:
        if Path(path).exists():
            return ImageFont.truetype(path, size, index=idx)
    return ImageFont.load_default(size=size)


def text_mask(text, size):
    """White-on-black mask of the logo, centred in a size x size canvas."""
    mask = Image.new("L", (size, size), 0)
    d = ImageDraw.Draw(mask)
    fsize = size // 4
    font = load_font(fsize)
    while d.textlength(text, font=font) > size * 0.82:
        fsize -= 4
        font = load_font(fsize)
    l, t, r, b = d.textbbox((0, 0), text, font=font)
    d.text(((size - (r - l)) / 2 - l, (size - (b - t)) / 2 - t), text, font=font, fill=255)
    return mask


def glitch(img, shift, rng, slices=0):
    """RGB channel split plus optional horizontal slice displacement."""
    r, g, b = img.split()
    r = ImageChops.offset(r, shift, 0)
    b = ImageChops.offset(b, -shift, 0)
    out = Image.merge("RGB", (r, g, b))
    w, h = out.size
    for _ in range(slices):
        y = rng.randrange(h)
        hh = rng.randrange(4, 28)
        dx = rng.randrange(-40, 40)
        band = out.crop((0, y, w, min(h, y + hh)))
        out.paste(ImageChops.offset(band, dx, 0), (0, y))
    return out


def ease(t):
    return 1 - (1 - t) ** 3


def generate(text, size, fps, intro_s, loop_s, seed):
    rng = random.Random(seed)
    mask = text_mask(text, size)
    px = mask.load()
    step = max(3, size // 270)
    targets = [(x, y) for y in range(0, size, step) for x in range(0, size, step) if px[x, y] > 128]
    rng.shuffle(targets)
    dot = max(2, step - 1)

    particles = []
    for tx, ty in targets:
        ang = rng.uniform(0, 2 * math.pi)
        rad = rng.uniform(size * 0.45, size * 0.9)
        particles.append({
            "start": (size / 2 + rad * math.cos(ang), size / 2 + rad * math.sin(ang)),
            "target": (tx, ty),
            "spin": rng.uniform(1.5, 4.0) * rng.choice([-1, 1]),
            "delay": rng.uniform(0, 0.35),
            "colour": rng.choice(PALETTE),
        })

    def logo_frame():
        img = Image.new("RGB", (size, size), (0, 0, 0))
        img.paste((235, 255, 245), (0, 0), mask)
        return img

    intro, n_intro = [], int(intro_s * fps)
    for f in range(n_intro):
        t = f / max(1, n_intro - 1)
        img = Image.new("RGB", (size, size), (0, 0, 0))
        d = ImageDraw.Draw(img)
        for p in particles:
            lt = min(1.0, max(0.0, (t - p["delay"]) / (1 - p["delay"] - 0.1)))
            e = ease(lt)
            sx, sy = p["start"]
            tx, ty = p["target"]
            # spiral in: interpolate radius/angle around the target
            ang = (1 - e) * p["spin"] * math.pi
            x = tx + (sx - tx) * (1 - e) * math.cos(ang) - (sy - ty) * (1 - e) * math.sin(ang)
            y = ty + (sx - tx) * (1 - e) * math.sin(ang) + (sy - ty) * (1 - e) * math.cos(ang)
            c = tuple(int(a + (b - a) * e) for a, b in zip(p["colour"], (235, 255, 245)))
            d.rectangle([x, y, x + dot, y + dot], fill=c)
        if t > 0.85:  # snap to the solid logo with a burst of glitch
            k = (t - 0.85) / 0.15
            img = Image.blend(img, logo_frame(), k)
            img = glitch(img, int(18 * (1 - k)) + 2, rng, slices=int(10 * (1 - k)))
        intro.append(img)

    loop, n_loop = [], int(loop_s * fps)
    base = logo_frame()
    for f in range(n_loop):
        phase = f / n_loop
        shift = 2 + int(3 * (0.5 + 0.5 * math.sin(phase * 2 * math.pi)))
        burst = rng.random() < 0.12
        img = glitch(base, shift + (14 if burst else 0), rng, slices=6 if burst else 0)
        # faint scanline sweep
        d = ImageDraw.Draw(img, "RGBA")
        y = int(phase * size)
        d.rectangle([0, y, size, y + size // 60], fill=(0, 255, 170, 28))
        loop.append(img)
    return intro, loop


def from_video(video, size, fps, intro_s):
    if not shutil.which("ffmpeg"):
        sys.exit("ffmpeg not found")
    tmp = Path(tempfile.mkdtemp(prefix="bootanim-"))
    vf = (f"fps={fps},scale={size}:{size}:force_original_aspect_ratio=decrease,"
          f"pad={size}:{size}:(ow-iw)/2:(oh-ih)/2:black")
    subprocess.run(["ffmpeg", "-loglevel", "error", "-i", str(video), "-vf", vf,
                    str(tmp / "%05d.png")], check=True)
    frames = [Image.open(p).convert("RGB") for p in sorted(tmp.glob("*.png"))]
    shutil.rmtree(tmp)
    if not frames:
        sys.exit("no frames decoded from video")
    cut = min(len(frames) - 1, int(intro_s * fps))
    return frames[:cut], frames[cut:]


def write_zip(out, size, fps, intro, loop):
    out.parent.mkdir(parents=True, exist_ok=True)
    desc = f"{size} {size} {fps}\n"
    parts = []
    if intro:
        desc += "p 1 0 part0\n"
        parts.append(("part0", intro))
    desc += f"p 0 0 part{len(parts)}\n"
    parts.append((f"part{len(parts)}", loop))
    # bootanimation requires STORED (uncompressed) entries
    with zipfile.ZipFile(out, "w", compression=zipfile.ZIP_STORED) as z:
        z.writestr("desc.txt", desc)
        for name, frames in parts:
            for i, img in enumerate(frames):
                buf = io.BytesIO()
                img.save(buf, "PNG", optimize=True)
                z.writestr(f"{name}/{i:05d}.png", buf.getvalue())
    return desc


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--out", type=Path, required=True)
    ap.add_argument("--preview", type=Path, help="also write a small GIF preview here")
    ap.add_argument("--text", default="ChaOS")
    ap.add_argument("--size", type=int, default=1080)
    ap.add_argument("--fps", type=int, default=30)
    ap.add_argument("--intro", type=float, default=3.0, help="seconds of part0")
    ap.add_argument("--loop", type=float, default=2.0, help="seconds of looping part1 (generated mode)")
    ap.add_argument("--seed", type=int, default=0xC4A05)
    ap.add_argument("--video", type=Path, help="convert this clip instead of generating")
    ap.add_argument("--zip", type=Path, help="use a ready-made bootanimation.zip (validated, copied as-is)")
    a = ap.parse_args()
    src_file = a.out.with_name("bootanimation.source")

    if a.zip:
        with zipfile.ZipFile(a.zip) as z:
            names = z.namelist()
            if "desc.txt" not in names:
                sys.exit("not a boot animation: no desc.txt at the zip root")
            bad = [i.filename for i in z.infolist() if i.compress_type != zipfile.ZIP_STORED]
            if bad:
                sys.exit(f"entries must be stored uncompressed (zip -0); compressed: {bad[:3]}")
            print("desc.txt:\n" + z.read("desc.txt").decode())
        a.out.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(a.zip, a.out)
        src_file.write_text(f"zip:{a.zip.name}\n")
        print(f"wrote {a.out} from {a.zip}")
        return

    if a.video:
        intro, loop = from_video(a.video, a.size, a.fps, a.intro)
    else:
        intro, loop = generate(a.text, a.size, a.fps, a.intro, a.loop, a.seed)
    desc = write_zip(a.out, a.size, a.fps, intro, loop)
    src_file.write_text(f"video:{a.video.name}\n" if a.video else f"text:{a.text}\n")
    print(f"wrote {a.out} ({a.out.stat().st_size / 1e6:.1f} MB, {len(intro)}+{len(loop)} frames)")
    print("desc.txt:\n" + desc)

    if a.preview:
        small = [f.resize((360, 360)) for f in intro + loop * 2]
        small[0].save(a.preview, save_all=True, append_images=small[1:],
                      duration=int(1000 / a.fps), loop=0)
        print(f"preview: {a.preview}")


if __name__ == "__main__":
    main()
