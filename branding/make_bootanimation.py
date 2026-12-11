#!/usr/bin/env python3
"""Build an Android bootanimation.zip for ChaOS.

Default: a generated animation. Each letter of "ChaOS" scrambles through random
glyphs and decodes in turn, left to right; once the word settles it takes one
hard glitch hit (part0, plays once), then the logo idles with an RGB-split
glitch (part1, loops until boot completes). --style particles keeps the older
intro: coloured particles swirl in and lock into the word.

Or pass --video to convert your own clip (needs ffmpeg). The first --intro
seconds become part0 and the rest loops as part1. Audio is never copied. For a
clip that plays once and then holds its last frame, give --intro the clip length.

Frames are phone-shaped (default 1344x2992, the Pixel 9 Pro XL panel, about 9:20)
so the scanline reaches every edge. bootanimation never enlarges the canvas and
shrinks it uniformly on smaller panels (Pixel 8, Pixel 9 Pro, Fold cover), which
share that shape. The logo font is Orbitron Black (SIL OFL, branding/fonts).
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

FONT_DIR = Path(__file__).resolve().parent / "fonts"
FONT_CANDIDATES = [
    (str(FONT_DIR / "Orbitron.ttf"), 0),             # Orbitron, Black weight
    ("/System/Library/Fonts/Menlo.ttc", 1),          # Menlo Bold
    ("/System/Library/Fonts/SFNSMono.ttf", 0),
    ("/usr/share/fonts/truetype/dejavu/DejaVuSansMono-Bold.ttf", 0),
]
PALETTE = [(0, 255, 170), (0, 190, 125), (150, 255, 215), (235, 255, 245)]  # greens only


def load_font(size):
    for path, idx in FONT_CANDIDATES:
        if Path(path).exists():
            font = ImageFont.truetype(path, size, index=idx)
            try:
                font.set_variation_by_name(b"Black")
            except (OSError, ValueError):
                pass  # not a variable font
            return font
    return ImageFont.load_default(size=size)


def text_layout(text, size):
    """Font and top-left origin that centre the logo in a (width, height) canvas."""
    w, h = size
    d = ImageDraw.Draw(Image.new("L", (1, 1)))
    fsize = w // 4
    font = load_font(fsize)
    while d.textlength(text, font=font) > w * 0.8:
        fsize -= 4
        font = load_font(fsize)
    l, t, r, b = d.textbbox((0, 0), text, font=font)
    return font, ((w - (r - l)) / 2 - l, (h - (b - t)) / 2 - t)


def text_mask(text, size):
    """White-on-black mask of the logo, centred in a (width, height) canvas."""
    mask = Image.new("L", size, 0)
    font, origin = text_layout(text, size)
    ImageDraw.Draw(mask).text(origin, text, font=font, fill=255)
    return mask


def glitch(img, shift, rng, slices=0):
    """Green/teal ghost split plus optional horizontal slice displacement."""
    lum = img.convert("L")
    zero = Image.new("L", img.size, 0)
    a = ImageChops.offset(lum, shift, 0)
    b = ImageChops.offset(lum, -shift, 0)
    ghost_a = Image.merge("RGB", (zero, a, a.point(lambda v: v * 170 // 255)))           # (0,255,170)
    ghost_b = Image.merge("RGB", (zero, b.point(lambda v: v * 110 // 255), b.point(lambda v: v * 80 // 255)))
    out = ImageChops.lighter(ImageChops.lighter(ghost_b, ghost_a), img)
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


LOGO = (235, 255, 245)
GLYPHS = "!<>-_/\\[]{}=+*^?#%&@$~:;|0123456789ABCDEFXZ"


def scramble_intro(text, size, fps, intro_s, rng, mask):
    """Cipher decode: every letter cycles random glyphs, then locks in turn, left to
    right, with a flash; the settled word takes one hard glitch hit."""
    font, (ox, oy) = text_layout(text, size)
    # one slot per letter at the letter's place in the final word; scrambled
    # glyphs are centred in their slot
    slot_x = [ox + font.getlength(text[:i]) for i in range(len(text))]
    slot_w = [font.getlength(ch) for ch in text]
    n, frames = len(text), []
    total = int(intro_s * fps)
    sec = lambda f: f / fps
    # the decode takes the first 2.3 s; the glitch hit fills the rest of --intro
    # except a short clean tail
    k = 1.0
    appear = [k * (0.25 + 0.07 * i) for i in range(n)]
    lock = [k * (0.95 + 0.26 * i) for i in range(n)]
    hit_at = 2.3
    hit_len = max(0.4, intro_s - hit_at - 0.2)
    cur = {i: rng.choice(GLYPHS) for i in range(n)}
    col = {i: rng.choice(PALETTE) for i in range(n)}
    for f in range(total):
        t = sec(f)
        img = Image.new("RGB", size, (0, 0, 0))
        d = ImageDraw.Draw(img)
        flash = False
        if t < appear[0]:  # blinking cursor before the decode starts
            if (f // 6) % 2 == 0:
                d.text((ox, oy), "_", font=font, fill=PALETTE[0])
        for i, ch in enumerate(text):
            x = slot_x[i]
            if t < appear[i]:
                continue
            if t >= lock[i]:
                since = t - lock[i]
                if since < 3 / fps:  # lock flash
                    flash = True
                    d.text((x, oy), ch, font=font, fill=PALETTE[0])
                else:
                    d.text((x, oy), ch, font=font, fill=LOGO)
                continue
            if f % 2 == 0:  # new random glyph every other frame
                cur[i] = rng.choice(GLYPHS)
                col[i] = rng.choice(PALETTE)
            # letters close to locking glimpse their real character
            if lock[i] - t < 0.25 * k and rng.random() < 0.35:
                cur[i] = ch
            fade = min(1.0, (t - appear[i]) / (0.15 * k))
            gx = x + (slot_w[i] - font.getlength(cur[i])) / 2
            d.text((gx, oy), cur[i], font=font, fill=tuple(int(c * (0.45 + 0.55 * fade)) for c in col[i]))
        if t >= lock[-1] + 3 / fps:  # settled: draw the exact logo the loop uses
            img = Image.new("RGB", size, (0, 0, 0))
            img.paste(LOGO, (0, 0), mask)
        if hit_at <= t < hit_at + hit_len:  # the glitch hit: stuttering, slowly decaying
            u = (t - hit_at) / hit_len
            p = (1 - u) ** 1.3
            surge = rng.random() < 0.25 * (1 - u) + 0.05  # random re-surges keep it alive
            amp = p * (1.0 if surge else rng.uniform(0.35, 0.7))
            img = glitch(img, int(3 + 44 * amp), rng, slices=int(2 + 22 * amp))
        elif t >= hit_at + hit_len:
            img = glitch(img, 3, rng)  # matches the loop's opening frame
        elif flash:
            img = glitch(img, 4, rng, slices=2)
        frames.append(img)
    return frames


def generate(text, size, fps, intro_s, loop_s, seed, style="scramble"):
    rng = random.Random(seed)
    mask = text_mask(text, size)
    if style == "scramble":
        intro = scramble_intro(text, size, fps, intro_s, rng, mask)
        return intro, idle_loop(mask, size, fps, loop_s, rng)
    px = mask.load()
    w, h = size
    step = max(3, w // 270)
    targets = [(x, y) for y in range(0, h, step) for x in range(0, w, step) if px[x, y] > 128]
    rng.shuffle(targets)
    dot = max(2, step - 1)

    particles = []
    for tx, ty in targets:
        ang = rng.uniform(0, 2 * math.pi)
        rad = rng.uniform(w * 0.45, w * 0.9)
        particles.append({
            "start": (w / 2 + rad * math.cos(ang), h / 2 + rad * math.sin(ang)),
            "target": (tx, ty),
            "spin": rng.uniform(1.5, 4.0) * rng.choice([-1, 1]),
            "delay": rng.uniform(0, 0.35),
            "colour": rng.choice(PALETTE),
        })

    def logo_frame():
        img = Image.new("RGB", size, (0, 0, 0))
        img.paste((235, 255, 245), (0, 0), mask)
        return img

    intro, n_intro = [], int(intro_s * fps)
    for f in range(n_intro):
        t = f / max(1, n_intro - 1)
        img = Image.new("RGB", size, (0, 0, 0))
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

    return intro, idle_loop(mask, size, fps, loop_s, rng)


def idle_loop(mask, size, fps, loop_s, rng):
    w, h = size
    base = Image.new("RGB", size, (0, 0, 0))
    base.paste(LOGO, (0, 0), mask)
    loop, n_loop = [], int(loop_s * fps)
    for f in range(n_loop):
        phase = f / n_loop
        shift = 2 + int(3 * (0.5 + 0.5 * math.sin(phase * 2 * math.pi)))
        burst = rng.random() < 0.12
        img = glitch(base, shift + (14 if burst else 0), rng, slices=6 if burst else 0)
        # faint scanline sweep
        d = ImageDraw.Draw(img, "RGBA")
        y = int(phase * h)
        d.rectangle([0, y, w, y + h // 120], fill=(0, 255, 170, 44))
        loop.append(img)
    return loop


def from_video(video, size, fps, intro_s):
    if not shutil.which("ffmpeg"):
        sys.exit("ffmpeg not found")
    tmp = Path(tempfile.mkdtemp(prefix="bootanim-"))
    w, h = size
    vf = (f"fps={fps},scale={w}:{h}:force_original_aspect_ratio=decrease,"
          f"pad={w}:{h}:(ow-iw)/2:(oh-ih)/2:black")
    subprocess.run(["ffmpeg", "-loglevel", "error", "-i", str(video), "-vf", vf,
                    str(tmp / "%05d.png")], check=True)
    frames = [Image.open(p).convert("RGB") for p in sorted(tmp.glob("*.png"))]
    shutil.rmtree(tmp)
    if not frames:
        sys.exit("no frames decoded from video")
    cut = min(len(frames) - 1, int(intro_s * fps))
    return frames[:cut], frames[cut:]


def write_zip(out, size, fps, intro, loop, fmt="png"):
    out.parent.mkdir(parents=True, exist_ok=True)
    desc = f"{size[0]} {size[1]} {fps}\n"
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
                if fmt == "jpg":  # bootanimation decodes any image format; JPEG keeps video small
                    img.save(buf, "JPEG", quality=82, optimize=True)
                else:
                    img.save(buf, "PNG", optimize=True)
                z.writestr(f"{name}/{i:05d}.{fmt}", buf.getvalue())
    return desc


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--out", type=Path, required=True)
    ap.add_argument("--preview", type=Path, help="also write a small GIF preview here")
    ap.add_argument("--text", default="ChaOS")
    ap.add_argument("--size", default="1344x2992", help="WIDTHxHEIGHT of the canvas")
    ap.add_argument("--fps", type=int, default=30)
    ap.add_argument("--intro", type=float, default=4.0, help="seconds of part0")
    ap.add_argument("--loop", type=float, default=1.5, help="seconds of looping part1 (generated mode)")
    ap.add_argument("--style", choices=["scramble", "particles"], default="scramble",
                    help="generated intro: cipher-decode scramble (default) or swirling particles")
    ap.add_argument("--seed", type=int, default=0xC4A05)
    ap.add_argument("--video", type=Path, help="convert this clip instead of generating")
    ap.add_argument("--format", choices=["png", "jpg"], default="png",
                    help="frame format; jpg suits --video (much smaller zip)")
    ap.add_argument("--zip", type=Path, help="use a ready-made bootanimation.zip (validated, copied as-is)")
    a = ap.parse_args()
    src_file = a.out.with_name("bootanimation.source")
    a.size = tuple(int(v) for v in a.size.lower().split("x")) if "x" in a.size else (int(a.size),) * 2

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
        intro, loop = generate(a.text, a.size, a.fps, a.intro, a.loop, a.seed, a.style)
    desc = write_zip(a.out, a.size, a.fps, intro, loop, a.format)
    src_file.write_text(f"video:{a.video.name}\n" if a.video else f"text:{a.text}\n")
    print(f"wrote {a.out} ({a.out.stat().st_size / 1e6:.1f} MB, {len(intro)}+{len(loop)} frames)")
    print("desc.txt:\n" + desc)

    if a.preview:
        pw = 270
        small = [f.resize((pw, pw * a.size[1] // a.size[0])) for f in intro + loop * 2]
        small[0].save(a.preview, save_all=True, append_images=small[1:],
                      duration=int(1000 / a.fps), loop=0)
        print(f"preview: {a.preview}")


if __name__ == "__main__":
    main()
