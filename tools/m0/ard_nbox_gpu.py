#!/usr/bin/env python3
"""N-box ARD scheduler on an x-chain (3 boxes, full-face interfaces).

This is the first N-box run: it uses the automatic split planes and the
validated full-face x-interface kernel.  The boxes partition the room along x;
the y/z faces keep the room's wall alpha.  Compare with the single box.

Run::

    python tools/m0/ard_nbox_gpu.py --duration 1.5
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
SPLITS = [0.0, 2.25, 3.75, 12.0]
SOURCE = (11.3325, 1.73, 0.54)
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
    ap.add_argument("--out", default="run/cinema-m0/ard/nbox-gpu.wav")
    ap.add_argument("--json", default="run/cinema-m0/ard/nbox-gpu.json")
    args = ap.parse_args()

    alpha, bands = load_walls(args.walls)
    zero = np.zeros_like(alpha[0])
    nbox = len(SPLITS) - 1
    boxes = []
    for i in range(nbox):
        x0, x1 = SPLITS[i], SPLITS[i + 1]
        size = (x1 - x0, ROOM[1], ROOM[2])
        src = (SOURCE[0] - x0, SOURCE[1], SOURCE[2])
        rec = (RECEIVER[0] - x0, RECEIVER[1], RECEIVER[2])
        has_src = x0 <= SOURCE[0] < x1
        has_rec = x0 <= RECEIVER[0] < x1
        ax = np.stack([
            alpha[0] if i == 0 else zero,
            alpha[1] if i == nbox - 1 else zero,
            alpha[2], alpha[3], alpha[4], alpha[5]])
        model = build(FMAX, PPW, C, 0.334, FS, size, src, rec,
                      dtype=np.float32, wall_alpha=ax, wall_bands=bands)
        if not has_src:
            model["force_p"][:] = 0.0
            model["force_v"][:] = 0.0
        boxes.append({"model": model, "x0": x0, "x1": x1,
                      "has_src": has_src, "has_rec": has_rec})

    ny, nz = int(boxes[0]["model"]["sizes"][1]), int(boxes[0]["model"]["sizes"][2])
    for box in boxes:
        m = box["model"]
        nx = int(m["sizes"][0])
        box["px_first"] = basis_matrix(nx, box["x1"] - box["x0"],
                                       [(j + 0.5) * DX for j in range(6)])
        box["px_last"] = basis_matrix(nx, box["x1"] - box["x0"],
                                      [(nx - 6 + i + 0.5) * DX for i in range(6)])
        box["px_first_d"] = None
        box["px_last_d"] = None

    steps = int(round(args.duration * FS))
    tau = 1.0 / (2.0 * math.pi * FMAX)
    t0 = 4.0 * tau
    source = np.exp(-0.5 * ((np.arange(steps) / FS - t0) / tau) ** 2)
    force_steps = max(4, int(math.ceil(12.0 * tau * FS)))

    cuda = Cuda()
    cuda.check(cuda.cuInit(0), "cuInit")
    dev = ctypes.c_int()
    cuda.check(cuda.cuDeviceGet(ctypes.byref(dev), 0), "cuDeviceGet")
    ctx = ctypes.c_void_p()
    cuda.check(cuda.cuCtxCreate(ctypes.byref(ctx), 0, dev), "cuCtxCreate")
    m_step = load_module(cuda, Path(args.ptx) / "ard_step.ptx")
    m_mb = load_module(cuda, Path(args.ptx) / "ard_multibox.ptx")
    f_step = function(cuda, m_step, "ardStep")
    f_eval = function(cuda, m_mb, "eval6")
    f_res = function(cuda, m_mb, "residual")
    f_proj = function(cuda, m_mb, "project")

    def up(a):
        return as_device(cuda, np.ascontiguousarray(a, dtype=np.float32))

    out = up(np.zeros(steps))
    dummy = up(np.zeros(1))
    py_d = up(basis_matrix(ny, ROOM[1], [(y + 0.5) * DX for y in range(ny)]))
    pz_d = up(basis_matrix(nz, ROOM[2], [(z + 0.5) * DX for z in range(nz)]))
    a6 = up(np.zeros(6 * ny * nz)); b6 = up(np.zeros(6 * ny * nz))
    fa3 = up(np.zeros(3 * ny * nz)); fb3 = up(np.zeros(3 * ny * nz))

    for box in boxes:
        m = box["model"]
        n = m["w2"].size
        box.update({
            "n": n,
            "p": up(np.zeros(n)), "v": up(np.zeros(n)),
            "a": up(m["a"]), "b": up(m["b"]), "d": up(m["d"]),
            "e": up(m["e"]), "fp": up(m["force_p"]), "fv": up(m["force_v"]),
            "psi": up(m["psi_r"]) if box["has_rec"] else up(np.zeros(n)),
        })
        box["px_first_d"] = up(box["px_first"])
        box["px_last_d"] = up(box["px_last"])

    block = 256
    start = time.time()
    for step in range(steps):
        s = float(source[step])
        for box in boxes:
            m = box["model"]
            kargs = [box["p"], box["v"], box["a"], box["b"], box["d"],
                    box["e"], box["fp"], box["fv"], box["psi"],
                    ctypes.c_float(s if box["has_src"] else 0.0),
                    ctypes.c_int(1 if (box["has_src"] and step < force_steps) else 0),
                    ctypes.c_uint64(out.value + step * 4) if box["has_rec"] else dummy,
                    ctypes.c_int(box["n"])]
            n = box["n"]
            launch(cuda, f_step, min((n + block - 1) // block, 1024), block, kargs)

        for i in range(nbox - 1):
            left, right = boxes[i], boxes[i + 1]
            for box, px_d, out6 in ((left, left["px_last_d"], a6),
                                    (right, right["px_first_d"], b6)):
                m = box["model"]
                nx = int(m["sizes"][0])
                kargs = [box["p"], px_d, py_d, pz_d, out6,
                        ctypes.c_int(nx), ctypes.c_int(ny), ctypes.c_int(nz),
                        ctypes.c_int(0), ctypes.c_int(0),
                        ctypes.c_int(ny), ctypes.c_int(nz)]
                launch(cuda, f_eval, 1, block, kargs)
            launch(cuda, f_res, 1, block,
                   [a6, b6, fa3, fb3, ctypes.c_float(C), ctypes.c_float(DX),
                    ctypes.c_int(int(left["model"]["sizes"][0])),
                    ctypes.c_int(ny), ctypes.c_int(nz)])
            for box, f3, px_d, xrow in (
                    (left, fa3, left["px_last_d"], 3),
                    (right, fb3, right["px_first_d"], 0)):
                nx = int(box["model"]["sizes"][0])
                kargs = [f3, px_d, py_d, pz_d, box["v"],
                        ctypes.c_float(1.0 / FS), ctypes.c_int(xrow),
                        ctypes.c_int(nx), ctypes.c_int(ny), ctypes.c_int(nz),
                        ctypes.c_int(0), ctypes.c_int(0),
                        ctypes.c_int(ny), ctypes.c_int(nz)]
                launch(cuda, f_proj, 1, block, kargs)
    cuda.check(cuda.cuCtxSynchronize(), "cuCtxSynchronize")
    elapsed = time.time() - start

    ir = np.zeros(steps, dtype=np.float32)
    cuda.check(cuda.cuMemcpyDtoH(ir.ctypes.data_as(ctypes.c_void_p), out,
                                 steps * 4), "cuMemcpyDtoH")
    print(f"run {elapsed:.2f} s  steps {steps}  boxes {nbox}")
    ir /= max(np.abs(ir).max(), 1e-30)
    result = metrics(ir.astype(np.float64), FS, [250, 500, 1000])
    for freq, value in result.items():
        print(f"  {freq:>4} Hz EDT={value['edt']:.3f} "
              f"T30={value['t30']:.3f}")
    wavfile.write(args.out, int(FS), ir)
    play = resample_poly(ir, 48000, int(FS))
    wavfile.write(Path(args.out).with_name(Path(args.out).stem + "-48k.wav"),
                  48000, play.astype(np.float32))
    Path(args.json).write_text(json.dumps({
        "solver": "ard-nbox-cuda", "fs": FS, "steps": steps,
        "splits": SPLITS, "runSeconds": elapsed, "metrics": result}, indent=2),
        encoding="utf-8")
    print("wrote", args.out)


if __name__ == "__main__":
    main()
