#!/usr/bin/env python3
"""Two-box ARD prototype with a pressure-matching interface.

The current cinema is one box, so this is an interface *validation*: split the
box at x=9 m, run both halves, and compare the receiver IR with the single-box
solution.  The interface is a soft pressure constraint; velocity continuity is
not enforced yet (the next step is the 6th-order ARD interface operator).

Run::

    python tools/m0/ard_multibox.py --duration 0.3
"""

from __future__ import annotations

import argparse
import json
import math
import time
from pathlib import Path

import numpy as np
from scipy.fft import dctn, idctn

from ard_room import build, run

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


class Box:
    def __init__(self, model):
        self.model = model
        self.shape = tuple(model["sizes"])
        self.p = np.zeros(model["w2"].size)
        self.v = np.zeros_like(self.p)

    def step(self, s: float) -> None:
        m = self.model
        p_new = m["a"] * self.p + m["b"] * self.v + s * m["force_p"]
        v_new = m["d"] * self.p + m["e"] * self.v + s * m["force_v"]
        self.p, self.v = p_new, v_new

    def grid(self, modes):
        return idctn(modes.reshape(self.shape), type=2, norm="ortho")

    def project(self, grid):
        return dctn(grid, type=2, norm="ortho").ravel()


def interface_residual(ga, gb, c, dx, y0=0, y1=None, z0=0, z1=None):
    """6th-order ghost-cell interface correction for an x split.

    The DCT basis is rigid at the interface, so each box sees a mirrored ghost
    pressure.  Replace those ghosts with the neighbour's real slices and turn
    the Laplacian difference into a thin force layer.  Both grids are aligned
    (same dx, same y/z), so the neighbour's first/last three slices are the
    ghost values.
    """
    nxa = ga.shape[0]
    ny, nz = ga.shape[1], ga.shape[2]
    if y1 is None:
        y1 = ny - 1
    if z1 is None:
        z1 = nz - 1
    mask = np.zeros((ny, nz), dtype=np.float64)
    mask[y0:y1 + 1, z0:z1 + 1] = 1.0
    coef = np.array([2, -27, 270, -490, 270, -27, 2],
                    dtype=np.float64) / 180.0

    def second(values):
        return np.tensordot(coef, np.stack(values), axes=(0, 0)) / (dx * dx)

    fa = np.zeros_like(ga)
    fb = np.zeros_like(gb)

    for i in range(nxa - 3, nxa):
        true = []
        rigid = []
        for k in range(i - 3, i + 4):
            if k <= nxa - 1:
                true.append(ga[k])
                rigid.append(ga[k])
            else:
                true.append(gb[k - nxa])
                rigid.append(ga[2 * nxa - 1 - k])
        fa[i] = c * c * (second(true) - second(rigid)) * mask

    for j in range(3):
        true = []
        rigid = []
        for k in range(j - 3, j + 4):
            if k >= 0:
                true.append(gb[k])
                rigid.append(gb[k])
            else:
                true.append(ga[nxa + k])
                rigid.append(gb[-k - 1])
        fb[j] = c * c * (second(true) - second(rigid)) * mask

    return fa, fb


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--duration", type=float, default=0.3)
    ap.add_argument("--walls", default="run/cinema-m0/ard/wall-alpha.json")
    ap.add_argument("--out", default="run/cinema-m0/ard/multibox.npz")
    ap.add_argument("--partial", action="store_true")
    args = ap.parse_args()

    alpha, bands = load_walls(args.walls)
    zero = np.zeros_like(alpha[0])
    size_a = (SPLIT, ROOM[1], ROOM[2])
    size_b = (ROOM[0] - SPLIT, ROOM[1], ROOM[2])
    src_a = SOURCE
    rec_a = RECEIVER
    src_b = (SOURCE[0] - SPLIT, SOURCE[1], SOURCE[2])
    rec_b = (RECEIVER[0] - SPLIT, RECEIVER[1], RECEIVER[2])

    model_a = build(FMAX, PPW, C, 0.334, FS, size_a, src_a, rec_a,
                    wall_alpha=np.stack([alpha[0], zero, alpha[2],
                                         alpha[3], alpha[4], alpha[5]]),
                    wall_bands=bands)
    model_b = build(FMAX, PPW, C, 0.334, FS, size_b, src_b, rec_b,
                    wall_alpha=np.stack([zero, alpha[1], alpha[2],
                                         alpha[3], alpha[4], alpha[5]]),
                    wall_bands=bands)
    model_a["force_p"][:] = 0.0
    model_a["force_v"][:] = 0.0
    box_a = Box(model_a)
    box_b = Box(model_b)
    ny, nz = int(model_a["sizes"][1]), int(model_a["sizes"][2])
    print("boxes", box_a.shape, box_b.shape, "modes",
          box_a.p.size, box_b.p.size, "dx", model_a["dx"])

    single = build(FMAX, PPW, C, 0.334, FS, ROOM, SOURCE, RECEIVER,
                   wall_alpha=alpha, wall_bands=bands)
    ref = run(single, FS, args.duration, FMAX)

    steps = int(round(args.duration * FS))
    tau = 1.0 / (2.0 * math.pi * FMAX)
    t0 = 4.0 * tau
    dx = model_a["dx"]
    dt = 1.0 / FS
    out = np.zeros(steps)
    start = time.time()
    for i in range(steps):
        s = math.exp(-0.5 * ((i * dt - t0) / tau) ** 2)
        box_a.step(0.0)
        box_b.step(s)
        ga = box_a.grid(box_a.p)
        gb = box_b.grid(box_b.p)
        y1 = (ny // 2 - 1) if args.partial else ny - 1
        fa, fb = interface_residual(ga, gb, C, dx, 0, y1, 0, nz - 1)
        box_a.v += dt * box_a.project(fa)
        box_b.v += dt * box_b.project(fb)
        out[i] = float(np.dot(box_a.p, model_a["psi_r"]))
        if not np.isfinite(out[i]):
            print("NaN at step", i)
            break
    elapsed = time.time() - start
    print(f"run {elapsed:.1f} s  peak {np.abs(out).max():.3e}  "
          f"rms {np.sqrt(np.mean(out ** 2)):.3e}")
    n = min(len(out), len(ref))
    ratio = np.sqrt(np.mean(ref[:n] ** 2) / max(np.mean(out[:n] ** 2), 1e-30))
    print(f"single peak {np.abs(ref).max():.3e}  "
          f"rms ratio multi/single {ratio:.3f}")
    np.savez(args.out, multi=out, single=ref, fs=FS)
    print("wrote", args.out)


if __name__ == "__main__":
    main()

