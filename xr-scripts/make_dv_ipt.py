#!/usr/bin/env python3
"""HF10 test clips, step 2 of 2: gives the HEVC / MV-HEVC .mov of make_dv_ipt.swift Dolby Vision RPUs and a dvcC box.

Usage: make_dv_ipt.py IN.mov OUT.mp4 PROFILE(5|20) [--extra-byte] [--no-rpu]
Profile 5 also renames the sample entry to dvh1. --extra-byte adds 0x80 after the VPS in hvcC, like the user's 4K DV 3D file.
The RPU layout is the one of xr-bitstream's TestRpu.kt; its curves undo the ones in make_dv_ipt.swift.
"""
import struct
import sys


class Bits:
    def __init__(self):
        self.b = []

    def u(self, v, n):
        self.b += [(v >> i) & 1 for i in range(n - 1, -1, -1)]

    def ue(self, v):
        v += 1
        self.u(v, 2 * v.bit_length() - 1)

    def se(self, v):
        self.ue(2 * v - 1 if v > 0 else -2 * v)

    def bytes(self):
        while len(self.b) % 8:
            self.b.append(0)
        return bytes(int("".join(map(str, self.b[i:i + 8])), 2) for i in range(0, len(self.b), 8))


def rpu():
    w = Bits()
    w.u(0x19, 8); w.u(2, 6); w.u(18, 11); w.u(0, 4); w.u(0, 4)
    w.u(1, 1); w.u(0, 1); w.u(0, 2); w.ue(23); w.u(1, 2); w.u(1, 1)
    w.ue(2); w.ue(2); w.ue(4); w.u(0, 1); w.u(0, 3); w.u(0, 1); w.u(1, 1)
    w.u(1, 1); w.u(0, 1); w.ue(0); w.ue(0); w.ue(0)
    for _ in range(3):
        w.ue(0); w.u(0, 10); w.u(1023, 10)
    w.ue(0); w.ue(0)
    for coefs in ((0.0, 0.8, 0.2), (0.1, 0.8, 0.0), (0.1, 0.8, 0.0)):
        w.ue(0); w.ue(1)
        for c in coefs:
            f = round(c * (1 << 23))
            w.se(f >> 23); w.u(f & ((1 << 23) - 1), 23)
    w.ue(0); w.ue(0); w.ue(1)
    for v in (8192, 799, 1681, 8192, -933, 1091, 8192, 267, -5545):
        w.u(v & 0xFFFF, 16)
    for v in (0, 1 << 27, 1 << 27):
        w.u(v, 32)
    for v in (17081, -349, -349, -349, 17081, -349, -349, -349, 17081):
        w.u(v & 0xFFFF, 16)
    w.u(65535, 16); w.u(0, 16); w.u(0, 16); w.u(0, 32)
    w.u(12, 5); w.u(2, 2); w.u(0, 2); w.u(1, 2)
    w.u(7, 12); w.u(2081, 12); w.u(42, 10)  # 100 nits
    w.ue(0)
    body = w.bytes()
    crc = 0xFFFFFFFF
    for x in body[1:]:
        crc ^= x << 24
        for _ in range(8):
            crc = ((crc << 1) ^ 0x04C11DB7) & 0xFFFFFFFF if crc & 0x80000000 else (crc << 1) & 0xFFFFFFFF
    out, zeros = bytearray(b"\x7c\x01"), 0
    for x in body + struct.pack(">I", crc) + b"\x80":
        if zeros >= 2 and x <= 3:
            out.append(3); zeros = 0
        out.append(x)
        zeros = zeros + 1 if x == 0 else 0
    return bytes(out)


CONTAINERS = {b"moov", b"trak", b"mdia", b"minf", b"stbl"}


def boxes(d, pos, end):
    while pos + 8 <= end:
        size, kind = struct.unpack(">I4s", d[pos:pos + 8])
        head = 8
        if size == 1:
            size, head = struct.unpack(">Q", d[pos + 8:pos + 16])[0], 16
        elif size == 0:
            size = end - pos
        yield kind, pos, pos + head, pos + size
        pos += size


def box(kind, payload):
    return struct.pack(">I4s", len(payload) + 8, kind) + payload


def main():
    args = [a for a in sys.argv[1:] if not a.startswith("--")]
    extra, with_rpu = "--extra-byte" in sys.argv, "--no-rpu" not in sys.argv
    d, profile = open(args[0], "rb").read(), int(args[2])
    t = {}

    def scan(a, b):
        for kind, _, s, e in boxes(d, a, b):
            if kind in CONTAINERS:
                scan(s, e)
            elif kind in (b"stsz", b"stsc", b"stco", b"co64") and kind not in t:
                t[kind] = d[s:e]
    scan(0, len(d))
    fixed, count = struct.unpack(">II", t[b"stsz"][4:12])
    sizes = [fixed] * count if fixed else struct.unpack(f">{count}I", t[b"stsz"][12:12 + 4 * count])
    if b"stco" in t:
        chunks = struct.unpack(f">{len(t[b'stco'][8:]) // 4}I", t[b"stco"][8:])
    else:
        chunks = struct.unpack(f">{len(t[b'co64'][8:]) // 8}Q", t[b"co64"][8:])
    runs = [struct.unpack(">III", t[b"stsc"][i:i + 12]) for i in range(8, len(t[b"stsc"]), 12)]
    samples, n = [], 0
    for c, pos in enumerate(chunks, 1):
        for _ in range([r[1] for r in runs if r[0] <= c][-1]):
            if n < count:
                samples.append(d[pos:pos + sizes[n]]); pos += sizes[n]; n += 1
    nal = rpu()
    tail = struct.pack(">I", len(nal)) + nal if with_rpu else b""
    out = [s + tail for s in samples]

    def config(payload):  # hvcC: 0x80 after the VPS
        p, arrays, res = 23, payload[22], bytearray(payload[:23])
        for _ in range(arrays):
            kind, num = payload[p] & 63, struct.unpack(">H", payload[p + 1:p + 3])[0]
            res += payload[p:p + 3]; p += 3
            for _ in range(num):
                size = struct.unpack(">H", payload[p:p + 2])[0]
                unit = payload[p + 2:p + 2 + size] + (b"\x80" if kind == 32 else b""); p += 2 + size
                res += struct.pack(">H", len(unit)) + unit
        return bytes(res)

    def rebuild(a, b, base):
        res = b""
        for kind, s0, s, e in boxes(d, a, b):
            if kind in CONTAINERS:
                res += box(kind, rebuild(s, e, base))
            elif kind == b"stsz":
                res += box(kind, struct.pack(f">III{count}I", 0, 0, count, *map(len, out)))
            elif kind == b"stsc":
                res += box(kind, struct.pack(">IIIII", 0, 1, 1, count, 1))
            elif kind in (b"stco", b"co64"):
                res += box(b"stco", struct.pack(">III", 0, 1, base))
            elif kind == b"stsd":
                entry = d[s + 8:e]
                fourcc, inner = entry[4:8], entry[86:struct.unpack(">I", entry[:4])[0]]
                kids = b""
                for k, _, ks, ke in boxes(inner, 0, len(inner)):
                    kids += box(k, config(inner[ks:ke]) if k == b"hvcC" and extra else inner[ks:ke])
                kids += box(b"dvcC" if profile < 8 else b"dvvC", bytes([1, 0, profile << 1, (6 << 3) | 5, 0]) + bytes(19))
                res += box(kind, d[s:s + 8] + box(b"dvh1" if profile == 5 else fourcc, entry[8:86] + kids))
            elif kind != b"sdtp":
                res += d[s0:e]
        return res

    ftyp = box(b"ftyp", b"mp42\0\0\0\0mp42isomhvc1")
    moov = next((s0, e) for k, s0, _, e in boxes(d, 0, len(d)) if k == b"moov")
    head = len(ftyp) + len(rebuild(*moov, 0)) + 8
    open(args[1], "wb").write(ftyp + rebuild(*moov, head) + box(b"mdat", b"".join(out)))
    print(f"{args[1]}: {count} samples, RPU {len(nal)} bytes")


main()
