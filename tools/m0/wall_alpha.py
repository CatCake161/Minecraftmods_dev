#!/usr/bin/env python3
"""Derive six wall absorption curves from the RT voxel grid.

The FDTD bundle stores its 11-band Sabine table in ``materials.json``
(``absorption11``); the ``materials/*.h5`` files are the PFFDTD impedance fit,
not an alpha table, so they cannot be fed into a Sabine modal damping term
directly.  This tool samples the six room planes of ``rt-input.bin`` and
area-weights the material alphas.  It writes a small JSON consumed by
``ard_room.py --walls``.
"""

from __future__ import annotations

import argparse
import json
import struct
from collections import Counter
from pathlib import Path

import numpy as np

BASE = Path("run/cinema-m0/room-20261203-165229")


def load_grid(path: Path):
    with path.open("rb") as f:
        magic = struct.unpack(">i", f.read(4))[0]
        if magic != 0x52543131:
            raise ValueError("not an RT input dump")
        sx, sy, sz = struct.unpack(">3i", f.read(12))
        ox, oy, oz = struct.unpack(">3f", f.read(12))
        count = struct.unpack(">i", f.read(4))[0]
        solid = np.frombuffer(f.read(count), dtype=np.uint8).reshape(sz, sy, sx)
        for _ in range(3):
            n = struct.unpack(">i", f.read(4))[0]
            f.read(4 * n)
        n = struct.unpack(">i", f.read(4))[0]
        mid = np.frombuffer(f.read(4 * n), dtype=np.int32).reshape(sz, sy, sx)
    return solid, mid >> 24, (ox, oy, oz), (sx, sy, sz)


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--rt", default="run/cinema-ir/debug/latest/rt-input.bin")
    ap.add_argument("--materials",
                    default=str(BASE / "pffdtd" / "materials.json"))
    ap.add_argument("--out", default="run/cinema-m0/ard/wall-alpha.json")
    args = ap.parse_args()

    solid, material, origin, _ = load_grid(Path(args.rt))
    meta = json.loads(Path(args.materials).read_text(encoding="utf-8"))
    bands = [float(v) for v in meta["frequenciesHz"]]
    alpha = {name: np.asarray(values["absorption11"], dtype=np.float64)
             for name, values in meta["materials"].items()}
    names = list(alpha)
    print("bands", bands)

    room_min = (129.0, -56.0, 85.0)
    room_max = (144.0, -50.0, 93.0)
    xr, yr, zr = [(int(round(room_min[i] - origin[i])),
                   int(round(room_max[i] - origin[i]))) for i in range(3)]

    def layers(axis, low):
        if axis == 0:
            for x in ((xr[0], xr[0] - 1) if low else (xr[1], xr[1] + 1)):
                yield [(x, y, z) for y in range(yr[0], yr[1] + 1)
                       for z in range(zr[0], zr[1] + 1)]
        elif axis == 1:
            for y in ((yr[0], yr[0] - 1) if low else (yr[1], yr[1] + 1)):
                yield [(x, y, z) for x in range(xr[0], xr[1] + 1)
                       for z in range(zr[0], zr[1] + 1)]
        else:
            for z in ((zr[0], zr[0] - 1) if low else (zr[1], zr[1] + 1)):
                yield [(x, y, z) for x in range(xr[0], xr[1] + 1)
                       for y in range(yr[0], yr[1] + 1)]

    walls = []
    labels = ["-x", "+x", "-y", "+y", "-z", "+z"]
    for wall, (axis, low) in enumerate(
            [(0, True), (0, False), (1, True), (1, False), (2, True), (2, False)]):
        best = Counter()
        for cells in layers(axis, low):
            counts = Counter()
            for x, y, z in cells:
                if 0 <= x < solid.shape[2] and 0 <= y < solid.shape[1] \
                        and 0 <= z < solid.shape[0] and solid[z, y, x]:
                    counts[names[int(material[z, y, x])]] += 1
            if sum(counts.values()) > sum(best.values()):
                best = counts
        total = sum(best.values())
        curve = np.zeros(len(bands))
        for name, count in best.items():
            curve += alpha[name] * count / max(total, 1)
        walls.append(curve.tolist())
        print(f"{labels[wall]:>3} solid={total:4d} {dict(best)}")
        print("    alpha", np.round(curve, 3).tolist())

    out = Path(args.out)
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps({"bandsHz": bands, "walls": walls,
                               "labels": labels}, indent=2), encoding="utf-8")
    print("wrote", out)


if __name__ == "__main__":
    main()
