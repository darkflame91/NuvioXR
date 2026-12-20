#!/usr/bin/env python3
"""Export the ZipDepth `_npu` checkpoint to the static-shape ONNX model NuvioXR bundles (P3.5b, ZD-8).

ZipDepth: https://github.com/fabiotosi92/ZipDepth (code MIT; weights treated as MIT by the user's
decision of 2026-12-20, D84). The output is committed as
`app/src/xr/assets/zipdepth/zipdepth_base_npu_384x224.onnx` (xr flavor only); the build
pins its SHA-256 (`ZipDepthModel.SHA256`, checked by a JVM test), so re-run this script only when changing
the pinned commit or the input shape, and update both pins.

Usage (macOS / Linux, needs `uv`, network for the first run):
    uv run --python 3.12 --with 'torch>=2.12' --with onnx --with onnxruntime \
        --with numpy python3 -I xr-scripts/zipdepth_export.py [--work DIR] [--out FILE] [--check]

Steps: fetch the repo at the pinned commit -> verify the checkpoint SHA-256 -> run the upstream
`scripts/export.py --npu --height 224 --width 384 --opset 17` -> (with --check) run the ONNX once
with onnxruntime on a synthetic frame and print the output shape and range.
"""

import argparse
import hashlib
import subprocess
import sys
from pathlib import Path

REPO = "https://github.com/fabiotosi92/ZipDepth.git"
COMMIT = "91f3fd21e131641f51e8d35736d1958350180e3a"
CKPT = "checkpoints/zipdepth_base_npu.pth"
CKPT_SHA256 = "627c04fda584133ead4310074884a4a037061b4c01ba86e73e492ea30fab570d"
HEIGHT, WIDTH = 224, 384


def sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def run(cmd, cwd=None):
    print("+", " ".join(str(c) for c in cmd), flush=True)
    subprocess.run(cmd, cwd=cwd, check=True)


def fetch(work: Path) -> Path:
    src = work / "ZipDepth"
    if not (src / ".git").exists():
        work.mkdir(parents=True, exist_ok=True)
        run(["git", "init", "-q", str(src)])
        run(["git", "remote", "add", "origin", REPO], cwd=src)
    run(["git", "fetch", "-q", "--depth", "1", "origin", COMMIT], cwd=src)
    run(["git", "checkout", "-q", "--force", COMMIT], cwd=src)
    return src


def check(onnx_path: Path):
    import numpy as np
    import onnxruntime as ort

    sess = ort.InferenceSession(str(onnx_path), providers=["CPUExecutionProvider"])
    inp = sess.get_inputs()[0]
    out = sess.get_outputs()[0]
    print(f"input  {inp.name} {inp.shape} {inp.type}")
    print(f"output {out.name} {out.shape} {out.type}")
    # Synthetic frame: a bright "near" disc at the bottom-centre over a vertical gradient.
    y, x = np.mgrid[0:HEIGHT, 0:WIDTH].astype(np.float32)
    img = np.stack([y / HEIGHT, 0.5 * np.ones_like(y), 1 - y / HEIGHT])
    disc = ((x - WIDTH / 2) ** 2 + (y - 0.75 * HEIGHT) ** 2) < (0.15 * HEIGHT) ** 2
    img[:, disc] = np.array([0.9, 0.2, 0.2], dtype=np.float32)[:, None]
    import time
    t = time.perf_counter()
    d = sess.run(None, {inp.name: img[None]})[0]
    ms = (time.perf_counter() - t) * 1000
    print(f"depth  shape {d.shape} min {d.min():.4f} max {d.max():.4f} mean {d.mean():.4f}  ({ms:.0f} ms, host CPU)")
    print(f"top-row mean {d[..., :8, :].mean():.4f}  bottom-row mean {d[..., -8:, :].mean():.4f}  disc mean {d[..., disc].mean():.4f}")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--work", type=Path, default=Path("build/zipdepth-export"))
    ap.add_argument("--out", type=Path,
                    default=Path("app/src/xr/assets/zipdepth/zipdepth_base_npu_384x224.onnx"))
    ap.add_argument("--check", action="store_true", help="run the exported model once with onnxruntime")
    ap.add_argument("--check-only", action="store_true", help="only run the check on --out")
    args = ap.parse_args()

    if not args.check_only:
        src = fetch(args.work.resolve())
        ckpt = src / CKPT
        digest = sha256(ckpt)
        print(f"checkpoint sha256 {digest}")
        if digest != CKPT_SHA256:
            sys.exit(f"checkpoint SHA-256 mismatch: expected {CKPT_SHA256}")
        out = args.out.resolve()
        out.parent.mkdir(parents=True, exist_ok=True)
        # The upstream script calls torch.onnx.export(); torch >= 2.9 defaults to the dynamo exporter, which emits
        # opset 18 (its down-conversion to 17 fails on this graph) and external weight data. Force the TorchScript
        # exporter: real opset 17, weights embedded, one self-contained file.
        wrapper = ("import functools, runpy, sys, torch.onnx; "
                   "torch.onnx.export = functools.partial(torch.onnx.export, dynamo=False); "
                   "sys.argv = ['scripts/export.py'] + sys.argv[1:]; "
                   "sys.path.insert(0, '.'); runpy.run_path('scripts/export.py', run_name='__main__')")
        run([sys.executable, "-c", wrapper, "--ckpt", CKPT, "--format", "onnx", "--npu",
             "--height", str(HEIGHT), "--width", str(WIDTH), "--opset", "17", "--output", str(out)],
            cwd=src)
        import onnx
        model = onnx.load(str(out))
        opsets = {o.domain or "ai.onnx": o.version for o in model.opset_import}
        print(f"opsets {opsets}")
        if opsets.get("ai.onnx") != 17:
            sys.exit("expected opset 17")
        for stray in out.parent.glob(out.stem + "*.data"):
            sys.exit(f"unexpected external data file {stray}")
        print(f"onnx sha256 {sha256(out)}  size {out.stat().st_size} bytes")
    if args.check or args.check_only:
        check(args.out.resolve())


if __name__ == "__main__":
    main()
