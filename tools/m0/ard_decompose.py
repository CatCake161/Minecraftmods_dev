#!/usr/bin/env python3
"""Automatic rectangular decomposition of the room air region.

Greedy maximal-rectangle cover: from each remaining cell try all six axis
orders, grow the largest all-air box, add it, repeat.  Prints the boxes and
the shared faces (the ARD partition, not the solver).
"""

from __future__ import annotations

import argparse
import struct
from collections import defaultdict
from itertools import permutations, product

import numpy as np

AXES = (0, 1, 2)


def load_rt(path: str):
    with open(path, "rb") as f:
        magic = struct.unpack(">i", f.read(4))[0]
        if magic != 0x52543131:
            raise ValueError("not an RT input dump")
        sx, sy, sz = struct.unpack(">3i", f.read(12))
        ox, oy, oz = struct.unpack(">3f", f.read(12))
        n = struct.unpack(">i", f.read(4))[0]
        solid = np.frombuffer(f.read(n), dtype=np.uint8).reshape(sz, sy, sx)
    return solid, (ox, oy, oz)


def grow_box(seed, remaining, order):
    lo = list(seed)
    hi = list(seed)
    for axis in order:
        other = [a for a in AXES if a != axis]
        while True:
            plane = hi[axis] + 1
            ok = True
            for u in range(lo[other[0]], hi[other[0]] + 1):
                for v in range(lo[other[1]], hi[other[1]] + 1):
                    cell = [0, 0, 0]
                    cell[axis] = plane
                    cell[other[0]] = u
                    cell[other[1]] = v
                    if tuple(cell) not in remaining:
                        ok = False
                        break
                if not ok:
                    break
            if ok:
                hi[axis] = plane
            else:
                break
        while True:
            plane = lo[axis] - 1
            ok = True
            for u in range(lo[other[0]], hi[other[0]] + 1):
                for v in range(lo[other[1]], hi[other[1]] + 1):
                    cell = [0, 0, 0]
                    cell[axis] = plane
                    cell[other[0]] = u
                    cell[other[1]] = v
                    if tuple(cell) not in remaining:
                        ok = False
                        break
                if not ok:
                    break
            if ok:
                lo[axis] = plane
            else:
                break
    volume = (hi[0] - lo[0] + 1) * (hi[1] - lo[1] + 1) * (hi[2] - lo[2] + 1)
    return tuple(lo + hi), volume


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--rt", default="run/cinema-ir/debug/latest/rt-input.bin")
    ap.add_argument("--out", default="run/cinema-m0/ard/boxes.json")
    args = ap.parse_args()

    solid, (ox, oy, oz) = load_rt(args.rt)
    x0, x1 = 8, 23
    y0, y1 = 8, 14
    z0, z1 = 8, 16
    remaining = {(x, y, z) for z in range(z0, z1 + 1)
                 for y in range(y0, y1 + 1)
                 for x in range(x0, x1 + 1)
                 if not solid[z, y, x]}
    print("air cells", len(remaining))

    boxes = []
    while remaining:
        best = None
        for seed in list(remaining)[:64]:
            for order in permutations(AXES):
                box, volume = grow_box(seed, remaining, order)
                if best is None or volume > best[1]:
                    best = (box, volume)
        (x, y, z, xa, ya, za), _ = best
        cells = {(xx, yy, zz) for zz in range(z, za + 1)
                 for yy in range(y, ya + 1) for xx in range(x, xa + 1)}
        boxes.append((x, xa, y, ya, z, za))
        remaining -= cells

    print("boxes", len(boxes))
    for i, (x, xa, y, ya, z, za) in enumerate(boxes):
        size = ((xa - x + 1) * 0.75, (ya - y + 1) * 0.75, (za - z + 1) * 0.75)
        print(f"  box {i:2d}: cells x{x}..{xa} y{y}..{ya} z{z}..{za} "
              f"size {size[0]:.2f}x{size[1]:.2f}x{size[2]:.2f} m "
              f"vol {size[0]*size[1]*size[2]:.1f} m3")

    faces = defaultdict(int)
    interfaces = []
    for i, a in enumerate(boxes):
        ax0, ax1, ay0, ay1, az0, az1 = a
        for j, b in enumerate(boxes):
            if j <= i:
                continue
            bx0, bx1, by0, by1, bz0, bz1 = b
            if ax1 + 1 == bx0 or bx1 + 1 == ax0:
                ly = max(0, min(ay1, by1) - max(ay0, by0) + 1)
                lz = max(0, min(az1, bz1) - max(az0, bz0) + 1)
                if ly and lz:
                    faces["x"] += 1
                    interfaces.append({"a": i, "b": j, "axis": "x",
                                       "r0": max(ay0, by0), "r1": min(ay1, by1),
                                       "s0": max(az0, bz0), "s1": min(az1, bz1)})
            if ay1 + 1 == by0 or by1 + 1 == ay0:
                lx = max(0, min(ax1, bx1) - max(ax0, bx0) + 1)
                lz = max(0, min(az1, bz1) - max(az0, bz0) + 1)
                if lx and lz:
                    faces["y"] += 1
                    interfaces.append({"a": i, "b": j, "axis": "y",
                                       "r0": max(ax0, bx0), "r1": min(ax1, bx1),
                                       "s0": max(az0, bz0), "s1": min(az1, bz1)})
            if az1 + 1 == bz0 or bz1 + 1 == az0:
                lx = max(0, min(ax1, bx1) - max(ax0, bx0) + 1)
                ly = max(0, min(ay1, by1) - max(ay0, by0) + 1)
                if lx and ly:
                    faces["z"] += 1
                    interfaces.append({"a": i, "b": j, "axis": "z",
                                       "r0": max(ax0, bx0), "r1": min(ax1, bx1),
                                       "s0": max(ay0, by0), "s1": min(ay1, by1)})
    print("interfaces", sum(faces.values()), dict(faces))
    from pathlib import Path
    import json
    out = Path(args.out)
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps({
        "originCell": [x0, y0, z0], "cellM": 0.75,
        "boxes": [{"x0": b[0], "x1": b[1], "y0": b[2], "y1": b[3],
                   "z0": b[4], "z1": b[5]} for b in boxes],
        "interfaces": interfaces}, indent=2), encoding="utf-8")
    print("wrote", out)


if __name__ == "__main__":
    main()
