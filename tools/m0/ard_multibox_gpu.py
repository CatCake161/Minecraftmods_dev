#!/usr/bin/env python3
"""GPU two-box ARD prototype (<=500 Hz).

Boxes keep their DCT-II modal state on the device.  Each step runs:
  ardStep (both boxes) -> eval6 (both) -> residual -> project (both)
The six x-slices next to the interface are evaluated by separable DCT
transforms; the interface force is projected back with the transpose.

Run::

    python tools/m0/ard_multibox_gpu.py --duration 1.5
"""

from __future__ import annotations

import argparse
import ctypes
import json
import math
import time
from pathlib import Path

import numpy as np
from scipy.io import wavfile
from scipy.signal import resample_poly

from ard_room import build, metrics
from ard_room_gpu import Cuda, as_device, launch

C = 343.0
FMAX = 500.0
FS = 4000.0
DX = 0.25
PPW = C / (FMAX * DX)
ROOM = (12.0, 5.25, 6.75)
SPLIT = 9.0
SOURCE = (11.3325, 1.8, 3.375)
RECEIVER = (6.375, 1.8, 3.375)


def load_walls(path: str):
    data = json.loads(Path(path).read_text(encoding="utf-8"))
    return (np.asarray(data["walls"], dtype=np.float64),
            np.asarray(data["bandsHz"], dtype=np.float64))


def basis_matrix(n: int, length: float, xs) -> np.ndarray:
    xs = np.asarray(xs, dtype=np.float64)
    k = np.arange(n, dtype=np.float64)
    values = np.sqrt(2.0 / n) * np.cos(
        np.pi * np.outer(xs, k) / length)
    values[:, 0] = 1.0 / np.sqrt(n)
    return values.astype(np.float32)


def load_module(cuda: Cuda, path: Path):
    module = ctypes.c_void_p()
    image = path.read_bytes() + b"\0"
    cuda.check(cuda.cuModuleLoadData(ctypes.byref(module), image),
               "cuModuleLoadData")
    return module


def function(cuda: Cuda, module, name: str):
    fn = ctypes.c_void_p()
    cuda.check(cuda.cuModuleGetFunction(ctypes.byref(fn), module,
                                        name.encode()), "cuModuleGetFunction")
    return fn


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--duration", type=float, default=1.5)
    ap.add_argument("--walls", default="run/cinema-m0/ard/wall-alpha.json")
    ap.add_argument("--ptx", default="docs/examples/cuda_audio")
    ap.add_argument("--out", default="run/cinema-m0/ard/multibox-gpu.wav")
    ap.add_argument("--json", default="run/cinema-m0/ard/multibox-gpu.json")
    ap.add_argument("--no-interface", action="store_true")
    ap.add_argument("--partial", action="store_true")
    args = ap.parse_args()

    alpha, bands = load_walls(args.walls)
    zero = np.zeros_like(alpha[0])
    size_a = (SPLIT, ROOM[1], ROOM[2])
    size_b = (ROOM[0] - SPLIT, ROOM[1], ROOM[2])
    src_b = (SOURCE[0] - SPLIT, SOURCE[1], SOURCE[2])
    model_a = build(FMAX, PPW, C, 0.334, FS, size_a, SOURCE, RECEIVER,
                    dtype=np.float32,
                    wall_alpha=np.stack([alpha[0], zero, alpha[2],
                                         alpha[3], alpha[4], alpha[5]]),
                    wall_bands=bands)
    model_b = build(FMAX, PPW, C, 0.334, FS, size_b, src_b,
                    (RECEIVER[0] - SPLIT, RECEIVER[1], RECEIVER[2]),
                    dtype=np.float32,
                    wall_alpha=np.stack([zero, alpha[1], alpha[2],
                                         alpha[3], alpha[4], alpha[5]]),
                    wall_bands=bands)
    model_a["force_p"][:] = 0.0
    model_a["force_v"][:] = 0.0

    nxa, ny, nz = (int(v) for v in model_a["sizes"])
    nxb = int(model_b["sizes"][0])
    dx = float(model_a["dx"])
    dy = size_a[1] / ny
    dz = size_a[2] / nz
    px_a = basis_matrix(nxa, size_a[0],
                        [(nxa - 6 + i + 0.5) * dx for i in range(6)])
    px_b = basis_matrix(nxb, size_b[0], [(j + 0.5) * dx for j in range(6)])
    py = basis_matrix(ny, size_a[1], [(y + 0.5) * dy for y in range(ny)])
    pz = basis_matrix(nz, size_a[2], [(z + 0.5) * dz for z in range(nz)])

    steps = int(round(args.duration * FS))
    tau = 1.0 / (2.0 * math.pi * FMAX)
    t0 = 4.0 * tau
    source = np.exp(-0.5 * ((np.arange(steps) / FS - t0) / tau) ** 2)
    force_steps = max(4, int(math.ceil(12.0 * tau * FS)))
    y0, z0 = 0, 0
    ny_sub = ny // 2 if args.partial else ny
    nz_sub = nz

    cuda = Cuda()
    cuda.check(cuda.cuInit(0), "cuInit")
    device = ctypes.c_int()
    cuda.check(cuda.cuDeviceGet(ctypes.byref(device), 0), "cuDeviceGet")
    context = ctypes.c_void_p()
    cuda.check(cuda.cuCtxCreate(ctypes.byref(context), 0, device), "cuCtxCreate")

    module_step = load_module(cuda, Path(args.ptx) / "ard_step.ptx")
    module_mb = load_module(cuda, Path(args.ptx) / "ard_multibox.ptx")
    f_step = function(cuda, module_step, "ardStep")
    f_eval = function(cuda, module_mb, "eval6")
    f_res = function(cuda, module_mb, "residual")
    f_proj = function(cuda, module_mb, "project")

    def up(array):
        return as_device(cuda, np.ascontiguousarray(array, dtype=np.float32))

    n_a = model_a["w2"].size
    n_b = model_b["w2"].size
    p_a = up(np.zeros(n_a)); v_a = up(np.zeros(n_a))
    p_b = up(np.zeros(n_b)); v_b = up(np.zeros(n_b))
    d_a = up(model_a["a"]); d_b = up(model_b["a"])
    db_a = up(model_a["b"]); db_b = up(model_b["b"])
    e_a = up(model_a["e"]); e_b = up(model_b["e"])
    f_a = up(model_a["force_p"]); f_b = up(model_b["force_p"])
    g_a = up(model_a["force_v"]); g_b = up(model_b["force_v"])
    psi_a = up(model_a["psi_r"]); psi_b = up(np.zeros(n_b))
    px6_a = up(px_a); px6_b = up(px_b)
    py_d = up(py); pz_d = up(pz)
    a6 = up(np.zeros(6 * ny_sub * nz_sub))
    b6 = up(np.zeros(6 * ny_sub * nz_sub))
    fa3 = up(np.zeros(3 * ny_sub * nz_sub))
    fb3 = up(np.zeros(3 * ny_sub * nz_sub))
    out_a = up(np.zeros(steps)); out_b = up(np.zeros(1))
    a_a = up(model_a["d"]); a_b = up(model_b["d"])

    block = 256
    grid_a = min((n_a + block - 1) // block, 1024)
    grid_b = min((n_b + block - 1) // block, 1024)
    step_args_a = [p_a, v_a, d_a, db_a, a_a, e_a, f_a, g_a, psi_a,
                   ctypes.c_float(0.0), ctypes.c_int(0), None,
                   ctypes.c_int(n_a)]
    step_args_b = [p_b, v_b, d_b, db_b, a_b, e_b, f_b, g_b, psi_b,
                   ctypes.c_float(0.0), ctypes.c_int(0), out_b,
                   ctypes.c_int(n_b)]

    start = time.time()
    for step in range(steps):
        step_args_a[9] = ctypes.c_float(0.0)
        step_args_a[10] = ctypes.c_int(0)
        step_args_a[11] = ctypes.c_uint64(out_a.value + step * 4)
        launch(cuda, f_step, grid_a, block, step_args_a)

        step_args_b[9] = ctypes.c_float(float(source[step]))
        step_args_b[10] = ctypes.c_int(1 if step < force_steps else 0)
        launch(cuda, f_step, grid_b, block, step_args_b)

        if not args.no_interface:
            launch(cuda, f_eval, 1, block,
                   [p_a, px6_a, py_d, pz_d, a6,
                    ctypes.c_int(nxa), ctypes.c_int(ny), ctypes.c_int(nz),
                    ctypes.c_int(y0), ctypes.c_int(z0),
                    ctypes.c_int(ny_sub), ctypes.c_int(nz_sub)])
            launch(cuda, f_eval, 1, block,
                   [p_b, px6_b, py_d, pz_d, b6,
                    ctypes.c_int(nxb), ctypes.c_int(ny), ctypes.c_int(nz),
                    ctypes.c_int(y0), ctypes.c_int(z0),
                    ctypes.c_int(ny_sub), ctypes.c_int(nz_sub)])
            launch(cuda, f_res, 1, block,
                   [a6, b6, fa3, fb3, ctypes.c_float(C), ctypes.c_float(dx),
                    ctypes.c_int(nxa), ctypes.c_int(ny_sub),
                    ctypes.c_int(nz_sub)])
            launch(cuda, f_proj, 1, block,
                   [fa3, px6_a, py_d, pz_d, v_a, ctypes.c_float(1.0 / FS),
                    ctypes.c_int(3), ctypes.c_int(nxa), ctypes.c_int(ny),
                    ctypes.c_int(nz), ctypes.c_int(y0), ctypes.c_int(z0),
                    ctypes.c_int(ny_sub), ctypes.c_int(nz_sub)])
            launch(cuda, f_proj, 1, block,
                   [fb3, px6_b, py_d, pz_d, v_b, ctypes.c_float(1.0 / FS),
                    ctypes.c_int(0), ctypes.c_int(nxb), ctypes.c_int(ny),
                    ctypes.c_int(nz), ctypes.c_int(y0), ctypes.c_int(z0),
                    ctypes.c_int(ny_sub), ctypes.c_int(nz_sub)])
    cuda.check(cuda.cuCtxSynchronize(), "cuCtxSynchronize")
    elapsed = time.time() - start

    ir = np.zeros(steps, dtype=np.float32)
    cuda.check(cuda.cuMemcpyDtoH(ir.ctypes.data_as(ctypes.c_void_p), out_a,
                                 steps * 4), "cuMemcpyDtoH")
    tmp_a = np.zeros(n_a, dtype=np.float32)
    tmp_b = np.zeros(n_b, dtype=np.float32)
    cuda.check(cuda.cuMemcpyDtoH(tmp_a.ctypes.data_as(ctypes.c_void_p), p_a,
                                 n_a * 4), "copy p_a")
    cuda.check(cuda.cuMemcpyDtoH(tmp_b.ctypes.data_as(ctypes.c_void_p), p_b,
                                 n_b * 4), "copy p_b")
    print("ir finite", bool(np.isfinite(ir).all()), "max", float(np.abs(ir).max()))
    print("p_a max", float(np.abs(tmp_a).max()), "p_b max", float(np.abs(tmp_b).max()))
    ir /= max(np.abs(ir).max(), 1e-30)
    print(f"run {elapsed:.2f} s  steps {steps}  modes {n_a}+{n_b}")
    result = metrics(ir.astype(np.float64), FS, [250, 500, 1000])
    for freq, value in result.items():
        print(f"  {freq:>4} Hz EDT={value['edt']:.3f} "
              f"T30={value['t30']:.3f} gap={value['gap']:+.2f}")

    out = Path(args.out)
    out.parent.mkdir(parents=True, exist_ok=True)
    wavfile.write(out, int(FS), ir)
    play = resample_poly(ir, 48000, int(FS))
    wavfile.write(out.with_name(out.stem + "-48k.wav"), 48000,
                  play.astype(np.float32))
    Path(args.json).write_text(json.dumps({
        "solver": "ard-multibox-cuda", "fs": FS, "steps": steps,
        "modes": [int(n_a), int(n_b)], "runSeconds": elapsed,
        "metrics": result}, indent=2), encoding="utf-8")
    print("wrote", out, "and", out.with_name(out.stem + "-48k.wav"))


if __name__ == "__main__":
    main()

