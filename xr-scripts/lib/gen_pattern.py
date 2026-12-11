#!/usr/bin/env python3
"""Synthetic labelled test-pattern generator for NuvioXR (needs Pillow + numpy: run with the venv python).

Subcommands (all write raw data to stdout unless --out is given):
  flat   rawvideo frames of a labelled flat scene. --mode mono => WxH; stereo => full side-by-side (2W x H),
         left eye blue-tinted "LEFT EYE", right eye orange-tinted "RIGHT EYE", known horizontal disparities.
         --hdr pq|hlg => rgb48le frames already in the HDR transfer (BT.2020 primaries), else rgb24.
  cube   writes a labelled cubemap atlas PNG (3x2, v360 default face order rludfb, no rotation) + a sheet.
  vr     rawvideo frames of a dynamic equirect scene on top of a static background PNG (mono => WxH,
         stereo => top-bottom 2H, left eye on top).
  ambi   raw float32 interleaved audio: first-order ambisonics (AmbiX ACN/SN3D: W,Y,Z,X) with a beeping source
         that jumps FRONT, LEFT, BACK, RIGHT, UP every 6 s (optionally +2 head-locked stereo channels).
  pgs    writes a PGS (.sup) bitmap subtitle stream with a few labelled cues.
"""
import argparse
import math
import struct
import sys
from fractions import Fraction

import numpy as np
from PIL import Image, ImageDraw, ImageFont

MENLO = "/System/Library/Fonts/Menlo.ttc"
HELV = "/System/Library/Fonts/Helvetica.ttc"
ARIALB = "/System/Library/Fonts/Supplemental/Arial Bold.ttf"
_fonts = {}


def font(path, size):
    key = (path, size)
    if key not in _fonts:
        try:
            _fonts[key] = ImageFont.truetype(path, size)
        except Exception:
            _fonts[key] = ImageFont.load_default()
    return _fonts[key]


def tc(t):
    ms = int(round(t * 1000))
    return "%02d:%02d:%02d.%03d" % (ms // 3600000, ms // 60000 % 60, ms // 1000 % 60, ms % 1000)


def text_c(d, xy, s, f, fill, stroke=0, stroke_fill=(0, 0, 0)):
    d.text(xy, s, font=f, fill=fill, anchor="mm", stroke_width=stroke, stroke_fill=stroke_fill)


# ----------------------------------------------------------------------------------------------- flat
EYE = {  # (dark, light, accent, name)
    "L": ((10, 30, 110), (70, 120, 220), (120, 180, 255), "LEFT EYE"),
    "R": ((120, 40, 10), (230, 130, 50), (255, 200, 120), "RIGHT EYE"),
    "M": ((35, 35, 40), (95, 95, 105), (230, 230, 230), "2D / MONO"),
}
DISP_NEAR, DISP_FAR = 24, -20  # px (positive = crossed = in front of screen)


def flat_bg(eye, w, h, label, fps_s, hdr):
    dark, light, accent, name = EYE[eye]
    sgn = {"L": +1, "R": -1, "M": 0}[eye]
    yy, xx = np.mgrid[0:h, 0:w]
    g = ((xx / w) * 0.5 + (yy / h) * 0.5)[..., None]
    arr = (np.array(dark) * (1 - g) + np.array(light) * g).astype(np.uint8)
    im = Image.fromarray(arr)
    d = ImageDraw.Draw(im)
    s = w / 1920.0
    step = int(120 * s)
    for x in range(0, w, step):
        d.line([(x, 0), (x, h)], fill=tuple(min(255, c + 40) for c in light), width=max(1, int(2 * s)))
    for y in range(0, h, step):
        d.line([(0, y), (w, y)], fill=tuple(min(255, c + 40) for c in light), width=max(1, int(2 * s)))
    d.line([(w // 2, 0), (w // 2, h)], fill=accent, width=int(4 * s))
    d.line([(0, h // 2), (w, h // 2)], fill=accent, width=int(4 * s))
    bw = int(14 * s)
    d.rectangle([0, 0, w - 1, h - 1], outline=accent, width=bw)
    text_c(d, (w // 2, int(h * 0.30)), name, font(ARIALB, int(210 * s)), (255, 255, 255), int(6 * s))
    text_c(d, (w // 2, int(h * 0.50)), label, font(ARIALB, int(46 * s)), (255, 255, 255), int(3 * s))
    text_c(d, (w // 2, int(h * 0.56)), "%dx%d  %s fps  %s" % (w, h, fps_s, "HDR " + hdr.upper() if hdr != "none" else "SDR"),
           font(MENLO, int(34 * s)), (255, 255, 255), int(2 * s))
    # corner eye letters
    if eye != "M":
        for cx in (int(90 * s), w - int(90 * s)):
            text_c(d, (cx, int(90 * s)), eye, font(ARIALB, int(110 * s)), (255, 255, 255), int(5 * s))
    # depth markers (zero disparity text, shifted boxes)
    def marker(cx, cy, disp, txt):
        x = cx + sgn * disp / 2.0
        d.rectangle([x - 150 * s, cy - 55 * s, x + 150 * s, cy + 55 * s], fill=(255, 255, 255), outline=(0, 0, 0), width=int(5 * s))
        text_c(d, (x, cy - 12 * s), txt, font(ARIALB, int(34 * s)), (0, 0, 0))
        text_c(d, (x, cy + 25 * s), "disparity %+dpx" % disp, font(MENLO, int(26 * s)), (0, 0, 0))
    if eye != "M":
        marker(int(430 * s), int(760 * s), DISP_NEAR, "NEAR (pop-out)")
        marker(int(960 * s), int(900 * s), 0, "SCREEN plane")
        marker(int(1490 * s), int(760 * s), DISP_FAR, "FAR (behind)")
    return im


def hdr_patches(w, h):
    s = w / 1920.0
    nits = [0, 10, 50, 100, 203, 400, 600, 1000]
    out = []
    x0 = int(760 * s)
    pw = int(135 * s)
    for i, n in enumerate(nits):
        out.append((x0 + i * pw, int(930 * s), x0 + (i + 1) * pw - 4, int(1010 * s), n))
    return out


PQ_M1, PQ_M2 = 2610 / 16384, 2523 / 4096 * 128
PQ_C1, PQ_C2, PQ_C3 = 3424 / 4096, 2413 / 4096 * 32, 2392 / 4096 * 32
M709_2020 = np.array([[0.6274, 0.3293, 0.0433], [0.0691, 0.9195, 0.0114], [0.0164, 0.0880, 0.8956]], np.float32)
_lut = (np.arange(256, dtype=np.float32) / 255.0) ** 2.4


def pq_oetf(nits):
    y = np.clip(nits / 10000.0, 0, 1) ** PQ_M1
    return ((PQ_C1 + PQ_C2 * y) / (1 + PQ_C3 * y)) ** PQ_M2


def hlg_oetf(e):
    a, b, c = 0.17883277, 0.28466892, 0.55991073
    e = np.clip(e, 0, 1)
    return np.where(e <= 1 / 12, np.sqrt(3 * e), a * np.log(np.maximum(12 * e - b, 1e-6)) + c)


def to_hdr(arr, mode, patches):
    lin = _lut[arr] @ M709_2020.T  # 1.0 == SDR reference white
    if mode == "pq":
        e = pq_oetf(lin * 203.0)
    else:
        e = hlg_oetf(lin * 0.265)  # SDR white -> HLG signal ~0.75
    e = np.clip(e, 0, 1)
    for (x0, y0, x1, y1, n) in patches:
        v = pq_oetf(np.float32(n)) if mode == "pq" else hlg_oetf((np.float32(n) / 1000.0) ** (1 / 1.2))
        e[y0:y1, x0:x1, :] = v
    return (e * 65535.0 + 0.5).astype(np.uint16)


def cmd_flat(a):
    fps = Fraction(a.fps)
    n = int(round(a.dur * fps))
    w, h = a.w, a.h
    fps_s = ("%.3f" % float(fps)).rstrip("0").rstrip(".")
    eyes = ["L", "R"] if a.mode == "stereo" else ["M"]
    bgs = {e: flat_bg(e, w, h, a.label, fps_s, a.hdr) for e in eyes}
    patches = hdr_patches(w, h) if a.hdr != "none" else []
    s = w / 1920.0
    ftc, ffr = font(MENLO, int(92 * s)), font(MENLO, int(60 * s))
    out = sys.stdout.buffer
    for i in range(n):
        t = float(i / fps)
        flash = (t % 1.0) < 0.1
        frames = []
        for e in eyes:
            im = bgs[e].copy()
            d = ImageDraw.Draw(im)
            sgn = {"L": +1, "R": -1, "M": 0}[e]
            # moving ball (near, +16 px disparity)
            bx = w / 2 + 700 * s * math.sin(2 * math.pi * t / 8.0) + sgn * 8 * s
            by = h * 0.62 + 120 * s * math.sin(2 * math.pi * t / 5.0)
            r = 50 * s
            d.ellipse([bx - r, by - r, bx + r, by + r], fill=(255, 220, 0), outline=(255, 255, 255), width=int(6 * s))
            text_c(d, (bx, by), "%d" % (i % 100), font(ARIALB, int(40 * s)), (0, 0, 0))
            # timecode / frame counter (zero disparity)
            d.rectangle([30 * s, h - 190 * s, 740 * s, h - 30 * s], fill=(0, 0, 0))
            d.text((45 * s, h - 185 * s), tc(t), font=ftc, fill=(255, 255, 255))
            d.text((45 * s, h - 100 * s), "F %06d" % i, font=ffr, fill=(120, 255, 120))
            # progress bar
            d.rectangle([0, h - 14 * s, w * t / a.dur, h], fill=(120, 255, 120))
            if flash:
                d.rectangle([w - 190 * s, 150 * s, w - 40 * s, 300 * s], fill=(255, 255, 255))
                text_c(d, (w - 115 * s, 225 * s), "BEEP", font(ARIALB, int(40 * s)), (0, 0, 0))
            if patches:
                for (x0, y0, x1, y1, nn) in patches:
                    pass
                for (x0, y0, x1, y1, nn) in patches:
                    text_c(d, ((x0 + x1) / 2, y0 - 22 * s), "%dn" % nn, font(MENLO, int(26 * s)), (255, 255, 255), int(2 * s))
                text_c(d, (1300 * s, 1040 * s), "HDR %s luminance patches (nits)" % a.hdr.upper(), font(MENLO, int(24 * s)), (255, 255, 255))
            frames.append(np.asarray(im))
        arr = np.concatenate(frames, axis=1) if len(frames) > 1 else frames[0]
        if a.hdr != "none":
            if len(frames) > 1:
                raise SystemExit("hdr stereo unsupported")
            arr = to_hdr(arr, a.hdr, patches)
        out.write(np.ascontiguousarray(arr).tobytes())


# ----------------------------------------------------------------------------------------------- cube
# face: (name, forward, up-in-image); right = up x forward (left-handed: x right, y up, z forward)
FACES = {
    "r": ("RIGHT", (1, 0, 0), (0, 1, 0)),
    "l": ("LEFT", (-1, 0, 0), (0, 1, 0)),
    "u": ("UP", (0, 1, 0), (0, 0, -1)),
    "d": ("DOWN", (0, -1, 0), (0, 0, 1)),
    "f": ("FRONT", (0, 0, 1), (0, 1, 0)),
    "b": ("BACK", (0, 0, -1), (0, 1, 0)),
}
FACE_COL = {"r": (120, 40, 40), "l": (110, 100, 30), "u": (30, 100, 110), "d": (70, 70, 70), "f": (30, 110, 50), "b": (100, 40, 110)}


def basis(key):
    _, f, u = FACES[key]
    f, u = np.array(f, np.float32), np.array(u, np.float32)
    r = np.cross(u, f)
    if np.allclose(r, 0):
        raise ValueError
    # np.cross is right-handed; for our left-handed frame right = u x f evaluated with explicit formula
    r = np.array([u[1] * f[2] - u[2] * f[1], u[2] * f[0] - u[0] * f[2], u[0] * f[1] - u[1] * f[0]], np.float32)
    return f, u, r


def yaw_pitch(v):
    # yaw: counter-clockwise (towards LEFT) positive, 0 = FRONT (+z). x = right, so yaw = atan2(-x, z)
    return np.degrees(np.arctan2(-v[..., 0], v[..., 2])), np.degrees(np.arcsin(np.clip(v[..., 1] / np.linalg.norm(v, axis=-1), -1, 1)))


def render_face(key, n):
    name, _, _ = FACES[key]
    f, u, r = basis(key)
    c = (np.arange(n) + 0.5) / n * 2 - 1
    uu, vv = np.meshgrid(c, -c)  # vv up
    dirs = f[None, None, :] + uu[..., None] * r + vv[..., None] * u
    yaw, pitch = yaw_pitch(dirs)
    base = np.array(FACE_COL[key], np.float32)
    shade = (0.75 + 0.25 * (1 - np.maximum(abs(uu), abs(vv))))[..., None]
    arr = (base * shade * 1.4).clip(0, 255).astype(np.uint8)
    # angular grid every 15 deg (thick every 45): where floor() of yaw/pitch changes between neighbours
    for ang, thick_every in ((yaw, 45), (pitch, 45)):
        q = np.floor((ang + 0.0) / 15.0)
        ch = np.zeros(q.shape, bool)
        dq1 = np.abs(q[:, 1:] - q[:, :-1]) > 0
        dq2 = np.abs(q[1:, :] - q[:-1, :]) > 0
        dq1 &= np.abs(q[:, 1:] - q[:, :-1]) < 10
        dq2 &= np.abs(q[1:, :] - q[:-1, :]) < 10
        ch[:, :-1] |= dq1
        ch[:-1, :] |= dq2
        thick = (np.round(ang / 15.0) % 3 == 0) if False else None
        arr[ch] = (255, 255, 255)
    im = Image.fromarray(arr)
    d = ImageDraw.Draw(im)
    d.rectangle([0, 0, n - 1, n - 1], outline=(255, 255, 255), width=6)
    s = n / 1024.0
    text_c(d, (n / 2, n / 2), name, font(ARIALB, int(190 * s)), (255, 255, 255), int(8 * s))
    text_c(d, (n / 2, n * 0.62), "yaw/pitch 15 deg grid", font(MENLO, int(34 * s)), (255, 255, 255), int(2 * s))

    def put(ya, pi, txt):
        yr, pr = math.radians(ya), math.radians(pi)
        v = np.array([-math.sin(yr) * math.cos(pr), math.sin(pr), math.cos(yr) * math.cos(pr)], np.float32)
        dz = float(v @ f)
        if dz < 0.45:
            return
        px = float(v @ r) / dz
        py = float(v @ u) / dz
        if abs(px) > 0.9 or abs(py) > 0.9:
            return
        text_c(d, ((px + 1) / 2 * n, (1 - py) / 2 * n), txt, font(MENLO, int(30 * s)), (255, 255, 0), int(3 * s))
    for ya in range(-180, 180, 30):
        put(ya, 20, "yaw%+d" % ya if ya else "yaw0")
        put(ya, -20, "yaw%+d" % ya if ya else "yaw0")
    for pi in (-75, -60, -45, -30, 30, 45, 60, 75):
        for ya in (0, 90, 180, -90):
            put(ya, pi, ("p%+d" % pi) if key not in "ud" else ("p%+d y%+d" % (pi, ya)))
    if key in "ud":
        text_c(d, (n / 2, n * 0.12), "pitch %s90 (top of image = %s)" % ("+" if key == "u" else "-", "BACK" if key == "u" else "FRONT"),
               font(MENLO, int(30 * s)), (255, 255, 0), int(3 * s))
    return im


def cmd_cube(a):
    n = a.size
    order = "rludfb"
    atlas = Image.new("RGB", (3 * n, 2 * n))
    for i, k in enumerate(order):
        atlas.paste(render_face(k, n), ((i % 3) * n, (i // 3) * n))
    atlas.save(a.out)


# ----------------------------------------------------------------------------------------------- vr
def tint_bg(im, eye):
    arr = np.asarray(im).astype(np.float32)
    mul = {"L": (0.55, 0.8, 1.15), "R": (1.15, 0.85, 0.55), "M": (1, 1, 1)}[eye]
    return Image.fromarray((arr * np.array(mul)).clip(0, 255).astype(np.uint8))


def ang_xy(W, H, yaw, pitch):
    return (W / 2 - yaw / 360.0 * W) % W, H / 2 - pitch / 180.0 * H


def cmd_vr(a):
    fps = Fraction(a.fps)
    n = int(round(a.dur * fps))
    bg = Image.open(a.bg).convert("RGB")
    W, H = bg.size
    eyes = ["L", "R"] if a.mode == "stereo" else ["M"]
    bgs = {e: tint_bg(bg, e) for e in eyes}
    s = W / 3840.0
    out = sys.stdout.buffer
    ft, ff, fl = font(MENLO, int(84 * s)), font(MENLO, int(52 * s)), font(ARIALB, int(110 * s))
    ambi = a.ambi
    seg = [("FRONT", 0, 0), ("LEFT", 90, 0), ("BACK", 180, 0), ("RIGHT", -90, 0), ("UP", 0, 80)]
    for i in range(n):
        t = float(i / fps)
        flash = (t % 1.0) < 0.1
        frames = []
        for e in eyes:
            sgn = {"L": +1, "R": -1, "M": 0}[e]
            im = bgs[e].copy()
            d = ImageDraw.Draw(im)
            # four HUD clocks at yaw 0/90/180/-90, pitch -22 (zero disparity => at infinity-ish)
            for yaw, nm in ((0, "FRONT"), (90, "LEFT"), (180, "BACK"), (-90, "RIGHT")):
                cx, cy = ang_xy(W, H, yaw, -22)
                d.rectangle([cx - 330 * s, cy - 150 * s, cx + 330 * s, cy + 150 * s], fill=(0, 0, 0), outline=(255, 255, 255), width=int(5 * s))
                text_c(d, (cx, cy - 95 * s), "%s %s" % (nm, EYE[e][3] if e != "M" else "MONO"), font(ARIALB, int(48 * s)), (255, 255, 255))
                d.text((cx - 300 * s, cy - 55 * s), tc(t), font=ft, fill=(255, 255, 255))
                d.text((cx - 300 * s, cy + 40 * s), "F %06d" % i, font=ff, fill=(120, 255, 120))
                if flash:
                    d.rectangle([cx + 210 * s, cy + 30 * s, cx + 310 * s, cy + 130 * s], fill=(255, 255, 255))
            # big eye label above front
            cx, cy = ang_xy(W, H, 0, 22)
            text_c(d, (cx, cy), "%s  %s" % (a.label, EYE[e][3] if e != "M" else "MONO"), fl, (255, 255, 255), int(5 * s))
            if ambi:
                name, ya, pi = seg[min(int(t // 6), 4)]
                text_c(d, ang_xy(W, H, 0, 45), "SOUND SOURCE NOW: %s" % name, font(ARIALB, int(120 * s)), (255, 255, 0), int(6 * s))
                for k, (nm, y0, p0) in enumerate(seg):
                    d.text(ang_xy(W, H, 0, 60 - 6 * k), "%02d-%02ds %s" % (6 * k, 6 * k + 6, nm), font=font(MENLO, int(48 * s)), fill=(255, 255, 255), anchor="mm")
                on = (t % 0.5) < 0.12
                for yw in ([ya] if p0 == 0 else [0, 90, 180, -90]):
                    mx, my = ang_xy(W, H, yw, pi + (0 if p0 == 0 else 0))
                    r = (70 if on else 35) * s
                    d.ellipse([mx - r, my - r, mx + r, my + r], fill=(255, 40, 40) if on else (120, 0, 0), outline=(255, 255, 255), width=int(6 * s))
                    text_c(d, (mx, my + r + 40 * s), "<%s>" % name, font(ARIALB, int(50 * s)), (255, 255, 255), int(3 * s))
            else:
                # orbiting ball with +/-8px disparity
                yaw = (t * 30.0) % 360 - 180
                bx, by = ang_xy(W, H, yaw, 8 * math.sin(t))
                bx += sgn * 8 * s
                r = 60 * s
                d.ellipse([bx - r, by - r, bx + r, by + r], fill=(255, 220, 0), outline=(255, 255, 255), width=int(6 * s))
                text_c(d, (bx, by + r + 45 * s), "ORBIT yaw %+04d" % round(yaw), font(MENLO, int(44 * s)), (255, 255, 255), int(3 * s))
            frames.append(np.asarray(im))
        out.write(np.ascontiguousarray(np.concatenate(frames, axis=0) if len(frames) > 1 else frames[0]).tobytes())


# ----------------------------------------------------------------------------------------------- ambi
def cmd_ambi(a):
    sr = 48000
    n = int(a.dur * sr)
    t = np.arange(n) / sr
    # beep: 1 kHz, 120 ms on every 500 ms with 5 ms fades
    ph = t % 0.5
    env = np.clip(np.minimum(ph, 0.12 - ph) / 0.005, 0, 1)
    sig = 0.5 * np.sin(2 * np.pi * 1000 * t) * env
    seg = [(0, 0), (90, 0), (180, 0), (-90, 0), (0, 90)]  # azimuth (CCW), elevation
    az = np.zeros(n)
    el = np.zeros(n)
    for k in range(n):
        pass
    idx = np.minimum((t // 6).astype(int), 4)
    az = np.radians(np.array([s[0] for s in seg]))[idx]
    el = np.radians(np.array([s[1] for s in seg]))[idx]
    W = sig
    Y = sig * np.sin(az) * np.cos(el)
    Z = sig * np.sin(el)
    X = sig * np.cos(az) * np.cos(el)
    chans = [W, Y, Z, X]
    if a.headlocked:
        chans += [0.08 * np.sin(2 * np.pi * 440 * t), 0.08 * np.sin(2 * np.pi * 660 * t)]
    sys.stdout.buffer.write(np.stack(chans, axis=1).astype("<f4").tobytes())


# ----------------------------------------------------------------------------------------------- pgs
def seg(typ, pts, payload):
    return b"PG" + struct.pack(">IIBH", int(pts * 90000) & 0xFFFFFFFF, 0, typ, len(payload)) + payload


def rle_line(row):
    out = bytearray()
    i, n = 0, len(row)
    while i < n:
        c = row[i]
        j = i
        while j < n and row[j] == c:
            j += 1
        ln = j - i
        i = j
        while ln > 0:
            k = min(ln, 16383)
            ln -= k
            if c == 0:
                if k < 64:
                    out += bytes([0, k])
                else:
                    out += bytes([0, 0x40 | (k >> 8), k & 255])
            elif k == 1:
                out.append(c)
            elif k == 2:
                out += bytes([c, c])
            elif k < 64:
                out += bytes([0, 0x80 | k, c])
            else:
                out += bytes([0, 0xC0 | (k >> 8), k & 255, c])
    out += b"\x00\x00"
    return bytes(out)


def cmd_pgs(a):
    W, H = 1920, 1080
    # (start, end, text, y_center, colour idx)
    cues = [(2, 6, "PGS bitmap subtitle 1 - bottom centre", 800, 2),
            (7, 11, "PGS cue 2 - positioned at the TOP (y=120)", 120, 3),
            (12, 16, "PGS cue 3 - two lines\nsecond line with accents: aeiou", 780, 2),
            (17, a.dur - 0.5, "PGS cue 4 - bottom centre again", 800, 3)]
    f = font(ARIALB, 64)
    comp = 0
    out = bytearray()
    pal = [(0, 0, 0, 0), (16, 128, 128, 255), (235, 128, 128, 255), (210, 146, 16, 255)]  # idx: transp, black, white, yellow (Y,Cr,Cb,A)
    for (t0, t1, text, yc, col) in cues:
        lines = text.split("\n")
        lh = 84
        wmax = max(int(f.getlength(l)) for l in lines) + 24
        hh = lh * len(lines) + 16
        wm = Image.new("L", (wmax, hh), 0)
        om = Image.new("L", (wmax, hh), 0)
        for k, l in enumerate(lines):
            ImageDraw.Draw(wm).text((wmax // 2, 8 + k * lh + lh // 2), l, font=f, fill=255, anchor="mm")
            ImageDraw.Draw(om).text((wmax // 2, 8 + k * lh + lh // 2), l, font=f, fill=255, anchor="mm", stroke_width=4)
        w_, o_ = np.asarray(wm), np.asarray(om)
        idx = np.zeros(w_.shape, np.uint8)
        idx[o_ > 80] = 1
        idx[w_ > 128] = col
        x0 = (W - wmax) // 2
        y0 = max(0, min(H - hh, int(yc - hh / 2)))
        # display set: show
        comp += 1
        pcs = struct.pack(">HHBHBBBB", W, H, 0x10, comp, 0x80, 0, 0, 1) + struct.pack(">HBBHH", 0, 0, 0, x0, y0)
        wds = struct.pack(">BBHHHH", 1, 0, x0, y0, wmax, hh)
        pds = struct.pack(">BB", 0, 0) + b"".join(struct.pack(">BBBBB", i, *p) for i, p in enumerate(pal))
        rle = b"".join(rle_line(r) for r in idx)
        ods = struct.pack(">HBB", 0, 0, 0xC0) + struct.pack(">I", len(rle) + 4)[1:] + struct.pack(">HH", wmax, hh) + rle
        out += seg(0x16, t0, pcs) + seg(0x17, t0, wds) + seg(0x14, t0, pds) + seg(0x15, t0, ods) + seg(0x80, t0, b"")
        # clear
        comp += 1
        pcs = struct.pack(">HHBHBBBB", W, H, 0x10, comp, 0x00, 0, 0, 0)
        out += seg(0x16, t1, pcs) + seg(0x17, t1, wds) + seg(0x80, t1, b"")
    open(a.out, "wb").write(out)


def main():
    p = argparse.ArgumentParser()
    sp = p.add_subparsers(dest="cmd", required=True)
    f = sp.add_parser("flat")
    f.add_argument("--mode", choices=["mono", "stereo"], default="mono")
    f.add_argument("--fps", default="30")
    f.add_argument("--dur", type=float, default=20)
    f.add_argument("--w", type=int, default=1920)
    f.add_argument("--h", type=int, default=1080)
    f.add_argument("--label", default="")
    f.add_argument("--hdr", choices=["none", "pq", "hlg"], default="none")
    f.set_defaults(fn=cmd_flat)
    c = sp.add_parser("cube")
    c.add_argument("--size", type=int, default=1024)
    c.add_argument("--out", required=True)
    c.set_defaults(fn=cmd_cube)
    v = sp.add_parser("vr")
    v.add_argument("--bg", required=True)
    v.add_argument("--mode", choices=["mono", "stereo"], default="mono")
    v.add_argument("--fps", default="30")
    v.add_argument("--dur", type=float, default=20)
    v.add_argument("--label", default="")
    v.add_argument("--ambi", action="store_true")
    v.set_defaults(fn=cmd_vr)
    m = sp.add_parser("ambi")
    m.add_argument("--dur", type=float, default=30)
    m.add_argument("--headlocked", action="store_true")
    m.set_defaults(fn=cmd_ambi)
    g = sp.add_parser("pgs")
    g.add_argument("--dur", type=float, default=20)
    g.add_argument("--out", required=True)
    g.set_defaults(fn=cmd_pgs)
    a = p.parse_args()
    a.fn(a)


if __name__ == "__main__":
    main()
