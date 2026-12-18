#!/usr/bin/env python3
"""ChaOS instrument wallpapers in the Waterfall style.

Usage: make_wallpaper_instruments.py eye|constellation|orbit out.png
"""
import math, sys, random
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parent))
from PIL import Image, ImageChops, ImageDraw, ImageFilter
from make_bootanimation import load_font
W, H = 1620, 2880
STOPS = [(0, (3, 8, 12)), (.16, (2, 34, 40)), (.42, (0, 120, 92)), (.68, (0, 235, 160)), (.86, (200, 255, 150)), (1, (255, 244, 214))]
WARM = [(0, (0, 0, 0)), (.5, (200, 96, 20)), (.85, (255, 190, 90)), (1, (255, 240, 205))]

def colour(lum, stops=STOPS):
    ch = []
    for c in range(3):
        l = []
        for v in range(256):
            t = v / 255
            for (t0, c0), (t1, c1) in zip(stops, stops[1:]):
                if t <= t1: l.append(int(c0[c] + (c1[c] - c0[c]) * (t - t0) / (t1 - t0))); break
        ch.append(lum.point(l))
    return Image.merge("RGB", ch)

def finish(lum, out, warm=None, floor=18):
    lum = ImageChops.screen(lum, lum.filter(ImageFilter.GaussianBlur(4)).point(lambda v: int(v * .7)))
    lum = ImageChops.screen(lum, lum.filter(ImageFilter.GaussianBlur(40)).point(lambda v: int(v * .5)))
    noise = Image.effect_noise((W, H), 40).point(lambda v: max(0, min(255, int((v - 128) * .5 + floor))))
    lum = ImageChops.add(lum, noise)
    fade = Image.new("L", (1, H)); fade.putdata([255 if y < H * .84 else int(255 * (1 - .6 * ((y - H * .84) / (H * .16)) ** 1.4)) for y in range(H)])
    fade = fade.resize((W, H))
    img = colour(ImageChops.multiply(lum, fade))
    if warm is not None:
        warm = ImageChops.screen(warm, warm.filter(ImageFilter.GaussianBlur(5)))
        warm = ImageChops.screen(warm, warm.filter(ImageFilter.GaussianBlur(46)).point(lambda v: int(v * .6)))
        img = ImageChops.screen(img, colour(ImageChops.multiply(warm, fade), WARM))
    img.save(out, "PNG", optimize=True); print("wrote", out)

def word(width, value):
    font = load_font(360); d = ImageDraw.Draw(Image.new("L", (1, 1))); tw = int(d.textlength("ChaOS", font=font))
    m = Image.new("L", (tw + 40, 420), 0); ImageDraw.Draw(m).text((20, 10), "ChaOS", font=font, fill=value)
    m = m.crop(m.getbbox()); return m.resize((width, int(m.height * width / m.width)), Image.LANCZOS)

def eye(out):
    """PAM-4 eye diagram: four signal levels, three stacked eyes."""
    rng = random.Random(7); lum = Image.new("L", (W, H), 0)
    mid, gap, ui, tau = H * .52, H * .205, W / 2, .105
    for _ in range(46):
        layer = Image.new("L", (W, H), 0); d = ImageDraw.Draw(layer)
        for _ in range(30):
            s = [rng.choice((-1.5, -.5, .5, 1.5)) for _ in range(6)]
            tk = [k - 2.0 + rng.gauss(0, .035) for k in range(5)]      # transitions at -2,-1,0,1,2 minus half
            off, pts = rng.gauss(0, .035), []
            for px in range(-12, W + 13, 12):
                t = (px - W / 2) / ui + .5
                v = s[0] + sum((s[k + 1] - s[k]) / (1 + math.exp(-(t - tk[k]) / tau)) for k in range(5))
                pts.append((px, mid - (v + off + rng.gauss(0, .012)) * gap))
            d.line(pts, fill=20, width=2)
        lum = ImageChops.add(lum, layer)
    w = word(int(W * .30), 120); lum.paste(w, ((W - w.width) // 2, int(mid - w.height / 2)), w)
    d = ImageDraw.Draw(lum)
    for lv in (-1.5, -.5, .5, 1.5):                                   # level ticks at the edges
        y = mid - lv * gap; d.line([(0, y), (26, y)], fill=150, width=3); d.line([(W - 26, y), (W, y)], fill=150, width=3)
    finish(lum, out)

def constellation(out):
    """64-QAM constellation with phase noise: the outer points smear into arcs."""
    rng = random.Random(11); hist = [0] * (W * H); cx, cy, sp = W / 2, H * .5, 176
    g, s, c = rng.gauss, math.sin, math.cos
    for i in range(8):
        for q in range(8):
            x0, y0 = (i - 3.5) * sp, (q - 3.5) * sp
            for _ in range(26000):
                a = g(0, .036); x = x0 * c(a) - y0 * s(a) + g(0, 13); y = x0 * s(a) + y0 * c(a) + g(0, 13)
                hist[int(cy + y) * W + int(cx + x)] += 1
    lut = [min(255, int(255 * (math.log1p(v) / math.log1p(60)) ** 1.5)) for v in range(max(hist) + 1)]
    lum = Image.frombytes("L", (W, H), bytes(lut[v] for v in hist))
    grid = Image.new("L", (W, H), 0); d = ImageDraw.Draw(grid)
    d.line([(cx, 0), (cx, H)], fill=46, width=2); d.line([(0, cy), (W, cy)], fill=46, width=2)
    for k in range(-4, 5):                                            # decision boundaries
        d.line([(cx + k * sp, cy - 4 * sp), (cx + k * sp, cy + 4 * sp)], fill=22, width=1)
        d.line([(cx - 4 * sp, cy + k * sp), (cx + 4 * sp, cy + k * sp)], fill=22, width=1)
    for r in (sp * .707, sp * 3.5 * 1.414, sp * 7.6):                 # amplitude rings
        d.ellipse([cx - r, cy - r, cx + r, cy + r], outline=30, width=2)
    w = word(int(W * .26), 110); grid.paste(w, (int(cx - w.width / 2), int(cy + 4 * sp + 150)), w)
    finish(ImageChops.add(lum, grid), out)

def orbit(out):
    """Aircraft scope: straight tracks pass through; one keeps circling."""
    rng = random.Random(23); lum = Image.new("L", (W, H), 0); warm = Image.new("L", (W, H), 0)
    d, dw = ImageDraw.Draw(lum), ImageDraw.Draw(warm); cx, cy = W * .5, H * .55
    sweep = Image.new("L", (W, H), 0); ds = ImageDraw.Draw(sweep); a0 = 318
    for i in range(90):                                               # sweep with a fading wake
        ds.pieslice([cx - 2400, cy - 2400, cx + 2400, cy + 2400], a0 - i - 1, a0 - i, fill=int(64 * (1 - i / 90) ** 2))
    lum = ImageChops.add(lum, sweep.filter(ImageFilter.GaussianBlur(3))); d = ImageDraw.Draw(lum)
    for k, r in enumerate(range(230, 2100, 230)):
        d.ellipse([cx - r, cy - r, cx + r, cy + r], outline=58 if k % 2 else 36, width=2)
    for a in range(0, 360, 30):
        r0, r1 = 60, 2400; d.line([(cx + r0 * math.cos(math.radians(a)), cy + r0 * math.sin(math.radians(a))), (cx + r1 * math.cos(math.radians(a)), cy + r1 * math.sin(math.radians(a)))], fill=26, width=1)
    for a in range(0, 360, 5):
        r0, r1 = 690 - (14 if a % 30 else 30), 690; ca, sa = math.cos(math.radians(a)), math.sin(math.radians(a))
        d.line([(cx + r0 * ca, cy + r0 * sa), (cx + r1 * ca, cy + r1 * sa)], fill=80, width=2)
    d.line([(cx, cy), (cx + 2400 * math.cos(math.radians(a0)), cy + 2400 * math.sin(math.radians(a0)))], fill=150, width=3)
    d.ellipse([cx - 9, cy - 9, cx + 9, cy + 9], fill=220)
    def head(dr, x, y, hd, v):
        p = [(x + 26 * math.cos(hd), y + 26 * math.sin(hd)), (x + 18 * math.cos(hd + 2.5), y + 18 * math.sin(hd + 2.5)), (x + 18 * math.cos(hd - 2.5), y + 18 * math.sin(hd - 2.5))]
        dr.polygon(p, fill=v)
    for _ in range(13):                                               # traffic passing through
        x, y, hd = rng.uniform(80, W - 80), rng.uniform(H * .2, H * .93), rng.uniform(0, 6.283)
        n, step, bend = rng.randrange(14, 34), rng.uniform(20, 30), rng.gauss(0, .012)
        for i in range(n):
            px, py = x - i * step * math.cos(hd - i * bend), y - i * step * math.sin(hd - i * bend)
            v = int(200 * (1 - i / n) ** 1.3) + 20; d.ellipse([px - 4, py - 4, px + 4, py + 4], fill=v)
        head(d, x, y, hd, 245)
    ox, oy, r = cx - 250, cy - 330, 196                               # the one that keeps circling
    n = 150
    for i in range(n):
        a = -1.1 + i * (1.85 * 6.283 / n); rr = r + 7 * math.sin(i * .21)
        px, py = ox + rr * math.cos(a), oy + rr * math.sin(a); v = int(40 + 215 * (i / n) ** 1.6)
        dw.ellipse([px - 5, py - 5, px + 5, py + 5], fill=v)
    head(dw, px, py, a + 1.571, 255)
    dw.rectangle([px + 34, py - 34, px + 96, py - 30], fill=200); dw.rectangle([px + 34, py - 34, px + 38, py + 4], fill=200)
    w = word(int(W * .26), 105); wx, wy = int(cx - w.width / 2), int(H * .875)
    blank = Image.new('L', (w.width + 120, w.height + 110), 255); hole = Image.new('L', (W, H), 255); hole.paste(0, (wx - 60, wy - 55, wx + w.width + 60, wy + w.height + 55))
    lum = ImageChops.multiply(lum, hole.filter(ImageFilter.GaussianBlur(24))); lum.paste(w, (wx, wy), w)
    finish(lum, out, warm)

if __name__ == "__main__":
    {"eye": eye, "constellation": constellation, "orbit": orbit}[sys.argv[1]](sys.argv[2])
