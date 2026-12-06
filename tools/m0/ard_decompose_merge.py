#!/usr/bin/env python3
"""Greedy rectangular decomposition with a minimum box size (merge factor).

``--merge 2`` groups 2x2x2 fine cells into one coarse cell; a coarse cell is
kept only when all eight fine cells are air.  Every emitted box is therefore at
least 1.5 m (6 cells at dx=0.25), which the 6th-order interface needs.

Output is in fine cell coordinates, so the solver host is unchanged.
"""

from __future__ import annotations

import argparse
import json
import struct
from collections import defaultdict
from itertools import permutations

import numpy as np

AXES = (0, 1, 2)


def load_rt(path):
    with open(path, "rb") as f:
        magic = struct.unpack(">i", f.read(4))[0]
        if magic != 0x52543131:
            raise ValueError("not an RT dump")
        sx, sy, sz = struct.unpack(">3i", f.read(12))
        ox, oy, oz = struct.unpack(">3f", f.read(12))
        n = struct.unpack(">i", f.read(4))[0]
        solid = np.frombuffer(f.read(n), dtype=np.uint8).reshape(sz, sy, sx)
    return solid, (ox, oy, oz)


def grow_box(seed, remaining, order):
    lo = list(seed); hi = list(seed)
    for axis in order:
        other = [a for a in AXES if a != axis]
        grow_guard = 0
        while True:
            grow_guard += 1
            if grow_guard > 200:
                print("GROW GUARD", seed, order, axis)
                break
            plane = hi[axis] + 1
            ok = all(tuple(
                (plane if a == axis else (u if a == other[0] else v))
                for a in AXES) in remaining
                for u in range(lo[other[0]], hi[other[0]] + 1)
                for v in range(lo[other[1]], hi[other[1]] + 1))
            if ok: hi[axis] = plane
            else: break
        while True:
            plane = lo[axis] - 1
            ok = all(tuple(
                (plane if a == axis else (u if a == other[0] else v))
                for a in AXES) in remaining
                for u in range(lo[other[0]], hi[other[0]] + 1)
                for v in range(lo[other[1]], hi[other[1]] + 1))
            if ok: lo[axis] = plane
            else: break
    vol = ((hi[0]-lo[0]+1)*(hi[1]-lo[1]+1)*(hi[2]-lo[2]+1))
    return tuple(lo + hi), vol


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--rt", default="run/cinema-ir/debug/latest/rt-input.bin")
    ap.add_argument("--merge", type=int, default=2)
    ap.add_argument("--out", default="run/cinema-m0/ard/boxes-merged.json")
    args = ap.parse_args()

    solid, origin = load_rt(args.rt)
    f = args.merge
    x0, y0, z0 = 8, 8, 8
    nx, ny, nz = 16, 7, 9
    cx1, cy1, cz1 = (nx + f - 1)//f - 1, (ny + f - 1)//f - 1, (nz + f - 1)//f - 1
    remaining = {(cx, cy, cz) for cz in range(cz1 + 1)
                 for cy in range(cy1 + 1) for cx in range(cx1 + 1)
                 if all(not solid[z0 + f * cz + dz, y0 + f * cy + dy,
                                 x0 + f * cx + dx]
                        for dz in range(f) for dy in range(f) for dx in range(f)
                        if z0 + f * cz + dz <= z0 + nz - 1
                        and y0 + f * cy + dy <= y0 + ny - 1
                        and x0 + f * cx + dx <= x0 + nx - 1)}
    print("merge", f, "coarse cells", len(remaining))

    boxes = []
    guard = 0
    while remaining:
        guard += 1
        if guard > 500:
            print("LOOP GUARD remaining", len(remaining))
            break
        best = None
        for seed in list(remaining)[:64]:
            for order in permutations(AXES):
                box, vol = grow_box(seed, remaining, order)
                if best is None or vol > best[1]:
                    best = (box, vol)
        lx, ly, lz, hx, hy, hz = best[0]
        boxes.append((lx, hx, ly, hy, lz, hz))
        remaining -= {(x, y, z) for x in range(lx, hx + 1)
                      for y in range(ly, hy + 1) for z in range(lz, hz + 1)}

    xmax, ymax, zmax = x0 + nx - 1, y0 + ny - 1, z0 + nz - 1
    fine = [(x0 + f * a, min(x0 + f * b + f - 1, xmax),
             y0 + f * c, min(y0 + f * d + f - 1, ymax),
             z0 + f * e, min(z0 + f * g + f - 1, zmax))
            for a, b, c, d, e, g in boxes]
    print("boxes", len(fine))
    for i, (a, b, c, d, e, g) in enumerate(fine):
        size = ((b-a+1)*0.75, (d-c+1)*0.75, (g-e+1)*0.75)
        print(f"  box {i:2d}: cells x{a}..{b} y{c}..{d} z{e}..{g} "
              f"size {size[0]:.2f}x{size[1]:.2f}x{size[2]:.2f} m")

    interfaces = []
    for i, a in enumerate(boxes):
        ax0, ax1, ay0, ay1, az0, az1 = a
        for j, b in enumerate(boxes):
            if j <= i:
                continue
            bx0, bx1, by0, by1, bz0, bz1 = b
            for axis, cond, r_lo, r_hi, s_lo, s_hi in (
                    ("x", ax1 + 1 == bx0 or bx1 + 1 == ax0,
                     max(ay0, by0), min(ay1, by1), max(az0, bz0), min(az1, bz1)),
                    ("y", ay1 + 1 == by0 or by1 + 1 == ay0,
                     max(ax0, bx0), min(ax1, bx1), max(az0, bz0), min(az1, bz1)),
                    ("z", az1 + 1 == bz0 or bz1 + 1 == az0,
                     max(ax0, bx0), min(ax1, bx1), max(ay0, by0), min(ay1, by1))):
                if not (cond and r_hi >= r_lo and s_hi >= s_lo):
                    continue
                if axis == "x":
                    rbase, sbase, rmax, smax = y0, z0, ymax, zmax
                elif axis == "y":
                    rbase, sbase, rmax, smax = x0, z0, xmax, zmax
                else:
                    rbase, sbase, rmax, smax = x0, y0, xmax, ymax
                interfaces.append({"a": i, "b": j, "axis": axis,
                                   "r0": rbase + f * r_lo,
                                   "r1": min(rbase + f * r_hi + f - 1, rmax),
                                   "s0": sbase + f * s_lo,
                                   "s1": min(sbase + f * s_hi + f - 1, smax)})
    print("interfaces", len(interfaces),
          {k: sum(1 for i in interfaces if i["axis"] == k)
           for k in ("x", "y", "z")})
    out = args.out
    import pathlib
    pathlib.Path(out).parent.mkdir(parents=True, exist_ok=True)
    pathlib.Path(out).write_text(json.dumps({
        "originCell": [x0, y0, z0], "cellM": 0.75,
        "boxes": [{"x0": a, "x1": b, "y0": c, "y1": d, "z0": e, "z1": g}
                  for a, b, c, d, e, g in fine],
        "interfaces": interfaces}, indent=2), encoding="utf-8")
    print("wrote", out)


if __name__ == "__main__":
    main()
