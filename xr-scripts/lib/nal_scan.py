#!/usr/bin/env python3
"""Count H.264 NAL types (Annex B start codes) in the first N MB of a file. Used to prove MVC presence.
NAL 20 = coded slice extension (MVC non-base view), NAL 15 = subset SPS. Stdlib only."""
import collections, sys

def main():
    path = sys.argv[1]
    mb = int(sys.argv[2]) if len(sys.argv) > 2 else 32
    data = open(path, "rb").read(mb << 20)
    c = collections.Counter()
    i = data.find(b"\x00\x00\x01")
    while i != -1 and i + 3 < len(data):
        c[data[i + 3] & 0x1F] += 1
        i = data.find(b"\x00\x00\x01", i + 3)
    names = {1: "slice", 5: "IDR", 7: "SPS", 8: "PPS", 14: "prefix", 15: "subsetSPS", 20: "sliceExt(MVC)"}
    print(" ".join("%s=%d" % (names.get(k, k), v) for k, v in sorted(c.items()) if k in names))
    print("MVC_NAL20_PRESENT" if c.get(20) else "no NAL 20")

main()
