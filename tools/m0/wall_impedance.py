#!/usr/bin/env python3
"""Build the six-wall impedance model from the RT grid and PFFDTD H5 fits.

Each H5 ``DEF`` is an 11-branch normalised admittance:
    Z_b(jw) = jw D + E + F/(jw)
    Y(jw)   = sum_b 1 / Z_b(jw)
The six walls keep the area fraction of each material; the ARD evaluates the
complex wall admittance at every modal frequency.

Run inside the PFFDTD conda env (needs h5py)::

    conda run -n pffdtd python tools/m0/wall_impedance.py
"""

from __future__ import annotations

import argparse
import json
import struct
from collections import Counter
from pathlib import Path

import h5py
import numpy as np

BASE = Path("run/cinema-m0/room-20261203-165229")
LABELS = ["-x", "+x", "-y", "+y", "-z", "+z"]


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
    return solid, mid >> 24, (ox, oy, oz)


def read_def(path: Path) -> list[list[float]]:
    with h5py.File(path, "r") as f:
        return np.asarray(f["DEF"][()], dtype=np.float64).tolist()


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--rt", default="run/cinema-ir/debug/latest/rt-input.bin")
    ap.add_argument("--bundle", default=str(BASE))
    ap.add_argument("--materials",
                    default=str(BASE / "pffdtd" / "materials.json"))
    ap.add_argument("--out", default="run/cinema-m0/ard/wall-impedance.json")
    args = ap.parse_args()

    solid, material, origin = load_grid(Path(args.rt))
    meta = json.loads(Path(args.materials).read_text(encoding="utf-8"))
    names = list(meta["materials"])
    bands = [float(v) for v in meta["frequenciesHz"]]

    room_min = (129.0, -56.0, 85.0)
    room_max = (144.0, -50.0, 93.0)
    xr, yr, zr = [(int(round(room_min[i] - origin[i])),
                   int(round(room_max[i] - origin[i]))) for i in range(3)]

    def layer(axis, low):
        if axis == 0:
            xs = (xr[0], xr[0] - 1) if low else (xr[1], xr[1] + 1)
            for x in xs:
                yield [(x, y, z) for y in range(yr[0], yr[1] + 1)
                       for z in range(zr[0], zr[1] + 1)]
        elif axis == 1:
            ys = (yr[0], yr[0] - 1) if low else (yr[1], yr[1] + 1)
            for y in ys:
                yield [(x, y, z) for x in range(xr[0], xr[1] + 1)
                       for z in range(zr[0], zr[1] + 1)]
        else:
            zs = (zr[0], zr[0] - 1) if low else (zr[1], zr[1] + 1)
            for z in zs:
                yield [(x, y, z) for x in range(xr[0], xr[1] + 1)
                       for y in range(yr[0], yr[1] + 1)]

    walls = {}
    needed = set()
    for index, (axis, low) in enumerate(
            [(0, True), (0, False), (1, True), (1, False), (2, True), (2, False)]):
        best = Counter()
        for cells in layer(axis, low):
            counts = Counter()
            for x, y, z in cells:
                if 0 <= x < solid.shape[2] and 0 <= y < solid.shape[1] \
                        and 0 <= z < solid.shape[0] and solid[z, y, x]:
                    counts[names[int(material[z, y, x])]] += 1
            if sum(counts.values()) > sum(best.values()):
                best = counts
        total = sum(best.values())
        fractions = {name: count / total for name, count in best.items()}
        walls[LABELS[index]] = fractions
        needed.update(fractions)
        print(LABELS[index], {k: round(v, 3) for k, v in fractions.items()})

    defs = {}
    folder = Path(args.bundle) / "materials"
    for name in sorted(needed):
        path = folder / f"{name}.h5"
        if not path.is_file():
            raise SystemExit(f"missing {path}; fit it first")
        defs[name] = read_def(path)
        print("DEF", name, len(defs[name]))

    out = Path(args.out)
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps({"bandsHz": bands, "walls": walls,
                               "defs": defs}, indent=2), encoding="utf-8")
    print("wrote", out)


if __name__ == "__main__":
    main()
