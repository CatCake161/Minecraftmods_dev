#!/usr/bin/env python3
"""Single-box Adaptive Rectangular Decomposition (ARD) reference IR.

This is an *offline validation* solver, not the production R5 path.  It models
the cinema as one rectangular box with rigid walls and one uniform decay time
per run, using the analytic DCT-II modes of Raghuvanshi et al. (IEEE TVCG 2009).
That is enough to answer the current question: is the measured 20-50 ms early
field (14-19 dB below 5-20 ms at 1 kHz) physically possible, or is the engine
missing early energy?

A single box ignores the screen/stage/seat geometry, so it is a *lower bound*
on early reflection density: if the bare box already fills 20-50 ms, the real
room certainly does.

Usage::

    python tools/m0/ard_room.py --fmax 2000 --dry-run
    python tools/m0/ard_room.py --fmax 2000 --duration 1.5 \
        --out run/cinema-m0/ard/ard-2k.wav
"""

from __future__ import annotations

import argparse
import json
import math
import time
from pathlib import Path

import numpy as np
from scipy.io import wavfile
from scipy.signal import butter, sosfiltfilt

# Room and positions in metres, local to the room min corner.  Derived from the
# 2026-12-05 RT dump air region (12.0 x 5.25 x 6.75 m), not the old detected box.
ROOM = (12.0, 5.25, 6.75)
SOURCE = (11.3325, 1.7325, 0.54375)   # FL, 0.5 m from the screen wall
RECEIVER = (6.375, 1.8, 3.375)        # listening seat


def basis_1d(n: int, length: float, x: float) -> np.ndarray:
    k = np.arange(n, dtype=np.float64)
    values = np.sqrt(2.0 / length) * np.cos(math.pi * k * x / length)
    values[0] = 1.0 / math.sqrt(length)
    return values


def modal_grid(size, length, c):
    k = np.arange(size, dtype=np.float64)
    omega = c * math.pi * k / length
    return omega * omega


def wall_integrals(sizes, room):
    """Analytic surface integrals of the volume-normalised box modes.

    Returns the three per-axis integrals; the six walls use
    ix, ix, iy, iy, iz, iz.
    """
    nx, ny, nz = sizes
    lx, ly, lz = room
    kx = np.arange(nx, dtype=np.float64)[:, None, None]
    ky = np.arange(ny, dtype=np.float64)[None, :, None]
    kz = np.arange(nz, dtype=np.float64)[None, None, :]
    nzero = (kx > 0).astype(np.int8) + (ky > 0) + (kz > 0)
    fx = np.where(kx > 0, lx / 2.0, lx)
    fy = np.where(ky > 0, ly / 2.0, ly)
    fz = np.where(kz > 0, lz / 2.0, lz)
    norm = np.power(2.0, nzero)
    return ((norm * fy * fz).ravel(),
            (norm * fx * fz).ravel(),
            (norm * fx * fy).ravel())


def wall_sigma(w2: np.ndarray, sizes, room, c: float,
               wall_alpha: np.ndarray, bands_hz: np.ndarray) -> np.ndarray:
    """Mode-dependent Sabine damping from six wall absorption curves.

    ``sigma_k = c/(8V) * sum_w alpha_w(f_k) * integral_wall psi_k^2 dS``
    with psi normalised so its volume mean square is 1.  This is the Morse
    modal damping with a locally reacting (Sabine) wall model.
    """
    ix, iy, iz = wall_integrals(sizes, room)
    freq = np.sqrt(w2) / (2.0 * math.pi)
    log_f = np.log10(np.maximum(freq, 1.0))
    log_bands = np.log10(np.asarray(bands_hz, dtype=np.float64))
    curves = np.empty((6, w2.size), dtype=np.float64)
    for wall in range(6):
        curves[wall] = np.interp(log_f, log_bands, wall_alpha[wall],
                                 left=wall_alpha[wall][0],
                                 right=wall_alpha[wall][-1])
    volume = room[0] * room[1] * room[2]
    return c / (8.0 * volume) * (
        (curves[0] + curves[1]) * ix + (curves[2] + curves[3]) * iy
        + (curves[4] + curves[5]) * iz)


def wall_impedance(w2: np.ndarray, sizes, room, c: float,
                   fractions: dict, defs: dict):
    """Complex modal perturbation from the PFFDTD 11-branch admittance.

    Each material H5 stores ``DEF`` = [D, E, F] per octave band, with
    ``Z_b(jw) = jw D + E + F/(jw)`` and ``Y = sum_b 1/Z_b``.  The wall is an
    area-weighted parallel mix of materials.  Returns ``(sigma, domega)``.
    """
    ix, iy, iz = wall_integrals(sizes, room)
    omega = np.maximum(np.sqrt(np.maximum(w2, 0.0)), 1e-3)
    size = w2.size
    sigma = np.zeros(size, dtype=np.float64)
    domega = np.zeros(size, dtype=np.float64)
    integrals = [ix, ix, iy, iy, iz, iz]
    for wall, iw in zip(("-x", "+x", "-y", "+y", "-z", "+z"), integrals):
        admittance = np.zeros(size, dtype=np.complex128)
        for name, fraction in fractions.get(wall, {}).items():
            table = np.asarray(defs[name], dtype=np.float64)
            for d, e, f in table:
                branch = 1j * omega * d + e + f / (1j * omega)
                admittance += fraction / branch
        sigma += np.real(admittance) * iw
        domega += -np.imag(admittance) * iw
    volume = room[0] * room[1] * room[2]
    scale = c / (2.0 * volume)
    return sigma * scale, domega * scale


def build(fmax: float, ppw: float, c: float, t60: float, fs: float,
          room, source, receiver, dtype=np.float64,
          wall_alpha: np.ndarray | None = None,
          wall_bands: np.ndarray | None = None,
          wall_fractions: dict | None = None,
          wall_defs: dict | None = None):
    dx = c / (fmax * ppw)
    sizes = [max(2, int(round(length / dx))) for length in room]
    w2 = (np.add.outer(
        np.add.outer(modal_grid(sizes[0], room[0], c),
                     modal_grid(sizes[1], room[1], c)),
        modal_grid(sizes[2], room[2], c))).ravel()

    psi_s = np.multiply.outer(
        np.multiply.outer(basis_1d(sizes[0], room[0], source[0]),
                          basis_1d(sizes[1], room[1], source[1])),
        basis_1d(sizes[2], room[2], source[2])).ravel()
    psi_r = np.multiply.outer(
        np.multiply.outer(basis_1d(sizes[0], room[0], receiver[0]),
                          basis_1d(sizes[1], room[1], receiver[1])),
        basis_1d(sizes[2], room[2], receiver[2])).ravel()

    dt = 1.0 / fs
    if wall_fractions is not None and wall_defs is not None:
        sigma, domega = wall_impedance(w2, sizes, room, c,
                                       wall_fractions, wall_defs)
        omega = np.sqrt(np.maximum(w2, 0.0))
        w2_eff = np.maximum(omega + domega, 1e-3) ** 2
    elif wall_alpha is not None and wall_bands is not None:
        sigma = wall_sigma(w2, sizes, room, c, wall_alpha, wall_bands)
        w2_eff = w2
    else:
        sigma = np.full(w2.shape,
                        math.log(1000.0) / max(t60, 1e-3))
        w2_eff = w2
    active = w2 > (1.02 * sigma) ** 2
    w2a = np.where(active, w2_eff, 1.0)
    wd = np.sqrt(np.maximum(w2a - sigma * sigma, 1e-9))
    e = np.exp(-sigma * dt)
    cos = np.cos(wd * dt)
    sin = np.sin(wd * dt) / wd

    a = e * (cos + sigma * sin)
    b = e * sin
    d = -e * w2a * sin
    e_coef = e * (cos - sigma * sin)
    cp = (1.0 - e * (cos + sigma * sin)) / w2a
    cv = (sigma - e * (sigma * cos + (w2a - sigma * sigma) * sin)) / w2a

    for arr in (a, b, d, e_coef, cp, cv, psi_s, psi_r):
        arr[~active] = 0.0
    a[~active] = 1.0
    e_coef[~active] = 1.0

    return {
        "sizes": sizes, "dx": dx, "w2": w2.astype(dtype), "active": active,
        "a": a.astype(dtype), "b": b.astype(dtype), "d": d.astype(dtype),
        "e": e_coef.astype(dtype),
        "force_p": (cp * psi_s).astype(dtype),
        "force_v": (cv * psi_s).astype(dtype),
        "psi_r": psi_r.astype(dtype), "sigma": sigma,
    }


def run(model, fs: float, duration: float, fmax: float):
    n = int(round(duration * fs))
    tau = 1.0 / (2.0 * math.pi * fmax)
    t0 = 4.0 * tau
    t = np.arange(n, dtype=np.float64) / fs
    source_signal = np.exp(-0.5 * ((t - t0) / tau) ** 2)

    p = np.zeros_like(model["w2"])
    v = np.zeros_like(model["w2"])
    p_new = np.empty_like(p)
    v_new = np.empty_like(v)
    out = np.empty(n, dtype=np.float64)
    tmp = np.empty_like(p)

    for i in range(n):
        s = source_signal[i]
        np.multiply(model["a"], p, out=p_new)
        np.multiply(model["b"], v, out=tmp)
        p_new += tmp
        np.multiply(model["force_p"], s, out=tmp)
        p_new += tmp

        np.multiply(model["d"], p, out=v_new)
        np.multiply(model["e"], v, out=tmp)
        v_new += tmp
        np.multiply(model["force_v"], s, out=tmp)
        v_new += tmp

        p, p_new = p_new, p
        v, v_new = v_new, v
        out[i] = np.dot(p, model["psi_r"])
    return out


def metrics(x: np.ndarray, fs: float, freqs):
    result = {}
    for freq in freqs:
        sos = butter(4, [freq / 2 ** 0.5, min(fs * 0.49, freq * 2 ** 0.5)],
                     btype="bandpass", fs=fs, output="sos")
        y = sosfiltfilt(sos, x)

        def decay(a_db, b_db):
            energy = y * y
            edc = np.cumsum(energy[::-1])[::-1]
            db = 10 * np.log10(np.maximum(edc, 1e-30) / max(edc[0], 1e-30))
            idx = np.where((db <= a_db) & (db >= b_db))[0]
            if len(idx) < 20:
                return float("nan")
            slope = np.polyfit(idx / fs, db[idx], 1)[0]
            return -60.0 / slope if slope < 0 else float("nan")

        def rms(a_s, b_s):
            s = y[int(a_s * fs):int(b_s * fs)]
            return 20 * np.log10(np.sqrt(np.mean(s * s)) + 1e-30)

        result[freq] = {
            "edt": decay(0, -10), "t20": decay(-5, -25),
            "t30": decay(-5, -35),
            "rms5_20": rms(0.005, 0.02),
            "rms20_50": rms(0.02, 0.05),
            "gap": rms(0.02, 0.05) - rms(0.005, 0.02),
        }
    return result


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--fmax", type=float, default=2000.0)
    ap.add_argument("--ppw", type=float, default=2.5)
    ap.add_argument("--duration", type=float, default=1.5)
    ap.add_argument("--c", type=float, default=343.0)
    ap.add_argument("--t60", type=float, default=0.334)
    ap.add_argument("--fs", type=float, default=16000.0)
    ap.add_argument("--out", default="run/cinema-m0/ard/ard-2k.wav")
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

    model = build(args.fmax, args.ppw, args.c, args.t60, args.fs,
                  ROOM, SOURCE, RECEIVER, wall_alpha=wall_alpha,
                  wall_bands=wall_bands, wall_fractions=wall_fractions,
                  wall_defs=wall_defs)
    modes = int(model["sizes"][0] * model["sizes"][1] * model["sizes"][2])
    arrays = len(("w2", "a", "b", "d", "e", "force_p", "force_v", "psi_r"))
    print(f"room   : {ROOM} m")
    print(f"source : {SOURCE}  receiver: {RECEIVER}")
    print(f"fmax   : {args.fmax:.0f} Hz  ppw={args.ppw}  dx={model['dx']:.4f} m")
    print(f"modes  : {model['sizes']} = {modes:,}")
    print(f"memory : ~{modes * 8 * (arrays + 4) / 1e6:.0f} MB")
    print(f"sigma  : {model['sigma']:.2f} 1/s (T60={args.t60})")
    if args.dry_run:
        return

    start = time.time()
    ir = run(model, args.fs, args.duration, args.fmax)
    elapsed = time.time() - start
    ir /= max(np.abs(ir).max(), 1e-30)
    peak_ms = int(np.argmax(np.abs(ir))) / args.fs * 1000.0
    print(f"run    : {elapsed:.1f} s  peak={peak_ms:.1f} ms")

    out = Path(args.out)
    out.parent.mkdir(parents=True, exist_ok=True)
    wavfile.write(out, int(args.fs), ir.astype(np.float32))
    print(f"wrote  : {out}")
    if int(args.fs) != 48000:
        from scipy.signal import resample_poly
        play = resample_poly(ir, 48000, int(args.fs))
        play_out = out.with_name(out.stem + "-48k.wav")
        wavfile.write(play_out, 48000, play.astype(np.float32))
        print(f"wrote  : {play_out}")

    result = {
        "solver": "ard-single-box",
        "fmax": args.fmax, "ppw": args.ppw, "t60": args.t60,
        "room": ROOM, "source": SOURCE, "receiver": RECEIVER,
        "fs": args.fs, "duration": args.duration,
        "runSeconds": elapsed, "peakMs": peak_ms,
        "metrics": metrics(ir, args.fs, [250, 500, 1000, 2000]),
    }
    text = json.dumps(result, indent=2)
    if args.json:
        Path(args.json).write_text(text, encoding="utf-8")
        print(f"json   : {args.json}")
    print(text)


if __name__ == "__main__":
    main()
