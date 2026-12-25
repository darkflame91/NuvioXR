#!/usr/bin/env python3
"""P5.4: makes app/src/xr/assets/audio/sh_hrir.bin, the filters that turn ambisonics into sound for two ears.

The head is computed, not measured, so no foreign data ships (D105):
  - a rigid sphere (radius 8.75 cm, ears 100 degrees off the nose): the exact series of a plane wave scattered by a sphere
    (Duda & Martens 1998) gives the time and level differences between the ears;
  - the outer ear only as a shelf: sound from behind loses up to 7 dB above about 4 kHz;
  - divided by its mean over all directions, so the timbre of a diffuse sound stays flat.
The filters of each order are fitted to it by least squares, above the frequency an order can carry in phase only by
level (MagLS: Schoerkhuber, Zaunschirm, Hoeldrich 2018), or first order would be dull and in the head.

Only the left ear is stored; the right ear is its mirror image (channels with m < 0 change sign).
Input convention of the filters: ACN order, SN3D, x front, y left, z up.

File, little endian: 'SHIR', int32 version 1, sample rate, orders (3), taps; then float32 for order 1 (4 channels x taps),
order 2 (9) and order 3 (16).

Usage: python3 make_sh_hrir.py OUT.bin      (needs numpy; prints checks)
"""
import struct
import sys

import numpy as np

RATE, TAPS, FFT, DELAY = 48000, 192, 1024, 48
RADIUS, C = 0.0875, 343.0
EAR = np.array([np.cos(np.radians(100)), np.sin(np.radians(100)), 0.0])  # left ear


def sh(order, d):
    """Real spherical harmonics, ACN / SN3D, no Condon-Shortley phase; d: (n, 3) unit vectors. Returns (n, (order+1)^2)."""
    x, y, z = d[:, 0], d[:, 1], d[:, 2]
    r = np.sqrt
    c = [np.ones_like(x), y, z, x,
         r(3) * x * y, r(3) * y * z, (3 * z * z - 1) / 2, r(3) * x * z, r(3) / 2 * (x * x - y * y),
         r(5 / 8) * y * (3 * x * x - y * y), r(15) * x * y * z, r(3 / 8) * y * (5 * z * z - 1), z * (5 * z * z - 3) / 2,
         r(3 / 8) * x * (5 * z * z - 1), r(15) / 2 * z * (x * x - y * y), r(5 / 8) * x * (x * x - 3 * y * y)]
    return np.stack(c[:(order + 1) ** 2], axis=1)


def fibonacci(n):
    i = np.arange(n) + 0.5
    z = 1 - 2 * i / n
    phi = np.pi * (1 + 5 ** 0.5) * i
    s = np.sqrt(1 - z * z)
    return np.stack([s * np.cos(phi), s * np.sin(phi), z], axis=1)


def sphere(freqs, cos_angle):
    """Pressure at a point of a rigid sphere for a plane wave, relative to the free field at its centre. (freqs, dirs)."""
    out = np.ones((len(freqs), len(cos_angle)), complex)
    for i, f in enumerate(freqs):
        mu = 2 * np.pi * f * RADIUS / C
        if mu < 1e-3:
            continue
        # e^{-iwt} convention, conjugated at the end for numpy's e^{+iwt}.
        h0, h1 = -1j * np.exp(1j * mu) / mu, -np.exp(1j * mu) * (mu + 1j) / mu ** 2
        p0, p1 = np.ones_like(cos_angle), cos_angle
        total = np.zeros(len(cos_angle), complex)
        for m in range(int(mu * 1.5) + 25):
            derivative = m / mu * h0 - h1
            total += (-1j) ** m * (2 * m + 1) * p0 / derivative
            h0, h1 = h1, (2 * m + 3) / mu * h1 - h0
            p0, p1 = p1, ((2 * m + 3) * cos_angle * p1 - (m + 1) * p0) / (m + 2)
            if not np.isfinite(h1):
                break
        out[i] = np.conj(total * 1j / mu ** 2)
    return out


def target(dirs, freqs):
    p = sphere(freqs, dirs @ EAR)
    s = 1 / (1 + (4000 / np.maximum(freqs, 1)) ** 4)  # 0 below, 1 above about 4 kHz
    behind = (1 - dirs[:, 0]) / 2
    p = p * 10 ** (-7 / 20 * s[:, None] * behind[None, :])
    return p / np.sqrt((np.abs(p) ** 2).mean(axis=1, keepdims=True))


def fit(order, dirs, freqs, goal):
    y = sh(order, dirs)
    inverse = np.linalg.pinv(y)
    cut = 650.0 * order
    h = np.zeros((len(freqs), y.shape[1]), complex)
    # The delay is taken out for the fit, so the phase carried from one frequency to the next stays slow.
    for i, f in enumerate(freqs):
        if f <= cut or i == 0:
            wanted = goal[i]
        else:
            turned = h[i - 1] @ y.T
            wanted = np.abs(goal[i]) * np.exp(1j * np.angle(turned))
        h[i] = inverse @ wanted
        level = np.sqrt((np.abs(h[i] @ y.T) ** 2).mean())
        h[i] /= max(level, 1e-9)  # flat for a diffuse sound at every order
    h[-1] = h[-1].real
    return h


def to_taps(h, freqs):
    delayed = h * np.exp(-2j * np.pi * freqs * DELAY / RATE)[:, None]
    ir = np.fft.irfft(delayed, FFT, axis=0)[:TAPS]
    window = np.ones(TAPS)
    window[:16] = 0.5 - 0.5 * np.cos(np.pi * (np.arange(16) + 0.5) / 16)
    window[-64:] = 0.5 + 0.5 * np.cos(np.pi * (np.arange(64) + 0.5) / 64)
    return (ir * window[:, None]).T.astype(np.float32)


def check(order, ir):
    freqs = np.fft.rfftfreq(FFT, 1 / RATE)
    spectrum = np.fft.rfft(ir, FFT, axis=1).T
    mirror = np.array([-1.0 if m < 0 else 1.0 for n in range(order + 1) for m in range(-n, n + 1)])
    every = fibonacci(1000)
    diffuse = 10 * np.log10((np.abs(spectrum @ sh(order, every).T) ** 2).mean(axis=1))
    band = (freqs > 100) & (freqs < 16000)
    print(f"order {order}: diffuse level {diffuse[band].min():+.1f} .. {diffuse[band].max():+.1f} dB, peak tap {np.abs(ir).max():.2f}")
    for az in (0, 30, 60, 90, 135, 180):
        a = np.radians(az)
        y = sh(order, np.array([[np.cos(a), np.sin(a), 0.0]]))[0]
        left, right = ir.T @ y, ir.T @ (y * mirror)
        L, R = np.fft.rfft(left, FFT), np.fft.rfft(right, FFT)
        low = (freqs > 150) & (freqs < 600)
        phase = np.angle(L[low] * np.conj(R[low]))
        itd = (phase / (2 * np.pi * freqs[low])).mean() * 1e6
        high = (freqs > 2000) & (freqs < 10000)
        db = lambda s, b: 10 * np.log10((np.abs(s[b]) ** 2).mean())
        print(f"   azimuth {az:4d}: left first by {itd:5.0f} us, left louder by {db(L, high) - db(R, high):5.1f} dB"
              f" (2-10 kHz), left ear {db(L, low):+.1f} dB low {db(L, high):+.1f} dB high")


def main():
    freqs = np.fft.rfftfreq(FFT, 1 / RATE)
    dirs = fibonacci(2400)
    goal = target(dirs, freqs)
    with open(sys.argv[1], "wb") as out:
        out.write(struct.pack("<4siiii", b"SHIR", 1, RATE, 3, TAPS))
        for order in (1, 2, 3):
            ir = to_taps(fit(order, dirs, freqs, goal), freqs)
            check(order, ir)
            out.write(ir.astype("<f4").tobytes())


if __name__ == "__main__":
    main()
