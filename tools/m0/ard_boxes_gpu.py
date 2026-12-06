#!/usr/bin/env python3
"""Full automatic N-box ARD on the 30-box decomposition (GPU).

Loads ``run/cinema-m0/ard/boxes.json`` (30 boxes, 59 interfaces), builds one
modal box per rectangle, and couples every interface on its axis (x/y/z) with
the 6th-order ghost-cell residual.  Source/receiver live in the box that
contains them.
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
import ard_room_gpu as argpu
from ard_room_gpu import Cuda, as_device, launch

C = 343.0
FMAX = 500.0
FS = 4000.0
DX = 0.25
PPW = C / (FMAX * DX)
ROOM_ORIGIN = (8, 8, 8)
CELL = 0.75
ROOM = (12.0, 5.25, 6.75)
SOURCE = (11.3325, 1.73, 0.54)
RECEIVER = (6.375, 1.8, 3.375)
AX = {"x": 0, "y": 1, "z": 2}


def load_walls(path: str):
    data = json.loads(Path(path).read_text(encoding="utf-8"))
    return (np.asarray(data["walls"], dtype=np.float64),
            np.asarray(data["bandsHz"], dtype=np.float64))


def basis_matrix(n: int, length: float, xs) -> np.ndarray:
    xs = np.asarray(xs, dtype=np.float64)
    k = np.arange(n, dtype=np.float64)
    values = np.sqrt(2.0 / n) * np.cos(np.pi * np.outer(xs, k) / length)
    values[:, 0] = 1.0 / np.sqrt(n)
    return values.astype(np.float32)


def load_module(cuda: Cuda, path: Path):
    module = ctypes.c_void_p()
    image = path.read_bytes() + b"\0"
    cuda.check(cuda.cuModuleLoadData(ctypes.byref(module), image), "module")
    return module


def function(cuda: Cuda, module, name: str):
    fn = ctypes.c_void_p()
    cuda.check(cuda.cuModuleGetFunction(ctypes.byref(fn), module,
                                        name.encode()), "func")
    return fn


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--duration", type=float, default=1.5)
    ap.add_argument("--boxes", default="run/cinema-m0/ard/boxes.json")
    ap.add_argument("--walls", default="run/cinema-m0/ard/wall-alpha.json")
    ap.add_argument("--ptx", default="docs/examples/cuda_audio")
    ap.add_argument("--out", default="run/cinema-m0/ard/boxes-gpu.wav")
    ap.add_argument("--json", default="run/cinema-m0/ard/boxes-gpu.json")
    ap.add_argument("--only", default="")
    args = ap.parse_args()

    plan = json.loads(Path(args.boxes).read_text(encoding="utf-8"))
    alpha, bands = load_walls(args.walls)
    zero = np.zeros_like(alpha[0])
    specs = plan["boxes"]
    boxes = []
    for spec in specs:
        x0, x1, y0, y1, z0, z1 = (spec[k] for k in
                                  ("x0", "x1", "y0", "y1", "z0", "z1"))
        origin = ((x0 - ROOM_ORIGIN[0]) * CELL,
                  (y0 - ROOM_ORIGIN[1]) * CELL,
                  (z0 - ROOM_ORIGIN[2]) * CELL)
        size = ((x1 - x0 + 1) * CELL, (y1 - y0 + 1) * CELL,
                (z1 - z0 + 1) * CELL)
        src = tuple(SOURCE[i] - origin[i] for i in range(3))
        rec = tuple(RECEIVER[i] - origin[i] for i in range(3))
        has_src = all(0.0 <= src[i] < size[i] for i in range(3))
        has_rec = all(0.0 <= rec[i] < size[i] for i in range(3))
        faces = [
            alpha[0] if x0 == ROOM_ORIGIN[0] else zero,
            alpha[1] if x1 == ROOM_ORIGIN[0] + 15 else zero,
            alpha[2] if y0 == ROOM_ORIGIN[1] else zero,
            alpha[3] if y1 >= ROOM_ORIGIN[1] + 5 else zero,
            alpha[4] if z0 == ROOM_ORIGIN[2] else zero,
            alpha[5] if z1 >= ROOM_ORIGIN[2] + 7 else zero,
        ]
        model = build(FMAX, PPW, C, 0.334, FS, size, src, rec,
                      dtype=np.float32, wall_alpha=np.stack(faces),
                      wall_bands=bands)
        if not has_src:
            model["force_p"][:] = 0.0
            model["force_v"][:] = 0.0
        boxes.append({"spec": spec, "model": model, "origin": origin,
                      "size": size, "has_src": has_src, "has_rec": has_rec,
                      "x0": x0, "y0": y0, "z0": z0,
                      "x1": x1, "y1": y1, "z1": z1})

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
    fns = {
        "step": function(cuda, m_step, "ardStep"),
        "eval_x": function(cuda, m_mb, "eval6"),
        "eval_y": function(cuda, m_mb, "eval6Y"),
        "eval_z": function(cuda, m_mb, "eval6Z"),
        "res": function(cuda, m_mb, "residual"),
        "proj_x": function(cuda, m_mb, "project"),
        "proj_y": function(cuda, m_mb, "projectY"),
        "proj_z": function(cuda, m_mb, "projectZ"),
    }

    def up(a):
        return as_device(cuda, np.ascontiguousarray(a, dtype=np.float32))

    out = up(np.zeros(steps))
    dummy = up(np.zeros(1))
    for box in boxes:
        m = box["model"]
        n = m["w2"].size
        nx, ny, nz = (int(v) for v in m["sizes"])
        box.update({
            "n": n, "nx": nx, "ny": ny, "nz": nz,
            "p": up(np.zeros(n)), "v": up(np.zeros(n)),
            "a": up(m["a"]), "b": up(m["b"]), "d": up(m["d"]),
            "e": up(m["e"]), "fp": up(m["force_p"]), "fv": up(m["force_v"]),
            "psi": up(m["psi_r"]) if box["has_rec"] else up(np.zeros(n)),
        })
        for axis, length, count in (("x", m["sizes"][0], nx),
                                    ("y", m["sizes"][1], ny),
                                    ("z", m["sizes"][2], nz)):
            box[axis + "_f"] = up(basis_matrix(count, length,
                                               [(i + 0.5) * DX
                                                for i in range(count)]))
            box[axis + "_first"] = up(basis_matrix(
                count, length, [(j + 0.5) * DX for j in range(6)]))
            box[axis + "_last"] = up(basis_matrix(
                count, length, [(count - 6 + i + 0.5) * DX
                                for i in range(6)]))

    max_nx = max(b["nx"] for b in boxes)
    max_ny = max(b["ny"] for b in boxes)
    max_nz = max(b["nz"] for b in boxes)
    for name, value in (("eval_y", 48 * max_nx * max_nz),
                        ("eval_z", 48 * max_nx * max_ny)):
        cuda.check(cuda.cuFuncSetAttribute(fns[name], 8, value),
                   "cuFuncSetAttribute " + name)

    # build interface schedules
    schedules = []
    max1 = max2 = 1
    for item in plan["interfaces"]:
        axis = item["axis"]
        if args.only and axis != args.only:
            continue
        i, j = item["a"], item["b"]
        a, b = boxes[i], boxes[j]
        ai = AX[axis]
        key = ("x1", "y1", "z1")[ai]
        key0 = ("x0", "y0", "z0")[ai]
        lo, hi = (a, b) if a[key] + 1 == b[key0] else (b, a)
        r0, r1, s0, s1 = item["r0"], item["r1"], item["s0"], item["s1"]
        if axis == "x":
            r_axis, s_axis = 1, 2
        elif axis == "y":
            r_axis, s_axis = 0, 2
        else:
            r_axis, s_axis = 0, 1
        lo_r = (r0 - (lo["x0"], lo["y0"], lo["z0"])[r_axis]) * 3
        hi_r = (r0 - (hi["x0"], hi["y0"], hi["z0"])[r_axis]) * 3
        lo_s = (s0 - (lo["x0"], lo["y0"], lo["z0"])[s_axis]) * 3
        hi_s = (s0 - (hi["x0"], hi["y0"], hi["z0"])[s_axis]) * 3
        nr = (r1 - r0 + 1) * 3
        ns = (s1 - s0 + 1) * 3
        if axis == "x":
            lo_rng, hi_rng = (lo_r, hi_r), (lo_s, hi_s)
        else:
            lo_rng, hi_rng = (lo_r, hi_r), (lo_s, hi_s)
        max1, max2 = max(max1, nr * ns), max(max2, nr * ns)
        for b, rr, ss in ((lo, lo_r, lo_s), (hi, hi_r, hi_s)):
            lim_r = b["ny" if r_axis == 1 else "nx"]
            lim_s = b["nz" if s_axis == 2 else ("ny" if s_axis == 1 else "nx")]
            if rr < 0 or ss < 0 or rr + nr > lim_r or ss + ns > lim_s:
                print("BAD", item, "box", b["spec"], "axis", axis,
                      "r", rr, nr, lim_r, "s", ss, ns, lim_s)
                raise SystemExit(1)
        schedules.append({"axis": axis, "lo": lo, "hi": hi,
                          "lo_r": lo_r, "hi_r": hi_r,
                          "lo_s": lo_s, "hi_s": hi_s,
                          "nr": nr, "ns": ns})

    a6 = up(np.zeros(6 * max1))
    b6 = up(np.zeros(6 * max1))
    fa3 = up(np.zeros(3 * max1))
    fb3 = up(np.zeros(3 * max1))
    block = 256

    start = time.time()
    for step in range(steps):
        s = float(source[step])
        for box in boxes:
            n = box["n"]
            kargs = [box["p"], box["v"], box["a"], box["b"], box["d"],
                     box["e"], box["fp"], box["fv"], box["psi"],
                     ctypes.c_float(s if box["has_src"] else 0.0),
                     ctypes.c_int(1 if (box["has_src"] and step < force_steps)
                                  else 0),
                     ctypes.c_uint64(out.value + step * 4)
                     if box["has_rec"] else dummy,
                     ctypes.c_int(n)]
            launch(cuda, fns["step"], min((n + block - 1) // block, 1024),
                   block, kargs)

        for sch in schedules:
            axis = sch["axis"]
            lo, hi = sch["lo"], sch["hi"]
            nr, ns = sch["nr"], sch["ns"]
            for box, r0, s0, p6, out6 in (
                    (lo, sch["lo_r"], sch["lo_s"], box_key(lo, axis, True), a6),
                    (hi, sch["hi_r"], sch["hi_s"], box_key(hi, axis, False), b6)):
                nx, ny, nz = box["nx"], box["ny"], box["nz"]
                argpu.STAGE = f"eval_{axis}_{'lo' if out6 is a6 else 'hi'}_nx{nx}_nr{nr}_ns{ns}"
                if axis == "x":
                    kargs = [box["p"], p6, box["y_f"], box["z_f"], out6,
                             ctypes.c_int(nx), ctypes.c_int(ny),
                             ctypes.c_int(nz), ctypes.c_int(r0),
                             ctypes.c_int(s0), ctypes.c_int(nr),
                             ctypes.c_int(ns)]
                    launch(cuda, fns["eval_x"], 1, block, kargs)
                elif axis == "y":
                    kargs = [box["p"], p6, box["x_f"], box["z_f"], out6,
                             ctypes.c_int(nx), ctypes.c_int(ny),
                             ctypes.c_int(nz), ctypes.c_int(r0),
                             ctypes.c_int(s0), ctypes.c_int(nr),
                             ctypes.c_int(ns)]
                    launch(cuda, fns["eval_y"], 1, block, kargs,
                           shared=8 * 6 * nx * nz)
                else:
                    kargs = [box["p"], p6, box["x_f"], box["y_f"], out6,
                             ctypes.c_int(nx), ctypes.c_int(ny),
                             ctypes.c_int(nz), ctypes.c_int(r0),
                             ctypes.c_int(s0), ctypes.c_int(nr),
                             ctypes.c_int(ns)]
                    launch(cuda, fns["eval_z"], 1, block, kargs,
                           shared=8 * 6 * nx * ny)
            argpu.STAGE = f"res_{axis}_nr{nr}_ns{ns}"
            launch(cuda, fns["res"], 1, block,
                   [a6, b6, fa3, fb3, ctypes.c_float(C),
                    ctypes.c_float(DX), ctypes.c_int(6),
                    ctypes.c_int(nr), ctypes.c_int(ns)])
            for box, f3, p6, xrow, r0, s0 in (
                    (lo, fa3, box_key(lo, axis, True), 3,
                     sch["lo_r"], sch["lo_s"]),
                    (hi, fb3, box_key(hi, axis, False), 0,
                     sch["hi_r"], sch["hi_s"])):
                nx, ny, nz = box["nx"], box["ny"], box["nz"]
                dt = ctypes.c_float(1.0 / FS)
                argpu.STAGE = f"proj_{axis}_{'lo' if f3 is fa3 else 'hi'}_nx{nx}_nr{nr}_ns{ns}"
                if axis == "x":
                    kargs = [f3, p6, box["y_f"], box["z_f"], box["v"], dt,
                             ctypes.c_int(xrow), ctypes.c_int(nx),
                             ctypes.c_int(ny), ctypes.c_int(nz),
                             ctypes.c_int(r0), ctypes.c_int(s0),
                             ctypes.c_int(nr), ctypes.c_int(ns)]
                    launch(cuda, fns["proj_x"], 1, block, kargs)
                elif axis == "y":
                    kargs = [f3, p6, box["x_f"], box["z_f"], box["v"], dt,
                             ctypes.c_int(xrow), ctypes.c_int(nx),
                             ctypes.c_int(ny), ctypes.c_int(nz),
                             ctypes.c_int(r0), ctypes.c_int(s0),
                             ctypes.c_int(nr), ctypes.c_int(ns)]
                    launch(cuda, fns["proj_y"], 1, block, kargs)
                else:
                    kargs = [f3, p6, box["x_f"], box["y_f"], box["v"], dt,
                             ctypes.c_int(xrow), ctypes.c_int(nx),
                             ctypes.c_int(ny), ctypes.c_int(nz),
                             ctypes.c_int(r0), ctypes.c_int(s0),
                             ctypes.c_int(nr), ctypes.c_int(ns)]
                    launch(cuda, fns["proj_z"], 1, block, kargs)
    cuda.check(cuda.cuCtxSynchronize(), "sync")
    elapsed = time.time() - start

    ir = np.zeros(steps, dtype=np.float32)
    cuda.check(cuda.cuMemcpyDtoH(ir.ctypes.data_as(ctypes.c_void_p), out,
                                 steps * 4), "copy")
    print(f"run {elapsed:.2f} s  boxes {len(boxes)} "
          f"interfaces {len(schedules)} steps {steps}")
    print("ir finite", bool(np.isfinite(ir).all()), "max", float(np.abs(ir).max()))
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
        "boxes": len(boxes), "interfaces": len(schedules),
        "runSeconds": elapsed, "metrics": result}, indent=2), encoding="utf-8")
    print("wrote", args.out)


def box_key(box, axis, lower):
    return box[axis + ("_last" if lower else "_first")]


if __name__ == "__main__":
    main()
