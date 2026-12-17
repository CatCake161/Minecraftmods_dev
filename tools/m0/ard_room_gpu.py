#!/usr/bin/env python3
"""GPU version of the single-box ARD reference IR (CUDA driver API).

Same modal model as ``ard_room.py``; the per-step update runs in one CUDA
kernel (``ard_step.cu``).  This is an offline validation tool, not the mod's
JNA solver, so it calls the driver directly through ctypes and keeps the
kernel/PTX reusable for a later JNA port.

Build the kernel first::

    nvcc -ptx -arch=compute_75 -o docs/examples/cuda_audio/ard_step.ptx \
        docs/examples/cuda_audio/ard_step.cu

Usage::

    python tools/m0/ard_room_gpu.py --fmax 4000 --duration 1.5 \
        --out run/cinema-m0/ard/ard-4k-gpu.wav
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

from ard_room import RECEIVER, ROOM, SOURCE, build, metrics

CUdeviceptr = ctypes.c_uint64


class Cuda:
    def __init__(self) -> None:
        try:
            self.driver = ctypes.WinDLL("nvcuda.dll")
        except OSError:
            self.driver = ctypes.CDLL("libcuda.so.1")
        self._bind()

    def _fn(self, name: str, args, restype=ctypes.c_int):
        fn = getattr(self.driver, name, None)
        if fn is None:
            raise RuntimeError(f"missing CUDA symbol {name}")
        fn.argtypes = args
        fn.restype = restype
        return fn

    def _bind(self) -> None:
        p = ctypes.c_void_p
        self.cuInit = self._fn("cuInit", [ctypes.c_uint])
        self.cuDeviceGet = self._fn("cuDeviceGet",
                                    [ctypes.POINTER(ctypes.c_int), ctypes.c_int])
        self.cuCtxCreate = self._fn(
            "cuCtxCreate_v2", [ctypes.POINTER(p), ctypes.c_uint, ctypes.c_int])
        self.cuCtxDestroy = self._fn("cuCtxDestroy_v2", [p])
        self.cuModuleLoadData = self._fn(
            "cuModuleLoadData", [ctypes.POINTER(p), ctypes.c_char_p])
        self.cuModuleGetFunction = self._fn(
            "cuModuleGetFunction", [ctypes.POINTER(p), p, ctypes.c_char_p])
        self.cuMemAlloc = self._fn(
            "cuMemAlloc_v2", [ctypes.POINTER(CUdeviceptr), ctypes.c_size_t])
        self.cuMemFree = self._fn("cuMemFree_v2", [CUdeviceptr])
        self.cuMemcpyHtoD = self._fn(
            "cuMemcpyHtoD_v2",
            [CUdeviceptr, ctypes.c_void_p, ctypes.c_size_t])
        self.cuMemcpyDtoH = self._fn(
            "cuMemcpyDtoH_v2",
            [ctypes.c_void_p, CUdeviceptr, ctypes.c_size_t])
        self.cuMemsetD32 = self._fn(
            "cuMemsetD32_v2", [CUdeviceptr, ctypes.c_uint, ctypes.c_size_t])
        self.cuLaunchKernel = self._fn(
            "cuLaunchKernel",
            [p, ctypes.c_uint, ctypes.c_uint, ctypes.c_uint,
             ctypes.c_uint, ctypes.c_uint, ctypes.c_uint, ctypes.c_uint,
             p, ctypes.POINTER(ctypes.c_void_p), ctypes.POINTER(ctypes.c_void_p)])
        self.cuCtxSynchronize = self._fn("cuCtxSynchronize", [])
        self.cuFuncSetAttribute = self._fn(
            "cuFuncSetAttribute", [p, ctypes.c_int, ctypes.c_int])

    @staticmethod
    def check(result: int, what: str) -> None:
        if result != 0:
            raise RuntimeError(f"{what} failed: CUresult={result}")


def as_device(cuda: Cuda, array: np.ndarray) -> CUdeviceptr:
    array = np.ascontiguousarray(array)
    device = CUdeviceptr()
    cuda.check(cuda.cuMemAlloc(ctypes.byref(device), array.nbytes),
               "cuMemAlloc")
    cuda.check(cuda.cuMemcpyHtoD(
        device, array.ctypes.data_as(ctypes.c_void_p), array.nbytes),
        "cuMemcpyHtoD")
    return device


STAGE = ""


def launch(cuda: Cuda, function, grid: int, block: int, args,
           shared: int = 0) -> None:
    holders = []
    pointers = (ctypes.c_void_p * len(args))()
    for index, holder in enumerate(args):
        holders.append(holder)
        pointers[index] = ctypes.cast(ctypes.byref(holder), ctypes.c_void_p)
    cuda.check(cuda.cuLaunchKernel(function, grid, 1, 1, block, 1, 1,
                                   shared, None, pointers, None),
               "cuLaunchKernel " + STAGE)
    del holders


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--fmax", type=float, default=4000.0)
    ap.add_argument("--ppw", type=float, default=2.5)
    ap.add_argument("--duration", type=float, default=1.5)
    ap.add_argument("--c", type=float, default=343.0)
    ap.add_argument("--t60", type=float, default=0.334)
    ap.add_argument("--fs", type=float, default=16000.0)
    ap.add_argument("--ptx", default="docs/examples/cuda_audio/ard_step.ptx")
    ap.add_argument("--out", default="run/cinema-m0/ard/ard-gpu.wav")
    ap.add_argument("--json", default="")
    ap.add_argument("--walls", default="")
    ap.add_argument("--impedance", default="")
    ap.add_argument("--dry-run", action="store_true")
    args = ap.parse_args()

    wall_alpha = None
    wall_bands = None
    if args.walls:
        data = json.loads(Path(args.walls).read_text(encoding="utf-8"))
        wall_alpha = np.asarray(data["walls"], dtype=np.float64)
        wall_bands = np.asarray(data["bandsHz"], dtype=np.float64)

    wall_fractions = None
    wall_defs = None
    if args.impedance:
        data = json.loads(Path(args.impedance).read_text(encoding="utf-8"))
        wall_fractions = data["walls"]
        wall_defs = data["defs"]

    ptx = Path(args.ptx)
    if not ptx.is_file():
        raise SystemExit(
            f"missing {ptx}; build with: nvcc -ptx -arch=compute_75 "
            f"-o {ptx} docs/examples/cuda_audio/ard_step.cu")

    model = build(args.fmax, args.ppw, args.c, args.t60, args.fs,
                  ROOM, SOURCE, RECEIVER, dtype=np.float32,
                  wall_alpha=wall_alpha, wall_bands=wall_bands,
                  wall_fractions=wall_fractions, wall_defs=wall_defs)
    n = int(model["w2"].size)
    steps = int(round(args.duration * args.fs))
    tau = 1.0 / (2.0 * math.pi * args.fmax)
    t0 = 4.0 * tau
    t = np.arange(steps, dtype=np.float64) / args.fs
    source = np.exp(-0.5 * ((t - t0) / tau) ** 2).astype(np.float32)
    force_steps = max(4, int(math.ceil(12.0 * tau * args.fs)))

    print(f"room   : {ROOM} m")
    print(f"fmax   : {args.fmax:.0f} Hz  ppw={args.ppw}  dx={model['dx']:.4f}")
    print(f"modes  : {model['sizes']} = {n:,}")
    print(f"steps  : {steps}  fs={args.fs:.0f}  force<={force_steps}")
    print(f"memory : ~{n * 11 * 4 / 1e6:.0f} MB device")
    if args.dry_run:
        return

    cuda = Cuda()
    cuda.check(cuda.cuInit(0), "cuInit")
    device = ctypes.c_int()
    cuda.check(cuda.cuDeviceGet(ctypes.byref(device), 0), "cuDeviceGet")
    context = ctypes.c_void_p()
    cuda.check(cuda.cuCtxCreate(ctypes.byref(context), 0, device), "cuCtxCreate")

    module = ctypes.c_void_p()
    image = ptx.read_bytes() + b"\0"
    cuda.check(cuda.cuModuleLoadData(ctypes.byref(module), image),
               "cuModuleLoadData")
    function = ctypes.c_void_p()
    cuda.check(cuda.cuModuleGetFunction(ctypes.byref(function), module,
                                        b"ardStep"), "cuModuleGetFunction")

    d_p = as_device(cuda, np.zeros(n, np.float32))
    d_v = as_device(cuda, np.zeros(n, np.float32))
    d_a = as_device(cuda, model["a"])
    d_b = as_device(cuda, model["b"])
    d_d = as_device(cuda, model["d"])
    d_e = as_device(cuda, model["e"])
    d_fp = as_device(cuda, model["force_p"])
    d_fv = as_device(cuda, model["force_v"])
    d_psi = as_device(cuda, model["psi_r"])
    d_out = CUdeviceptr()
    out_bytes = steps * 4
    cuda.check(cuda.cuMemAlloc(ctypes.byref(d_out), out_bytes), "cuMemAlloc")
    cuda.check(cuda.cuMemsetD32(d_out, 0, steps), "cuMemsetD32")

    block = 256
    grid = min((n + block - 1) // block, 1024)
    n_arg = ctypes.c_int(n)
    start = time.time()
    for step in range(steps):
        has_force = 1 if step < force_steps else 0
        kernel_args = [
            d_p, d_v, d_a, d_b, d_d, d_e, d_fp, d_fv, d_psi,
            ctypes.c_float(float(source[step])),
            ctypes.c_int(has_force),
            CUdeviceptr(d_out.value + step * 4),
            n_arg,
        ]
        launch(cuda, function, grid, block, kernel_args)
    cuda.check(cuda.cuCtxSynchronize(), "cuCtxSynchronize")
    elapsed = time.time() - start

    ir = np.zeros(steps, np.float32)
    cuda.check(cuda.cuMemcpyDtoH(
        ir.ctypes.data_as(ctypes.c_void_p), d_out, out_bytes), "cuMemcpyDtoH")
    ir /= max(np.abs(ir).max(), 1e-30)
    peak_ms = int(np.argmax(np.abs(ir))) / args.fs * 1000.0
    print(f"run    : {elapsed:.1f} s  peak={peak_ms:.1f} ms")

    out = Path(args.out)
    out.parent.mkdir(parents=True, exist_ok=True)
    wavfile.write(out, int(args.fs), ir)
    print(f"wrote  : {out}")
    if int(args.fs) != 48000:
        from scipy.signal import resample_poly
        play = resample_poly(ir, 48000, int(args.fs))
        play_out = out.with_name(out.stem + "-48k.wav")
        wavfile.write(play_out, 48000, play.astype(np.float32))
        print(f"wrote  : {play_out}")

    result = {
        "solver": "ard-single-box-cuda",
        "fmax": args.fmax, "ppw": args.ppw, "t60": args.t60,
        "room": ROOM, "source": SOURCE, "receiver": RECEIVER,
        "fs": args.fs, "duration": args.duration, "modes": n,
        "runSeconds": elapsed, "peakMs": peak_ms,
        "metrics": metrics(ir.astype(np.float64), args.fs,
                           [250, 500, 1000, 2000, 4000, 8000]),
    }
    text = json.dumps(result, indent=2)
    if args.json:
        Path(args.json).write_text(text, encoding="utf-8")
        print(f"json   : {args.json}")
    print(text)

    for pointer in (d_p, d_v, d_a, d_b, d_d, d_e, d_fp, d_fv, d_psi, d_out):
        cuda.cuMemFree(pointer)
    cuda.cuCtxDestroy(context)


if __name__ == "__main__":
    main()
