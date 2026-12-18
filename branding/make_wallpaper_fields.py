#!/usr/bin/env python3
"""More ChaOS wallpapers in the Waterfall style.

Usage: make_wallpaper_fields.py hookecho|entropy|tremor|divergence|curve out.png

hookecho    weather radar: a supercell with a hook echo, in radar gates, with a warning polygon
entropy     a firmware image laid along a space-filling curve and coloured by byte entropy
tremor      seismograph drum sheet: quiet traces, then an earthquake
divergence  double pendulums released a hair apart: together at first, then nothing alike
curve       the points of an elliptic curve over a small prime field, with one point addition
"""
import math, random, sys
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parent))
from PIL import Image, ImageChops, ImageDraw, ImageFilter
from make_wallpaper_instruments import W, H, STOPS, WARM, colour, finish, word

INK = (3, 8, 12)


def fbm(rng_seed, lo=128, amp=1.0):
    """Cheap fractal noise: small noise fields scaled up and averaged. Returns L, mean about 128."""
    out = None
    for i, (div, wt) in enumerate(((90, .5), (36, .3), (14, .2))):
        random.seed(rng_seed + i)
        n = Image.effect_noise((max(2, W // div), max(2, H // div)), 60).resize((W // 4, H // 4), Image.BICUBIC)
        out = n.point(lambda v, wt=wt: int(v * wt)) if out is None else ImageChops.add(out, n.point(lambda v, wt=wt: int(v * wt)))
    return out


def grade(img, out, fade_from=.84):
    """Shared finish for the full-colour pieces: grain and the bottom fade for the dock."""
    fade = Image.new("L", (1, H)); fade.putdata([255 if y < H * fade_from else int(255 * (1 - .6 * ((y - H * fade_from) / (H * (1 - fade_from))) ** 1.4)) for y in range(H)])
    fade = fade.resize((W, H))
    img = Image.composite(img, Image.new("RGB", (W, H), INK), fade)
    grain = Image.effect_noise((W, H), 9).point(lambda v: max(0, v - 128) // 3)
    img = ImageChops.add(img, Image.merge("RGB", [grain] * 3))
    img.save(out, "PNG", optimize=True); print("wrote", out)


def hookecho(out):
    rng = random.Random(41); q = 4; w, h = W // q, H // q
    f = Image.new("L", (w, h), 0); d = ImageDraw.Draw(f)
    cx, cy = w * .56, h * .47
    d.ellipse([cx - 150, cy - 250, cx + 190, cy + 40], fill=70)                  # anvil rain, wide and light
    for i in range(40):                                                           # forward flank, trailing up and right
        t = i / 39; x, y, r = cx + 20 + 150 * t, cy - 40 - 230 * t, 62 - 26 * t
        d.ellipse([x - r, y - r, x + r, y + r], fill=int(150 - 40 * t))
    d.ellipse([cx - 52, cy - 70, cx + 62, cy + 44], fill=215)                     # core
    d.ellipse([cx - 22, cy - 40, cx + 34, cy + 16], fill=255)
    for i in range(60):                                                           # the hook, curling round the inflow notch
        a = math.radians(200 - i * 4.3); rr = 58 - i * .42
        x, y, r = cx - 34 + rr * math.cos(a), cy + 66 - rr * math.sin(a) * .95, 15 - i * .13
        d.ellipse([x - r, y - r, x + r, y + r], fill=int(235 - i * 1.2))
    for i in range(9):                                                            # a broken line of cells behind it
        x, y, r = w * .1 + i * 26 + rng.uniform(-8, 8), h * .30 + i * 44 + rng.uniform(-10, 10), rng.uniform(12, 26)
        d.ellipse([x - r, y - r * 1.5, x + r, y + r * 1.5], fill=rng.randrange(110, 215))
    f = f.filter(ImageFilter.GaussianBlur(7))
    f = ImageChops.multiply(f, fbm(5).point(lambda v: max(0, min(255, int((v - 128) * 3.4 + 190)))))
    f = ImageChops.add(f, fbm(9).point(lambda v: max(0, int((v - 150) * 1.1))))   # scattered light showers
    fp = f.load()
    dbz = [(4, 150, 160), (2, 110, 190), (6, 60, 190), (2, 200, 40), (1, 160, 20), (0, 112, 8), (245, 235, 20), (226, 180, 0),
           (250, 140, 0), (245, 20, 20), (200, 0, 0), (160, 0, 0), (240, 0, 235), (150, 80, 200), (250, 250, 250)]
    pal = list(INK) + [c for rgb in dbz for c in rgb]
    sx, sy, gate, naz = W * .16, H * .95, 10.0, 600                                # radar site, gate length, rays per turn
    cache, buf, hyp, atan = {}, bytearray(W * H), math.hypot, math.atan2
    k = naz / (2 * math.pi)
    for y in range(H):
        dy = y - sy; row = y * W
        for x in range(W):
            dx = x - sx; g = int(hyp(dx, dy) / gate); a = int(atan(dy, dx) * k)
            key = g * 4096 + a + 2048
            v = cache.get(key)
            if v is None:
                r, th = (g + .5) * gate, (a + .5) / k
                px, py = int((sx + r * math.cos(th)) / q), int((sy + r * math.sin(th)) / q)
                p = fp[px, py] if 0 <= px < w and 0 <= py < h else 0
                if g < 14 and (g * 7 + a * 13) % 5 < 2: p = max(p, 70 + (g * 31 + a * 17) % 70)   # ground clutter at the site
                v = cache[key] = 0 if p < 46 else min(15, 1 + int((p - 46) / 14))
            buf[row + x] = v
    radar = Image.frombytes("P", (W, H), bytes(buf)); radar.putpalette(pal + [0] * (768 - len(pal))); radar = radar.convert("RGB")
    lines = Image.new("L", (W, H), 0); d = ImageDraw.Draw(lines)
    for r in range(300, 3600, 300): d.ellipse([sx - r, sy - r, sx + r, sy + r], outline=60, width=2)
    for a in range(0, 360, 15):
        d.line([(sx, sy), (sx + 3600 * math.cos(math.radians(a)), sy + 3600 * math.sin(math.radians(a)))], fill=36, width=1)
    wd = word(int(W * .26), 150); lines.paste(wd, (int(W * .93 - wd.width), int(H * .865)), wd)
    img = ImageChops.screen(radar, colour(lines))
    box = Image.new("L", (W, H), 0); d = ImageDraw.Draw(box)                      # warning polygon round the hook
    hx, hy = cx * q, cy * q
    poly = [(hx - 250, hy + 380), (hx - 330, hy + 70), (hx + 330, hy - 250), (hx + 520, hy + 30), (hx + 40, hy + 470)]
    d.line(poly + [poly[0]], fill=255, width=7, joint="curve")
    box = ImageChops.screen(box, box.filter(ImageFilter.GaussianBlur(10)))
    img = ImageChops.screen(img, Image.merge("RGB", [box, box.point(lambda v: v // 9), box.point(lambda v: int(v * .55))]))
    img = ImageChops.screen(img, img.filter(ImageFilter.GaussianBlur(26)).point(lambda v: int(v * .35)))
    grade(img, out)


def gilbert(x, y, ax, ay, bx, by):
    """Generalised Hilbert curve over any rectangle (Jakub Cerveny's construction)."""
    w, h = abs(ax + ay), abs(bx + by)
    sg = lambda v: (v > 0) - (v < 0)
    dax, day, dbx, dby = sg(ax), sg(ay), sg(bx), sg(by)
    if h == 1:
        for _ in range(w): yield x, y; x += dax; y += day
        return
    if w == 1:
        for _ in range(h): yield x, y; x += dbx; y += dby
        return
    ax2, ay2, bx2, by2 = ax // 2, ay // 2, bx // 2, by // 2
    if 2 * w > 3 * h:
        if abs(ax2 + ay2) % 2 and w > 2: ax2 += dax; ay2 += day
        yield from gilbert(x, y, ax2, ay2, bx, by)
        yield from gilbert(x + ax2, y + ay2, ax - ax2, ay - ay2, bx, by)
    else:
        if abs(bx2 + by2) % 2 and h > 2: bx2 += dbx; by2 += dby
        yield from gilbert(x, y, bx2, by2, ax2, ay2)
        yield from gilbert(x + bx2, y + by2, ax, ay, bx - bx2, by - by2)
        yield from gilbert(x + (ax - dax) + (bx2 - dbx), y + (ay - day) + (by2 - dby), -bx2, -by2, -(ax - ax2), -(ay - ay2))


def entropy(out):
    rng = random.Random(1337); cell = 20; cols, top = W // cell, 25; rows = H // cell - top
    path = list(gilbert(0, 0, 0, rows, cols, 0)); n = len(path)
    # a made-up firmware image: (share of the file, mean entropy in bits/8, wobble)
    layout = [(.012, .30, .05), (.11, .63, .05), (.035, .45, .04), (.02, .01, 0), (.27, .975, .008), (.015, .02, 0),
              (.09, .66, .06), (.05, .50, .07), (.19, .998, .002), (.012, .90, .03), (.06, .60, .05), (.03, .03, 0),
              (.066, .97, .01), (.04, .0, 0)]
    ent = []
    for share, mean, wob in layout:
        m = round(share * n); drift = 0.0
        for _ in range(m):
            drift = drift * .9 + rng.gauss(0, wob * .45)
            ent.append(max(0.0, min(1.0, mean + drift + rng.gauss(0, wob * .4))))
    ent = (ent + [0.0] * n)[:n]
    stops = [(0, (5, 14, 18)), (.12, (4, 40, 44)), (.45, (0, 120, 92)), (.72, (0, 235, 160)), (.9, (92, 70, 215)), (.97, (150, 84, 235)), (1, (196, 120, 250))]
    def col(e, gain):
        for (t0, c0), (t1, c1) in zip(stops, stops[1:]):
            if e <= t1: return tuple(min(255, int((c0[i] + (c1[i] - c0[i]) * (e - t0) / (t1 - t0)) * gain)) for i in range(3))
    img = Image.new("RGB", (W, H), INK); d = ImageDraw.Draw(img); oy = top * cell
    for (cx, cy), e in zip(path, ent):
        x, y = cx * cell, oy + cy * cell
        d.rounded_rectangle([x + 2, y + 2, x + cell - 3, y + cell - 3], radius=4, fill=col(e, rng.uniform(.5, .86) if e > .05 else 1))
    img = ImageChops.screen(img, img.filter(ImageFilter.GaussianBlur(14)).point(lambda v: int(v * .45)))
    # entropy against file offset, the plot a firmware analyst reads first
    scope = Image.new("L", (W, H), 0); d = ImageDraw.Draw(scope); base, hi = oy - 60, int(oy * .42)
    win = 36; sm = [sum(ent[max(0, i - win):i + win]) / len(ent[max(0, i - win):i + win]) for i in range(0, n, max(1, n // W))]
    pts = [(i * W / (len(sm) - 1), base - (base - hi) * v) for i, v in enumerate(sm)]
    fill = Image.new("L", (W, H), 0); ImageDraw.Draw(fill).polygon([(0, base)] + pts + [(W, base)], fill=34)
    d.line(pts, fill=235, width=4, joint="curve"); d.line([(0, base), (W, base)], fill=70, width=2)
    for i in range(0, 17): d.line([(i * W / 16, base), (i * W / 16, base + (18 if i % 4 == 0 else 9))], fill=90, width=2)
    scope = ImageChops.add(ImageChops.add(scope, scope.filter(ImageFilter.GaussianBlur(9))), fill)
    img = ImageChops.screen(img, colour(scope))
    grade(img, out, .86)


def tremor(out):
    rng = random.Random(77); lum = Image.new("L", (W, H), 0); warm = Image.new("L", (W, H), 0)
    d, dw = ImageDraw.Draw(lum), ImageDraw.Draw(warm)
    rows, y0 = 50, H * .19
    ph = [rng.uniform(0, 6.283) for _ in range(6)]
    t_p = 19 * W + W * .34; t_s = t_p + W * .42; t_a = 31 * W + W * .6      # P wave, S wave, an aftershock
    def env(t):
        e = 0.0
        if t > t_p: e += .16 * min(1, (t - t_p) / 60) * math.exp(-(t - t_p) / (W * .5))
        if t > t_s: e += 1.0 * min(1, (t - t_s) / 90) * math.exp(-(t - t_s) / (W * .42))
        if t > t_a: e += .30 * min(1, (t - t_a) / 70) * math.exp(-(t - t_a) / (W * .22))
        return e
    for r in range(rows):
        base = y0 + r * (H * .70 / rows)
        quiet, loud, was = [], [], False
        for x in range(0, W + 3, 3):
            t = r * W + x; e = env(t)
            micro = 5 * math.sin(t / 47 + ph[0]) + 3.5 * math.sin(t / 19 + ph[1]) + 2 * math.sin(t / 7.3 + ph[2]) + rng.gauss(0, 1.6)
            quake = e * 330 * (.62 * math.sin(t / (5.2 + 3 * min(1, e)) + ph[3]) + .38 * math.sin(t / 2.9 + ph[4]) + rng.gauss(0, .28))
            p = (x, base + micro + max(-360, min(360, quake)))
            if e > .035:
                if not was and quiet: loud.append(quiet[-1])
                loud.append(p); was = True
            else:
                if was:
                    if len(loud) > 1: dw.line(loud, fill=215, width=2)
                    quiet, loud, was = [loud[-1]] if loud else [], [], False
                quiet.append(p)
                continue
            if len(quiet) > 1: d.line(quiet, fill=150, width=2)
            quiet = []
        if len(quiet) > 1: d.line(quiet, fill=150, width=2)
        if len(loud) > 1: dw.line(loud, fill=215, width=2)
        d.line([(0, base), (16, base)], fill=200, width=3)                  # hour ticks down the edge
    wd = word(int(W * .26), 110); wx, wy = int(W * .5 - wd.width / 2), int(H * .915); lum.paste(wd, (wx, wy), wd)
    finish(lum, out, warm, floor=14)


def divergence(out):
    g, n, dt, steps = 9.81, 7, .0015, 30000
    def acc(a1, a2, w1, w2):
        dl = a1 - a2; den = 3 - math.cos(2 * dl)
        d1 = (-3 * g * math.sin(a1) - g * math.sin(a1 - 2 * a2) - 2 * math.sin(dl) * (w2 * w2 + w1 * w1 * math.cos(dl))) / den
        d2 = (2 * math.sin(dl) * (2 * w1 * w1 + 2 * g * math.cos(a1) + w2 * w2 * math.cos(dl))) / den
        return d1, d2
    px, py, L = W * .5, H * .40, W * .235
    tints = [(0, 255, 170), (40, 240, 200), (70, 210, 235), (100, 170, 255), (140, 120, 255), (190, 110, 255), (240, 130, 240)]
    img = Image.new("RGB", (W, H), (0, 0, 0)); arms = Image.new("L", (W, H), 0); da = ImageDraw.Draw(arms)
    for i in range(n):
        a1, a2, w1, w2 = 2.42 + i * 4e-4, 2.05, 0.0, 0.0; pts = []
        for s in range(steps):                                              # RK4
            k1 = (w1, w2) + acc(a1, a2, w1, w2)
            k2 = (w1 + k1[2] * dt / 2, w2 + k1[3] * dt / 2) + acc(a1 + k1[0] * dt / 2, a2 + k1[1] * dt / 2, w1 + k1[2] * dt / 2, w2 + k1[3] * dt / 2)
            k3 = (w1 + k2[2] * dt / 2, w2 + k2[3] * dt / 2) + acc(a1 + k2[0] * dt / 2, a2 + k2[1] * dt / 2, w1 + k2[2] * dt / 2, w2 + k2[3] * dt / 2)
            k4 = (w1 + k3[2] * dt, w2 + k3[3] * dt) + acc(a1 + k3[0] * dt, a2 + k3[1] * dt, w1 + k3[2] * dt, w2 + k3[3] * dt)
            a1 += dt * (k1[0] + 2 * k2[0] + 2 * k3[0] + k4[0]) / 6; a2 += dt * (k1[1] + 2 * k2[1] + 2 * k3[1] + k4[1]) / 6
            w1 += dt * (k1[2] + 2 * k2[2] + 2 * k3[2] + k4[2]) / 6; w2 += dt * (k1[3] + 2 * k2[3] + 2 * k3[3] + k4[3]) / 6
            if s % 4 == 0: pts.append((px + L * (math.sin(a1) + math.sin(a2)), py + L * (math.cos(a1) + math.cos(a2))))
        layer = Image.new("L", (W, H), 0); ImageDraw.Draw(layer).line(pts, fill=150, width=2, joint="curve")
        layer = ImageChops.screen(layer, layer.filter(ImageFilter.GaussianBlur(5)).point(lambda v: int(v * .8)))
        img = ImageChops.add(img, Image.merge("RGB", [layer.point(lambda v, c=c: v * c // 255) for c in tints[i]]))
        ex, ey = px + L * math.sin(a1), py + L * math.cos(a1); tx, ty = pts[-1]
        da.line([(px, py), (ex, ey), (tx, ty)], fill=120, width=3); da.ellipse([ex - 9, ey - 9, ex + 9, ey + 9], fill=200); da.ellipse([tx - 13, ty - 13, tx + 13, ty + 13], fill=255)
    da.ellipse([px - 11, py - 11, px + 11, py + 11], fill=255)
    wd = word(int(W * .26), 105); arms.paste(wd, (int(W * .5 - wd.width / 2), int(H * .875)), wd)
    img = ImageChops.screen(img, img.filter(ImageFilter.GaussianBlur(38)).point(lambda v: int(v * .5)))
    img = ImageChops.add(ImageChops.add(img, Image.new("RGB", (W, H), INK)), Image.merge("RGB", [arms.point(lambda v: int(v * .86)), arms, arms.point(lambda v: int(v * .95))]))
    grade(img, out)


def curve(out):
    p, a, b = 149, 0, 7                                                      # y^2 = x^3 + 7, the Bitcoin curve's equation, over a small field
    pts = [(x, y) for x in range(p) for y in range(p) if (y * y - x * x * x - a * x - b) % p == 0]
    mx, top, bot = W * .06, H * .17, H * .85
    X = lambda x: mx + x * (W - 2 * mx) / (p - 1); Y = lambda y: bot - y * (bot - top) / (p - 1)
    lum = Image.new("L", (W, H), 0); warm = Image.new("L", (W, H), 0); d, dw = ImageDraw.Draw(lum), ImageDraw.Draw(warm)
    d.line([(0, Y((p - 1) / 2)), (W, Y((p - 1) / 2))], fill=44, width=2)     # the mirror line: every point has a twin
    for x, y in pts: d.ellipse([X(x) - 7, Y(y) - 7, X(x) + 7, Y(y) + 7], fill=205)
    rng = random.Random(3); pool = [q for q in pts if q[1]]
    while True:                                                              # a pair whose chord has a gentle slope, so it wraps only a few times
        P, Q = rng.sample(pool, 2)
        if P[0] != Q[0] and abs(P[0] - Q[0]) > 30:
            m = (Q[1] - P[1]) * pow(Q[0] - P[0], -1, p) % p
            if m in (2, 3, p - 2, p - 3): break
    rx = (m * m - P[0] - Q[0]) % p; ry = (m * (P[0] - rx) - P[1]) % p
    prev = None                                                              # the chord through P and Q, wrapping round the field
    for i in range(0, (p - 1) * 8 + 1):
        x = i / 8; y = (P[1] + (m if m < p / 2 else m - p) * (x - P[0])) % p
        cur = (X(x), Y(y))
        if prev and abs(cur[1] - prev[1]) < (bot - top) / 3 and y <= p - 1: dw.line([prev, cur], fill=120, width=3)
        prev = cur if y <= p - 1 else None
    for (x, y), r in ((P, 26), (Q, 26), ((rx, (-ry) % p), 20), ((rx, ry), 34)):
        dw.ellipse([X(x) - r, Y(y) - r, X(x) + r, Y(y) + r], outline=255, width=5); dw.ellipse([X(x) - 8, Y(y) - 8, X(x) + 8, Y(y) + 8], fill=255)
    dw.line([(X(rx), Y((-ry) % p)), (X(rx), Y(ry))], fill=150, width=3)      # reflect: that is P + Q
    wd = word(int(W * .26), 110); lum.paste(wd, (int(W * .5 - wd.width / 2), int(H * .895)), wd)
    finish(lum, out, warm, floor=14)


if __name__ == "__main__":
    {"hookecho": hookecho, "entropy": entropy, "tremor": tremor, "divergence": divergence, "curve": curve}[sys.argv[1]](sys.argv[2])
