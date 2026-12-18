#!/usr/bin/env python3
"""ChaOS "Attractor" wallpaper: density render of a Clifford strange attractor. Usage: make_wallpaper_attractor.py out.png"""
import math, sys, random
from array import array
from multiprocessing import Pool
from PIL import Image, ImageChops, ImageFilter
W, H = 1620, 2880
A, B, C, D = 1.7, 1.7, 0.6, 1.2
N, PROCS = 9_000_000, 8
X0, X1, Y0, Y1 = -1.62, 1.62, -2.22, 2.22   # clifford bounds: |x|<=1+|c|, |y|<=1+|d|
MX, MY = 0.03, 0.045                        # margins as a fraction of the frame

def work(seed):
    rng = random.Random(seed)
    s, c = math.sin, math.cos
    cnt = array("I", bytes(4 * W * H)); col = array("f", bytes(4 * W * H))
    x, y = rng.uniform(-.5, .5), rng.uniform(-.5, .5)
    sx = W * (1 - 2 * MX) / (X1 - X0); ox = W * MX - X0 * sx
    sy = H * (1 - 2 * MY) / (Y1 - Y0); oy = H * MY - Y0 * sy
    for i in range(N + 50):
        nx = s(A * y) + C * c(A * x); ny = s(B * x) + D * c(B * y)
        if i >= 50:
            k = int(ny * sy + oy) * W + int(nx * sx + ox)
            cnt[k] += 1
            col[k] += abs(nx - x) + abs(ny - y)   # step length: how violently this point was thrown
        x, y = nx, ny
    return cnt.tobytes(), col.tobytes()

if __name__ == "__main__":
    out = sys.argv[1]
    with Pool(PROCS) as p:
        res = p.map(work, range(11, 11 + PROCS))
    cnt = array("I", bytes(4 * W * H)); col = array("f", bytes(4 * W * H))
    for cb, fb in res:
        c2 = array("I"); c2.frombytes(cb); f2 = array("f"); f2.frombytes(fb)
        cnt = array("I", map(int.__add__, cnt, c2)); col = array("f", map(float.__add__, col, f2))
    srt = sorted(v for v in cnt if v)
    hi = srt[int(len(srt) * 0.9992)]
    lg = math.log1p
    k = 1.0 / lg(hi)
    lum = Image.frombytes("L", (W, H), bytes(min(255, int(255 * (lg(v) * k) ** 1.45)) for v in cnt))
    mix = Image.frombytes("L", (W, H), bytes(min(255, max(0, int((f / v - 0.9) * 105))) if v else 0 for v, f in zip(cnt, col)))
    mix = mix.filter(ImageFilter.GaussianBlur(5))
    lum = ImageChops.screen(lum, lum.filter(ImageFilter.GaussianBlur(3)).point(lambda v: int(v * .6)))
    bloom = lum.filter(ImageFilter.GaussianBlur(60)).point(lambda v: int(v * .5))
    lum = ImageChops.screen(lum, bloom)
    def ramp(stops):
        chans = []
        for ch in range(3):
            l = []
            for v in range(256):
                t = v / 255
                for (t0, c0), (t1, c1) in zip(stops, stops[1:]):
                    if t <= t1:
                        l.append(int(c0[ch] + (c1[ch] - c0[ch]) * (t - t0) / (t1 - t0))); break
            chans.append(lum.point(l))
        return Image.merge("RGB", chans)
    ink = (4, 8, 13)
    green = ramp([(0, ink), (.3, (0, 70, 60)), (.6, (0, 200, 135)), (.85, (60, 255, 190)), (1, (240, 255, 248))])
    violet = ramp([(0, ink), (.3, (44, 20, 110)), (.6, (128, 70, 255)), (.85, (190, 160, 255)), (1, (250, 245, 255))])
    img = Image.composite(violet, green, mix)
    grain = Image.effect_noise((W, H), 8).point(lambda v: max(0, v - 128) // 3)
    img = ImageChops.add(img, Image.merge("RGB", [grain] * 3))
    img.save(out, "PNG", optimize=True); print("wrote", out)
