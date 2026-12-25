#!/usr/bin/env python3
# /// script
# requires-python = ">=3.11"
# dependencies = ["numpy", "pillow"]
# ///
"""Home theater (P7.6): mixes the baked light groups into the three light maps and packs app/src/xr/assets/env/home_theater.

    uv run xr-scripts/rooms/home_pack.py [--out folder]        # after home_build.py -- build and -- bake

MIX is the place to change brightness and mood: no new bake needed.
"""
import argparse
import ast
import json
import subprocess
import sys
from pathlib import Path

import numpy as np
from PIL import Image

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
WORK = ROOT / "xr-local/assets/home/work"
MIX = {
    "film": {"cove": 0.03, "sconce": 0.07, "step": 0.30},
    "house": {"cove": 0.8, "sconce_front": 2.9, "sconce": 3.5, "down": 8.0, "down_front": 10.0, "down_back": 12.0, "step": 1.8, "rack": 3.5},
    "screen": {"screen": 1.8},  # more than a real white screen of this size gives: the eye is dark-adapted
}
SCREEN = "0.32,3.6,3.8,2.1375,0"  # = EnvironmentSpec HOME_THEATER and home_model.py
LICENCE = ("Own model and light, made by xr-scripts/rooms/home_build.py. Textures CC0 1.0: Poly Haven (black_walnut_veneer_02 by Jenelle "
           "van Heerden, brown_leather by Rob Tuytel, poly_wool_herringbone by colormass and Rico Cilliers), ambientCG (Carpet012).")


def table(name):
    """A literal from home_build.py, which only Blender can import."""
    for node in ast.parse((HERE / "home_build.py").read_text()).body:
        if isinstance(node, ast.Assign) and getattr(node.targets[0], "id", "") == name:
            return ast.literal_eval(node.value)
    sys.exit(f"home_build.py has no {name}")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--out", type=Path, default=ROOT / "app/src/xr/assets/env/home_theater")
    out = parser.parse_args().out
    groups = {g: np.maximum(np.load(WORK / f"L_{g}.npy"), 0) for g in {g for m in MIX.values() for g in m}}
    scales, files = [], []
    for state in ("film", "house", "screen"):
        light = sum(w * groups[g] for g, w in MIX[state].items())
        if state == "house":  # soft shoulder, so lamp-lit spots keep their colour
            light = np.where(light > 0.9, 0.9 + 0.9 * np.tanh((light - 0.9) / 0.9), light)
        if state == "screen":
            light = light.mean(axis=2)
        scale = float(np.percentile(light, 99.97))
        unit = np.clip(light / scale, 0, 1)
        if state != "screen":
            unit = np.where(unit <= 0.0031308, unit * 12.92, 1.055 * unit ** (1 / 2.4) - 0.055)
        pixels = np.rint(unit * (65535 if state == "screen" else 255)).astype(np.uint16 if state == "screen" else np.uint8)
        file = WORK / f"map_{state}.png"
        Image.fromarray(pixels).save(file, compress_level=1)
        files.append(str(file))
        scales.append(round(scale, 5))
        print(f"{state}: light 1.0 = {scale:.4f}, median {np.median(light):.5f}")
    config = {"lightScale": scales, "materials": {n: {"emissiveHouse": h, "emissiveFilm": f} for n, (h, f) in table("EMISSIVE").items()}}
    (WORK / "config.json").write_text(json.dumps(config, indent=1))
    out.mkdir(parents=True, exist_ok=True)
    for old in out.glob("*"):
        old.unlink()
    subprocess.run([sys.executable, str(HERE.parent / "env_convert.py"), "pack", "--gltf", str(WORK / "home.glb"), "--config",
                    str(WORK / "config.json"), "--out", str(out), "--light-film", files[0], "--light-house", files[1], "--light-screen",
                    files[2], f"--screen={SCREEN}", "--head-box", "0.4", "--light-levels", "2", "--screen-floor", "0.25", "--licence", LICENCE], check=True)
    print(f"{sum(f.stat().st_size for f in out.iterdir()) / 1e6:.1f} MB in {out}")


if __name__ == "__main__":
    main()
