#!/usr/bin/env python3
"""Audit the unified late-tap dump: per-window, per-band tap energy.

Reads ``taps.txt`` from a ``/cinema_ir dump`` folder and answers one question:
is the 20-50 ms early field missing taps, or are the taps there but weak?

Also cross-checks the static tap audit against the rendered tap-only IR
(``offline-full-pre.wav``), so a format or filter mistake shows up immediately.

Usage::

    python tools/m0/tap_audit.py
    python tools/m0/tap_audit.py --dump run/cinema-ir/debug/latest
"""

from __future__ import annotations

import argparse
import cmath
import csv
import math
import os
from pathlib import Path

import numpy as np
from scipy.io import wavfile
from scipy.signal import butter, sosfiltfilt

BANDS = [1000, 2000, 4000, 8000, 16000]
WINDOWS_MS = [(0, 5), (5, 10), (10, 15), (15, 20), (20, 30), (30, 40),
              (40, 50), (50, 70), (70, 100), (100, 120)]


def biquad_mag2(section: str, freq: float, fs: float) -> float:
    if not section or section == "-":
        return 1.0
    b0, b1, b2, a1, a2 = (float(v) for v in section.split(","))
    z = cmath.exp(-2j * math.pi * freq / fs)
    num = b0 + b1 * z + b2 * z * z
    den = 1.0 + a1 * z + a2 * z * z
    return abs(num / den) ** 2


def parse_filter(text: str, freq: float, fs: float) -> float:
    """|H(f)|^2 of the cascaded low/peak/high biquads."""
    if text == "flat":
        return 1.0
    mag2 = 1.0
    for part in text.split(";"):
        _, _, section = part.partition("=")
        mag2 *= biquad_mag2(section, freq, fs)
    return mag2


def parse_taps(path: Path, fs: float):
    taps = []
    with path.open(encoding="utf-8") as handle:
        for line in handle:
            if not line.startswith("tap "):
                continue
            f = line.split(" ")
            key = f[9]
            kind = "rt" if key.startswith("rt:") else (
                "spec" if key.startswith("spec:") else "other")
            if f[10] == "-":
                band_mag2 = [parse_filter(f[11], b, fs) for b in BANDS]
            else:
                values = [float(v) for v in f[10].split(",")]
                band_mag2 = [values[i] ** 2 for i in range(len(BANDS))]
            taps.append({
                "channel": int(f[1]),
                "delay": float(f[2]),
                "gain": float(f[3]),
                "order": int(f[8]),
                "kind": kind,
                "band_mag2": band_mag2,
            })
    return taps


def band_windows(taps):
    """Energy sum per (window, band, kind) and tap count per (window, kind)."""
    energy = {}
    counts = {}
    for lo, hi in WINDOWS_MS:
        for b, freq in enumerate(BANDS):
            for kind in ("rt", "spec", "other"):
                energy[(lo, hi, freq, kind)] = 0.0
            counts[(lo, hi)] = {"rt": 0, "spec": 0, "other": 0}
    for tap in taps:
        ms = tap["delay"] * 1000.0
        for lo, hi in WINDOWS_MS:
            if lo <= ms < hi:
                counts[(lo, hi)][tap["kind"]] += 1
                e = tap["gain"] ** 2
                for b, freq in enumerate(BANDS):
                    energy[(lo, hi, freq, tap["kind"])] += e * tap["band_mag2"][b]
                break
    return energy, counts


def db(value: float) -> float:
    return 10.0 * math.log10(max(value, 1e-30))


def render_windows(path: Path):
    fs, data = wavfile.read(path)
    x = data.astype(np.float64)
    if x.ndim > 1:
        x = x.mean(axis=1)
    x /= max(np.abs(x).max(), 1e-30)
    out = {}
    for freq in BANDS:
        sos = butter(4, [freq / 2 ** 0.5, min(fs * 0.49, freq * 2 ** 0.5)],
                     btype="bandpass", fs=fs, output="sos")
        y = sosfiltfilt(sos, x)
        for lo, hi in WINDOWS_MS:
            s = y[int(lo / 1000 * fs):int(hi / 1000 * fs)]
            out[(lo, hi, freq)] = float(np.mean(s * s)) if len(s) else 0.0
    return fs, out


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--dump", default="run/cinema-ir/debug/latest")
    ap.add_argument("--csv", default="")
    args = ap.parse_args()

    dump = Path(args.dump)
    meta = (dump / "meta.txt").read_text(encoding="utf-8").split()
    fs = float(meta[1])
    taps = parse_taps(dump / "taps.txt", fs)
    energy, counts = band_windows(taps)

    print(f"dump  : {dump}")
    print(f"taps  : {len(taps)}  fs={fs:.0f}")
    kinds = {}
    for tap in taps:
        kinds[tap["kind"]] = kinds.get(tap["kind"], 0) + 1
    print(f"kinds : {kinds}")

    render = {}
    pre = dump / "offline-full-pre.wav"
    if pre.is_file():
        _, render = render_windows(pre)
        print(f"render: {pre.name}")

    for freq in (1000, 4000):
        print(f"\n== {freq} Hz ==")
        header = (f"{'window':>11} {'n':>5} {'rt':>5} {'spec':>5} "
                  f"{'tap dB':>8} {'rt dB':>8} {'spec dB':>8} {'render dB':>9}")
        print(header)
        # Normalise tap energy to the loudest window so the shape is readable.
        peak = max(energy[(lo, hi, freq, k)]
                   for lo, hi in WINDOWS_MS for k in ("rt", "spec", "other"))
        rpeak = max(render[(lo, hi, freq)] for lo, hi in WINDOWS_MS) \
            if render else 1.0
        for lo, hi in WINDOWS_MS:
            total = sum(energy[(lo, hi, freq, k)]
                        for k in ("rt", "spec", "other"))
            rt = energy[(lo, hi, freq, "rt")]
            spec = energy[(lo, hi, freq, "spec")]
            rdb = db(render[(lo, hi, freq)] / rpeak) if render else float("nan")
            c = counts[(lo, hi)]
            print(f"{lo:4d}-{hi:<3d}ms {c['rt'] + c['spec'] + c['other']:5d} "
                  f"{c['rt']:5d} {c['spec']:5d} "
                  f"{db(total / peak):8.1f} {db(rt / peak):8.1f} "
                  f"{db(spec / peak):8.1f} {rdb:9.1f}")

    if args.csv:
        with open(args.csv, "w", newline="", encoding="utf-8") as handle:
            writer = csv.writer(handle)
            writer.writerow(["lo_ms", "hi_ms", "band_hz", "n_rt", "n_spec",
                             "e_rt", "e_spec", "e_total", "render"])
            for lo, hi in WINDOWS_MS:
                for freq in BANDS:
                    writer.writerow([
                        lo, hi, freq, counts[(lo, hi)]["rt"],
                        counts[(lo, hi)]["spec"],
                        f"{energy[(lo, hi, freq, 'rt')]:.9g}",
                        f"{energy[(lo, hi, freq, 'spec')]:.9g}",
                        f"{sum(energy[(lo, hi, freq, k)] for k in ('rt', 'spec', 'other')):.9g}",
                        f"{render.get((lo, hi, freq), 0.0):.9g}",
                    ])
        print(f"\ncsv   : {args.csv}")


if __name__ == "__main__":
    main()
