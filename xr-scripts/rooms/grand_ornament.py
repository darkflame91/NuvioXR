# /// script
# requires-python = ">=3.11"
# dependencies = ["numpy", "pillow", "scipy"]
# ///
"""Grand theater (P7.5): draws the plaster ornaments as height maps, by code only (no scans, no downloads).

    uv run xr-scripts/rooms/grand_ornament.py <out folder>

Everything is made of strokes with a round cross-section: an acanthus leaf is a rib with curled lobes, a scroll is a
spiral with leaves. Output: <name>.npy, float32 0..1, row 0 = bottom edge; grand_build.py lays them over the mouldings.
"""

import sys
from pathlib import Path

import numpy as np
from PIL import Image
from scipy import ndimage

rng = np.random.default_rng(5)


class Relief:
    """A height map in units: `w` x `h` units, `res` pixels per unit; wraps in x (and in y if asked)."""

    def __init__(self, w, h, res, wrap_x=True, wrap_y=False):
        self.w, self.h, self.res, self.wrap = w, h, res, (wrap_x, wrap_y)
        self.z = np.zeros((round(h * res), round(w * res)), np.float32)

    def dab(self, x, y, r, top, dome=1.0, base=0.0):
        """A dome of radius r whose top is at height `top`; dome = how much of it is round."""
        n = max(1, int(np.ceil(r * self.res)))
        cx, cy = x * self.res, y * self.res
        ix, iy = int(np.floor(cx)), int(np.floor(cy))
        gx, gy = np.arange(ix - n, ix + n + 1), np.arange(iy - n, iy + n + 1)
        d2 = ((gx + 0.5 - cx)[None] ** 2 + (gy + 0.5 - cy)[:, None] ** 2) / (r * self.res) ** 2
        z = np.where(d2 < 1, top * (1 - dome + dome * np.sqrt(np.maximum(1 - d2, 0))) + base, 0)
        H, W = self.z.shape
        keep_x = np.ones(len(gx), bool) if self.wrap[0] else (gx >= 0) & (gx < W)
        keep_y = np.ones(len(gy), bool) if self.wrap[1] else (gy >= 0) & (gy < H)
        if not keep_x.any() or not keep_y.any():
            return
        at = np.ix_(gy[keep_y] % H, gx[keep_x] % W)
        self.z[at] = np.maximum(self.z[at], z[np.ix_(keep_y, keep_x)])

    def stroke(self, p, r, top, dome=1.0):
        """Domes along the points p (n, 2); r and top per point or constant."""
        p = np.asarray(p, float)
        r, top = np.broadcast_to(r, len(p)), np.broadcast_to(top, len(p))
        s = np.concatenate([[0], np.cumsum(np.hypot(*np.diff(p, axis=0).T))])
        step = max(0.7 / self.res, float(np.median(r)) * 0.12)
        t = np.linspace(0, s[-1], max(2, int(s[-1] / step)))
        for x, y, a, b in zip(np.interp(t, s, p[:, 0]), np.interp(t, s, p[:, 1]), np.interp(t, s, r), np.interp(t, s, top)):
            if a * self.res > 0.4:
                self.dab(x, y, a, b, dome)


def curve(x, y, angle, length, curl, n=40, curl2=0.0):
    """A line that starts in a direction and bends by `curl` radians in all (curl2: more towards the end)."""
    t = np.linspace(0, 1, n)
    a = angle + curl * t + curl2 * t ** 3
    return np.stack([x + np.cumsum(np.cos(a)) * length / n, y + np.cumsum(np.sin(a)) * length / n], 1), a


def leaf(r, x, y, angle, length, curl, width=0.32, top=0.8, lobes=6, curl2=0.0):
    """Acanthus: a rib, lobes that spring from it and curl forward, each with a lifted edge."""
    p, a = curve(x, y, angle, length, curl, curl2=curl2)
    t = np.linspace(0, 1, len(p))
    for i in range(lobes):
        k = (i + 0.4) / lobes
        j = int(k * (len(p) - 1))
        size = length * width * (np.sin(np.pi * min(1, 0.22 + 0.8 * k)) * 0.9 + 0.12)
        for side in (-1, 1):
            q, _ = curve(*p[j], a[j] + side * (1.05 - 0.45 * k), size * 1.25, -side * 0.9, 18)
            s = np.linspace(0, 1, len(q))
            fat = size * 0.25 * np.sin(np.pi * (0.18 + 0.8 * s)) ** 0.7
            r.stroke(q, fat, top * (0.55 + 0.35 * s) * (0.8 + 0.2 * np.sin(i * 2.1)))
    r.stroke(p, length * width * 0.13 * (1 - 0.75 * t) + 0.004, top * (0.8 + 0.25 * t))
    q, _ = curve(*p[-1], a[-1], length * 0.10, curl * 0.6, 10)
    r.stroke(q, length * width * 0.17 * np.linspace(1, 0.5, 10), top * 1.05)


def flower(r, x, y, size, petals=8, top=0.9, turn=0.0):
    for ring, (n, reach, high) in enumerate(((petals, 1.0, 0.7), (petals, 0.62, 0.88))):
        for i in range(n):
            a = turn + (i + 0.5 * ring) * 2 * np.pi / n
            q = np.array([[x + np.cos(a) * size * k * reach, y + np.sin(a) * size * k * reach] for k in np.linspace(0.2, 0.86, 12)])
            fat = size * reach * 0.36 * np.sin(np.pi * np.linspace(0.2, 0.86, 12)) ** 0.8 * 8 / n
            r.stroke(q, fat, top * high * np.linspace(0.75, 1.0, 12))
            r.stroke(q[2:], fat[2:] * 0.18, top * high * np.linspace(0.9, 1.14, 10))
    for i in range(7):
        a = i * 2 * np.pi / 6
        k = 0 if i == 6 else size * 0.13
        r.dab(x + np.cos(a) * k, y + np.sin(a) * k, size * 0.085, top * 1.08)


def spiral(x, y, r0, r1, a0, turns, n=120):
    t = np.linspace(0, 1, n)
    a, rad = a0 + turns * 2 * np.pi * t, r0 * (r1 / r0) ** t
    return np.stack([x + np.cos(a) * rad, y + np.sin(a) * rad], 1), a


def scroll(r, x, y, size, a0, sense, leaves=5, top=0.75, centre=True):
    """A volute from its outer end at angle a0 inwards, leaves on its outer side, a flower in the middle."""
    p, a = spiral(x, y, size, size * 0.34, a0, sense * 1.15)
    r.stroke(p, np.linspace(size * 0.10, size * 0.065, len(p)), np.linspace(0.6, 0.8, len(p)) * top / 0.75)
    for i in range(leaves):
        j = int((0.06 + 0.8 * i / leaves) * (len(p) - 1))
        ahead = a[j] + sense * np.pi / 2
        leaf(r, *p[j], ahead - sense * 0.75, size * (0.86 - 0.09 * i), sense * 1.5, 0.40, top, 5, sense * 0.7)
        if i % 2 == 0 and i < leaves - 1:
            leaf(r, *p[j], ahead + sense * 0.9, size * 0.42, -sense * 0.9, 0.42, top * 0.85, 4)
    if centre:
        flower(r, x, y, size * 0.33, 8, top * 1.15)


def rinceau():
    """Running scrolls, 2 x 1 units, repeats in x; the second half is the first one upside down."""
    r = Relief(2, 1, 640)
    t = np.linspace(0, 1, 100)
    r.stroke(np.stack([t, 0.5 + 0.34 * np.sin(np.pi * t)], 1), 0.030, 0.6)
    scroll(r, 0.56, 0.42, 0.31, np.pi * 0.72, -1, 5, 0.8)
    leaf(r, 0.0, 0.5, 0.95, 0.52, -1.5, 0.40, 0.85, 7)
    leaf(r, 0.03, 0.47, -0.75, 0.40, 1.5, 0.40, 0.8, 6)
    leaf(r, 0.62, 0.83, -0.25, 0.42, -1.0, 0.40, 0.85, 6)
    flower(r, 0.0, 0.5, 0.085, 6, 1.0)
    r.z = np.maximum(r.z, np.roll(r.z[::-1], r.z.shape[1] // 2, axis=1))
    return r


def egg_dart():
    r = Relief(1, 1, 384)
    y = np.linspace(0, 1, r.z.shape[0], endpoint=False)[:, None]
    x = (np.arange(r.z.shape[1]) + 0.5)[None] / r.z.shape[1] - 0.5
    d = np.hypot(x / (0.27 + 0.06 * (y - 0.5)), (y - 0.56) / 0.40)
    egg = np.sqrt(np.maximum(1 - d ** 2, 0))
    shell = np.maximum(0, 1 - np.abs(d - 1.30) / 0.17) ** 0.6 * 0.62
    dart = np.maximum(0, 1 - (0.5 - np.abs(x)) / (0.012 + 0.045 * np.clip(1.15 - y, 0, 1))) ** 0.7 * 0.7 * (y < 0.95)
    r.z = np.maximum(np.maximum(egg, np.where(y < 0.94, shell, 0)), dart).astype(np.float32)
    return r


def beads():
    r = Relief(2, 1, 192)
    r.stroke([[-0.1, 0.5], [2.1, 0.5]], 0.10, 0.25)
    r.dab(0.5, 0.5, 0.44, 1.0)
    for x, s in ((1.25, 0.34), (1.45, 0.42), (1.65, 0.34)):
        r.stroke([[x, 0.5 - 0.1 - s * 0.6], [x, 0.5 + 0.1 + s * 0.6]], 0.085, 0.75)
    return r


def leaves_row():
    """Upright leaves side by side with a small one between: for hollow mouldings and capitals."""
    r = Relief(1, 1.25, 420)
    leaf(r, 1.0, 0.05, np.pi / 2, 0.80, 0.0, 0.40, 0.55, 6)
    leaf(r, 0.5, 0.02, np.pi / 2, 1.05, 0.0, 0.46, 0.95, 8)
    return r


def rosette():
    r = Relief(1, 1, 512, False)
    for i in range(8):
        a = i * np.pi / 4 + np.pi / 8
        leaf(r, 0.5 + 0.13 * np.cos(a), 0.5 + 0.13 * np.sin(a), a, 0.31, 0, 0.42, 0.7, 5)
    flower(r, 0.5, 0.5, 0.20, 8, 0.95)
    return r


def guilloche():
    r = Relief(1, 1, 384)
    t = np.linspace(-0.6, 1.6, 300)
    for s in (0, 1):
        for w in (-0.075, 0, 0.075):
            y = 0.5 + 0.31 * np.cos(2 * np.pi * t + s * np.pi)
            slope = -0.31 * 2 * np.pi * np.sin(2 * np.pi * t + s * np.pi)
            n = np.stack([-slope, np.ones_like(slope)], 1) / np.hypot(slope, 1)[:, None]
            over = 0.62 + 0.18 * np.sin(2 * np.pi * t + np.pi / 2 + (0 if s else np.pi)) * 0.8
            r.stroke(np.stack([t, y], 1) + n * w, 0.034, over)
    flower(r, 0.0, 0.5, 0.15, 6, 0.8)
    flower(r, 0.5, 0.5, 0.15, 6, 0.8)
    return r


def mirrored(r):
    r.z = np.maximum(r.z, r.z[:, ::-1])
    return r


def candelabrum():
    """Upright panel filling, 1 x 3 units, repeats in y: stem with pairs of scrolls."""
    r = Relief(1, 3, 420, False, True)
    r.stroke([[0.5, -0.1], [0.5, 3.1]], 0.022, 0.6)
    for y, s in ((0.55, 1.0), (1.95, 0.9)):
        scroll(r, 0.5 + 0.255, y + 0.10, 0.215 * s, np.pi * 1.20, 1, 4, 0.8)
        leaf(r, 0.5, y - 0.38, np.pi / 2 - 0.55, 0.42, 0.9, 0.36, 0.8)
        leaf(r, 0.5, y + 0.42, np.pi / 2 - 0.35, 0.40, -1.5, 0.36, 0.75)
        leaf(r, 0.5, y + 0.10, np.pi / 2, 0.55, 0, 0.30, 0.95, 7)
        flower(r, 0.5, y + 0.80, 0.105, 8, 1.0)
        for i in range(4):
            r.dab(0.5, y - 0.44 - i * 0.06, 0.026, 0.9)
    return mirrored(r)


def panel():
    """Balcony front between two posts, 3 x 1 units: a shield in the middle, scrolls to both sides, a garland."""
    r = Relief(3, 1, 420, False)
    scroll(r, 2.02, 0.52, 0.31, np.pi * 1.05, -1, 5)
    scroll(r, 2.62, 0.44, 0.25, np.pi * 0.85, 1, 4)
    leaf(r, 1.70, 0.30, -0.35, 0.40, 1.3, 0.36, 0.8)
    leaf(r, 2.33, 0.62, 0.5, 0.36, -1.5, 0.36, 0.8)
    t = np.linspace(0, 1, 26)
    for k in t:  # garland of small flowers under the shield
        r.dab(1.5 + 0.40 * k, 0.12 + 0.12 * k ** 2, 0.035 + 0.02 * (1 - k), 0.75 + 0.1 * np.sin(k * 40))
    mirrored(r)
    y, x = np.mgrid[0:r.z.shape[0], 0:r.z.shape[1]] / 420.0
    d = np.hypot((x - 1.5) / 0.235, (y - 0.55) / 0.33)
    r.z = np.where(d < 1.0, 0.45 + 0.5 * np.sqrt(np.maximum(1 - d ** 2, 0)), r.z)
    rim = np.maximum(0, 1 - np.abs(d - 1.08) / 0.12) ** 0.5
    r.z = np.maximum(r.z, rim * 0.95).astype(np.float32)
    leaf(r, 1.5, 0.80, np.pi / 2, 0.20, 0, 0.5, 1.0, 5)
    return r


def crest():
    """The piece over the middle of the stage arch, 2 x 1.2 units: shield, shell, scrolls. No letters, no arms."""
    r = Relief(2, 1.2, 640, False)
    scroll(r, 1.42, 0.50, 0.24, np.pi * 0.95, -1, 5, 0.8)
    scroll(r, 1.78, 0.30, 0.15, np.pi * 0.8, 1, 4, 0.7)
    leaf(r, 1.18, 0.20, -0.1, 0.62, 0.9, 0.34, 0.85, 7)
    leaf(r, 1.22, 0.75, 0.9, 0.42, -1.9, 0.38, 0.9, 6)
    leaf(r, 1.45, 0.72, 0.5, 0.36, -1.2, 0.36, 0.7, 5)
    for i in range(5):  # half a shell
        a = np.pi / 2 - i * 0.30
        q = np.array([[1 + np.cos(a) * k, 0.80 + np.sin(a) * k] for k in np.linspace(0.05, 0.32 - 0.012 * i, 20)])
        r.stroke(q, np.linspace(0.012, 0.046, 20), np.linspace(0.75, 1.0, 20))
    mirrored(r)
    y, x = np.mgrid[0:r.z.shape[0], 0:r.z.shape[1]] / 640.0
    v = (y - 0.50) / 0.36
    half = 0.205 * (1 - 0.22 * np.clip(-v, 0, 1) ** 2 + 0.06 * v)
    d = np.hypot((x - 1.0) / half, v)
    r.z = np.where(d < 1, 0.40 + 0.6 * np.sqrt(np.maximum(1 - d ** 2, 0)), r.z)
    for c, w, top in ((1.08, 0.10, 1.0), (1.27, 0.07, 0.8)):
        r.z = np.maximum(r.z, np.maximum(0, 1 - np.abs(d - c) / w) ** 0.5 * top)
    r.z = r.z.astype(np.float32)
    flower(r, 1.0, 0.09, 0.075, 8, 0.95)
    return r


def damask():
    """Wall silk, 1 x 1.5 units, repeats both ways (drop pattern)."""
    r = Relief(1, 1.5, 512, True, True)
    for x, y in ((0.5, 0.0), (0.0, 0.75)):
        leaf(r, x, y + 0.12, np.pi / 2, 0.50, 0, 0.42, 0.9, 7)
        for s in (-1, 1):
            leaf(r, x + s * 0.02, y + 0.10, np.pi / 2 - s * 0.85, 0.46, s * 1.7, 0.34, 0.8, 6)
            leaf(r, x + s * 0.03, y + 0.05, np.pi / 2 - s * 1.7, 0.36, s * 1.9, 0.34, 0.7, 5)
            leaf(r, x + s * 0.02, y + 0.02, -np.pi / 2 + s * 0.7, 0.32, s * 0.9, 0.36, 0.7, 5)
            q, _ = curve(x + s * 0.30, y + 0.20, np.pi / 2, 0.62, s * 0.9, 50, -s * 2.2)
            r.stroke(q, 0.014, 0.8)
        flower(r, x, y + 0.74, 0.10, 8, 0.9)
        flower(r, x, y + 0.03, 0.08, 6, 0.9)
    r.z = ndimage.gaussian_filter(np.clip(r.z * 2.2 - 0.25, 0, 1), 0.8, mode="wrap")
    return r


def main():
    out = Path(sys.argv[1])
    out.mkdir(parents=True, exist_ok=True)
    sheet = []
    for make in (rinceau, egg_dart, beads, leaves_row, rosette, guilloche, candelabrum, panel, crest, damask):
        z = make().z
        z = z / z.max()
        np.save(out / f"{make.__name__}.npy", z)
        gy, gx = np.gradient(ndimage.gaussian_filter(z, 1), 1 / 60)
        light = np.clip((0.45 * -gx + 0.55 * -gy + 1) / np.sqrt(1 + gx ** 2 + gy ** 2) * 0.62, 0, 1) * (0.5 + 0.5 * z ** 0.5)
        image = Image.fromarray((light[::-1] * 255).astype(np.uint8))
        image.thumbnail((900, 560))
        sheet.append(image)
        print(make.__name__, z.shape)
    canvas = Image.new("L", (1840, 1900), 30)
    x = y = low = 0
    for image in sheet:
        if x + image.width > canvas.width:
            x, y, low = 0, y + low + 10, 0
        canvas.paste(image, (x, y))
        x, low = x + image.width + 10, max(low, image.height)
    canvas.save(out / "sheet.png")


if __name__ == "__main__":
    main()
