#!/usr/bin/env python3
"""ChaOS "Waterfall" wallpaper: an SDR waterfall with ChaOS keyed into the band. Usage: make_wallpaper_waterfall.py out.png"""
import math, sys, random
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parent))
from PIL import Image, ImageChops, ImageDraw, ImageFilter
from make_bootanimation import load_font
W, H = 1620, 2880
rng = random.Random(0xC4A05)
TOP = int(H * 0.17)          # spectrum scope above, waterfall below

# --- signals, drawn as "power" on a black layer -------------------------------------------
sig = Image.new("L", (W, H), 0); d = ImageDraw.Draw(sig)
for _ in range(11):          # steady carriers with slow drift, some keyed on and off
    x, w, p = rng.randrange(40, W - 40), rng.choice([2, 2, 3, 4, 6]), rng.randrange(110, 235)
    amp, per, ph = rng.uniform(0, 7), rng.uniform(300, 900), rng.uniform(0, 6)
    keyed = rng.random() < .45; y = TOP
    while y < H:
        seg = rng.randrange(30, 260) if keyed else H
        if not keyed or rng.random() < .6:
            pts = [(x + amp * math.sin(yy / per * 6.283 + ph), yy) for yy in range(y, min(H, y + seg), 6)]
            if len(pts) > 1: d.line(pts, fill=p, width=w)
        y += seg
for _ in range(5):           # wide channels that burst
    x, w = rng.randrange(60, W - 220), rng.randrange(46, 150); y = TOP
    while y < H:
        h = rng.randrange(6, 70)
        if rng.random() < .42: d.rectangle([x, y, x + w, y + h], fill=rng.randrange(70, 150))
        y += h + rng.randrange(2, 90)
for _ in range(3):           # chirps sweeping a band
    x, w, sl = rng.randrange(60, W - 260), rng.randrange(120, 230), rng.choice([44, 60, 82])
    y0 = rng.randrange(TOP, H - 700); n = rng.randrange(7, 16)
    for i in range(n):
        if rng.random() < .85: d.line([(x, y0 + i * sl), (x + w, y0 + (i + 1) * sl)], fill=190, width=3)
bx, bw = rng.randrange(100, W - 500), 380   # frequency hopper
for y in range(TOP, H, 9):
    if rng.random() < .55:
        hx = bx + rng.randrange(0, bw // 10) * 10
        d.rectangle([hx, y, hx + 8, y + 7], fill=rng.randrange(120, 220))
# the word, keyed into the band like waterfall art
font = load_font(360); tw = int(d.textlength("ChaOS", font=font))
word = Image.new("L", (tw + 40, 420), 0); ImageDraw.Draw(word).text((20, 10), "ChaOS", font=font, fill=255)
word = word.crop(word.getbbox())
word = word.resize((int(W * .74), int(word.height * W * .74 / word.width * 1.55)), Image.LANCZOS)
wx, wy = (W - word.width) // 2, int(H * .50)
d.rectangle([wx - 26, wy - 40, wx + word.width + 26, wy + word.height + 40], fill=0)
sig.paste(255, (wx, wy), word)

# speckle the signals the way a real FFT does, then let them bleed a little
sp = Image.effect_noise((W, H), 70).point(lambda v: min(255, 120 + v // 2 + (v - 128)))
sig = ImageChops.multiply(sig, sp).filter(ImageFilter.GaussianBlur(1.1))
# --- noise floor with a slow band shape across frequency ----------------------------------
floor = Image.effect_noise((W, H), 46).point(lambda v: max(0, min(255, int((v - 128) * .62 + 30))))
shape = Image.new("L", (16, 1)); shape.putdata([rng.randrange(120, 255) for _ in range(16)])
floor = ImageChops.multiply(floor, shape.resize((W, H), Image.BICUBIC))
pw = ImageChops.add(floor, sig)

# --- scope: average power per frequency bin, drawn as a trace -----------------------------
col = pw.crop((0, TOP, W, H)).resize((W, 1), Image.BOX).load()
ImageDraw.Draw(pw).rectangle([0, 0, W, TOP], fill=0)
scope = Image.new("L", (W, TOP), 0); sd = ImageDraw.Draw(scope)
base, top = TOP - 40, int(TOP * .40)
ys = [base - (base - top) * min(1.0, (col[x, 0] - 22) / 60) - rng.uniform(0, 9) for x in range(W)]
fill = Image.new("L", (W, TOP), 0)
ImageDraw.Draw(fill).polygon([(0, TOP)] + list(enumerate(ys)) + [(W, TOP)], fill=46)
sd.line(list(enumerate(ys)), fill=235, width=3)
scope = ImageChops.add(ImageChops.add(scope, scope.filter(ImageFilter.GaussianBlur(9))), fill)
for gx in range(0, W, W // 12): sd2 = ImageDraw.Draw(scope); sd2.line([(gx, TOP - 22), (gx, TOP - 6)], fill=90, width=2)
pw.paste(scope, (0, 0))
ImageDraw.Draw(pw).line([(0, TOP), (W, TOP)], fill=70, width=2)

pw = ImageChops.screen(pw, pw.filter(ImageFilter.GaussianBlur(22)).point(lambda v: int(v * .55)))
fade = Image.new("L", (1, H)); fade.putdata([255 if y < H * .84 else int(255 * (1 - .6 * ((y - H * .84) / (H * .16)) ** 1.4)) for y in range(H)])
pw = ImageChops.multiply(pw, fade.resize((W, H)))
stops = [(0, (3, 8, 12)), (.16, (2, 34, 40)), (.42, (0, 120, 92)), (.68, (0, 235, 160)), (.86, (200, 255, 150)), (1, (255, 244, 214))]
chans = []
for ch in range(3):
    l = []
    for v in range(256):
        t = v / 255
        for (t0, c0), (t1, c1) in zip(stops, stops[1:]):
            if t <= t1: l.append(int(c0[ch] + (c1[ch] - c0[ch]) * (t - t0) / (t1 - t0))); break
    chans.append(pw.point(l))
Image.merge("RGB", chans).save(sys.argv[1], "PNG", optimize=True); print("wrote", sys.argv[1])
