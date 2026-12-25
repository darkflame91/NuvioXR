#!/usr/bin/env python3
"""Quantise a bundled fp32 depth model to the int8 model NuvioXR bundles beside it (P3.5c, BL52, ZD-8).

--model zipdepth: zipdepth_base_npu_384x224.onnx  (made by zipdepth_export.py)  -> zipdepth_base_npu_384x224_int8.onnx
--model edgepad : zipdepth_wide_512x288.onnx      (release file, see NOTICE)    -> zipdepth_wide_512x288_int8.onnx
Both live in app/src/xr/assets/zipdepth/.

Method: onnxruntime static post-training quantisation, QDQ format (QuantizeLinear / DequantizeLinear pairs around the
Conv nodes), per-channel int8 weights, uint8 activations, calibrated on natural frames. The app runs them on ONNX
Runtime's CPU provider (the shipped library has no XNNPACK).
The opset (17) and IR version (8) of the fp32 model are kept, and the input / output names and shapes are unchanged.

Calibration frames: PNG files of the model's input size, 384x224 or 512x288 (the app squeezes every video frame to this
size with a bilinear filter, so scale the same way, e.g. `ffmpeg -i video.mkv -vf
fps=1/27,scale=384:224:flags=bilinear -pix_fmt rgb24 frames/f%03d.png`). Use 20-50 varied frames. Held-out frames (not used for calibration) are compared against fp32.

Usage (needs `uv`; first run downloads the packages):
    uv run --python 3.12 --with onnx --with onnxruntime --with numpy --with pillow python3 -I \
        xr-scripts/zipdepth_quantize.py --model edgepad --calib DIR_OF_PNGS [--heldout DIR_OF_PNGS] [--method minmax|percentile]
The SHA-256 of each committed file is pinned in TheaterDepth3d (checked by TheaterDepth3dTest).
"""

import argparse
import hashlib
from pathlib import Path

import numpy as np

DEFAULT_DIR = Path("app/src/xr/assets/zipdepth")
# EdgePad: 99.999 cut its activation ranges badly (held-out correlation 0.948, minimum 0.36); 99.99 gives 0.985 / 0.87.
# Its pools and softmax stay float: they are cheap, and rounding them costs accuracy.
EDGEPAD_OPS = ["Conv", "Relu", "Resize", "Concat", "MaxPool", "Mul", "Add", "Slice", "Sigmoid"]
MODELS = {  # fp32 file, int8 file, calibration percentile, quantised operators (None = all)
    "zipdepth": ("zipdepth_base_npu_384x224.onnx", "zipdepth_base_npu_384x224_int8.onnx", 99.999, None),
    "edgepad": ("zipdepth_wide_512x288.onnx", "zipdepth_wide_512x288_int8.onnx", 99.99, EDGEPAD_OPS),
}


def input_size(model: Path):
    """(width, height) of the model's static 1x3xHxW input."""
    import onnx

    dims = [d.dim_value for d in onnx.load(str(model)).graph.input[0].type.tensor_type.shape.dim]
    return dims[3], dims[2]


def load_frames(directory: Path, size):
    from PIL import Image

    frames = []
    for path in sorted(directory.glob("*.png")):
        img = Image.open(path).convert("RGB")
        if img.size != size:
            img = img.resize(size, Image.BILINEAR)
        arr = np.asarray(img, dtype=np.float32) / 255.0  # same as the app: RGB / 255, planar NCHW
        frames.append(arr.transpose(2, 0, 1)[None].copy())
    return frames


def normalise(depth: np.ndarray) -> np.ndarray:
    """The app's robust normalisation (ZD-3c): 2nd / 98th percentile to [0, 1]."""
    lo, hi = np.percentile(depth, [2, 98])
    return np.clip((depth - lo) / max(hi - lo, 1e-6), 0.0, 1.0)


def sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def quantise(src: Path, dst: Path, frames, method: str, percentile: float, ops):
    import onnx
    from onnxruntime.quantization import CalibrationDataReader, CalibrationMethod, QuantFormat, QuantType, quantize_static

    input_name = onnx.load(str(src)).graph.input[0].name

    class Reader(CalibrationDataReader):
        def __init__(self):
            self.it = iter(frames)

        def get_next(self):
            frame = next(self.it, None)
            return None if frame is None else {input_name: frame}

    calibrate = {"minmax": CalibrationMethod.MinMax, "percentile": CalibrationMethod.Percentile}[method]
    extra = {"CalibPercentile": percentile} if method == "percentile" else {}
    quantize_static(
        str(src), str(dst), Reader(),
        quant_format=QuantFormat.QDQ,
        per_channel=True,
        weight_type=QuantType.QInt8,
        activation_type=QuantType.QUInt8,
        calibrate_method=calibrate,
        op_types_to_quantize=ops,
        extra_options={"ActivationSymmetric": False, "WeightSymmetric": True, **extra},
    )
    # Keep the runtime's accepted IR version (the app's onnxruntime 1.28.2 reads what the fp32 model uses).
    model = onnx.load(str(dst))
    fp32 = onnx.load(str(src))
    model.ir_version = fp32.ir_version
    onnx.save(model, str(dst))
    opsets = {o.domain or "ai.onnx": o.version for o in model.opset_import}
    print(f"opsets {opsets}  ir {model.ir_version}")
    assert opsets.get("ai.onnx") == 17, "expected opset 17"


def compare(fp32_path: Path, int8_path: Path, frames):
    import onnxruntime as ort

    a = ort.InferenceSession(str(fp32_path), providers=["CPUExecutionProvider"])
    b = ort.InferenceSession(str(int8_path), providers=["CPUExecutionProvider"])
    ia, ib = a.get_inputs()[0], b.get_inputs()[0]
    oa, ob = a.get_outputs()[0], b.get_outputs()[0]
    assert (ia.name, ia.shape) == (ib.name, ib.shape) and (oa.name, oa.shape) == (ob.name, ob.shape), "io mismatch"
    print(f"input {ia.name} {ia.shape}  output {oa.name} {oa.shape}")
    corr, mae = [], []
    for frame in frames:
        da = normalise(a.run(None, {ia.name: frame})[0])
        db = normalise(b.run(None, {ib.name: frame})[0])
        corr.append(float(np.corrcoef(da.ravel(), db.ravel())[0, 1]))
        mae.append(float(np.abs(da - db).mean()))
    print(f"held-out {len(frames)} frames: correlation mean {np.mean(corr):.4f} min {np.min(corr):.4f}; "
          f"mean abs error (normalised 0..1) mean {np.mean(mae):.4f} max {np.max(mae):.4f}")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", choices=sorted(MODELS), default="zipdepth")
    ap.add_argument("--dir", type=Path, default=DEFAULT_DIR)
    ap.add_argument("--calib", type=Path, help="directory of calibration PNGs of the model's input size (20-50 natural frames)")
    ap.add_argument("--heldout", type=Path, help="directory of PNGs compared fp32 vs int8 (not used to calibrate)")
    ap.add_argument("--method", choices=["minmax", "percentile"], default="percentile")
    ap.add_argument("--out", type=Path, help="output file (default: the int8 name beside the fp32 model)")
    ap.add_argument("--compare-only", action="store_true", help="skip quantising; only compare --out with fp32")
    args = ap.parse_args()
    fp32, int8, percentile, ops = MODELS[args.model]
    src = args.dir / fp32
    dst = args.out or args.dir / int8
    size = input_size(src)
    if not args.compare_only:
        if not args.calib:
            ap.error("--calib is required")
        frames = load_frames(args.calib, size)
        print(f"calibrating on {len(frames)} frames ({args.method})")
        quantise(src, dst, frames, args.method, percentile, ops)
    print(f"{dst}  {dst.stat().st_size} bytes  sha256 {sha256(dst)}")
    if args.heldout:
        compare(src, dst, load_frames(args.heldout, size))


if __name__ == "__main__":
    main()
