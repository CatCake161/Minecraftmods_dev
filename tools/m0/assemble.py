#!/usr/bin/env python3
"""Stitch a PFFDTD low/mid RIR with the Cinema high-frequency IR.

M0 is a listening test, not a production path: the wave solver supplies
20 Hz .. fc (room modes, low-frequency diffraction, real phase), while the
current engine's measured IR supplies fc .. 20 kHz (HF direct sound, early
reflections, diffraction tails).  The two are joined with a 4th-order
Linkwitz-Riley crossover, time-aligned on the direct-sound onset (with an
envelope cross-correlation check) and level-matched in the shared band just
below fc.

Outputs (default ``<bundle>/hybrid``):

    m0_fdtd_low.wav     FDTD band only (float32)
    m0_hf_high.wav      measured HF band only (float32)
    m0_hybrid.wav       sum (float32, peak-normalised)
    ab_measured.wav     sweep convolved with the measured IR (PCM16)
    ab_hybrid.wav       sweep convolved with the hybrid IR (PCM16)
    m0_report.json      alignment, gain, polarity and band levels

Requires numpy; scipy is used when available for the IIR crossover and
polyphase resampling.  Both are present in a normal PFFDTD environment.
"""

from __future__ import annotations

import argparse
import json
import math
import struct
from pathlib import Path

try:
    import numpy as np
except ImportError as error:  # pragma: no cover - environment guard
    raise SystemExit("assemble.py needs numpy (run it in the PFFDTD env): "
                     f"{error}") from error

EPS = 1.0e-12


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description=__doc__,
        formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--bundle", required=True, type=Path,
                        help="Cinema M0 bundle (from /cinema_m0 export)")
    parser.add_argument("--fdtd", type=Path,
                        help="PFFDTD RIR wav (default sim/src1/"
                             "R001_out_normalised.wav)")
    parser.add_argument("--measured", type=Path,
                        help="Cinema measured IR wav (default: newest "
                             "<game>/cinema-ir/ir-*.wav)")
    parser.add_argument("--fc", type=float, default=800.0,
                        help="crossover frequency in Hz (default 800)")
    parser.add_argument("--lr-order", type=int, choices=(2, 4, 8), default=4,
                        help="Linkwitz-Riley crossover order (default 4)")
    parser.add_argument("--out", type=Path,
                        help="output folder (default <bundle>/hybrid)")
    parser.add_argument("--match-window-ms", type=float, default=100.0,
                        help="early window used for level/polarity matching")
    parser.add_argument("--shift-ms", type=float, default=None,
                        help="manual HF shift; default aligns onsets")
    parser.add_argument("--calibrate", choices=("low", "high"), default="low",
                        help="low = scale the FDTD low band to the measured "
                             "low band (default, keeps the engine level); "
                             "high = scale the HF band to the FDTD low band "
                             "(old behaviour)")
    parser.add_argument("--speaker-lf", type=Path, default=None,
                        help="optional speaker LF FIR wav (e.g. "
                             "bundle/speaker_lf/fl_lf_fir.wav); convolved "
                             "with the FDTD low band before calibration")
    parser.add_argument("--gain-db", type=float, default=None,
                        help="manual gain for the calibrated branch; "
                             "default derives it from the below-fc overlap")
    parser.add_argument("--no-ab", action="store_true",
                        help="skip sweep test signals")
    parser.add_argument("--sweep-seconds", type=float, default=8.0)
    return parser.parse_args()


# --------------------------------------------------------------------------
# WAV I/O (no soundfile dependency)


def read_wav(path: Path) -> tuple[int, "np.ndarray"]:
    data = path.read_bytes()
    if len(data) < 12 or data[:4] != b"RIFF" or data[8:12] != b"WAVE":
        raise SystemExit(f"not a RIFF/WAVE file: {path}")
    pos = 12
    fmt = None
    payload = None
    while pos + 8 <= len(data):
        chunk_id = data[pos:pos + 4]
        size = int.from_bytes(data[pos + 4:pos + 8], "little")
        body = data[pos + 8:pos + 8 + size]
        if chunk_id == b"fmt ":
            fmt = body
        elif chunk_id == b"data":
            payload = body
        pos += 8 + size + (size & 1)
    if fmt is None or payload is None or len(fmt) < 16:
        raise SystemExit(f"malformed WAV file: {path}")
    tag = int.from_bytes(fmt[0:2], "little")
    channels = int.from_bytes(fmt[2:4], "little")
    rate = int.from_bytes(fmt[4:8], "little")
    bits = int.from_bytes(fmt[14:16], "little")
    if tag == 0xFFFE and len(fmt) >= 26:
        tag = int.from_bytes(fmt[24:26], "little")
    if channels <= 0 or rate <= 0:
        raise SystemExit(f"bad WAV format: {path}")
    if tag == 1:
        if bits == 8:
            values = (np.frombuffer(payload, dtype=np.uint8).astype(np.float64)
                      - 128.0) / 128.0
        elif bits == 16:
            values = (np.frombuffer(payload, dtype="<i2").astype(np.float64)
                      / 32768.0)
        elif bits == 24:
            raw = np.frombuffer(payload, dtype=np.uint8)
            usable = len(raw) // 3 * 3
            triplets = raw[:usable].reshape(-1, 3).astype(np.int32)
            ints = (triplets[:, 0] | (triplets[:, 1] << 8)
                    | (triplets[:, 2] << 16))
            ints = np.where(ints & 0x800000, ints - 0x1000000, ints)
            values = ints.astype(np.float64) / 8388608.0
        elif bits == 32:
            values = (np.frombuffer(payload, dtype="<i4").astype(np.float64)
                      / 2147483648.0)
        else:
            raise SystemExit(f"unsupported PCM width {bits}: {path}")
    elif tag == 3:
        if bits == 32:
            values = np.frombuffer(payload, dtype="<f4").astype(np.float64)
        elif bits == 64:
            values = np.frombuffer(payload, dtype="<f8").astype(np.float64)
        else:
            raise SystemExit(f"unsupported float width {bits}: {path}")
    else:
        raise SystemExit(f"unsupported WAV format tag {tag}: {path}")
    if channels > 1:
        values = values[:len(values) // channels * channels]
        values = values.reshape(-1, channels).mean(axis=1)
    return rate, np.asarray(values, dtype=np.float64)


def write_wav(path: Path, rate: int, samples: "np.ndarray",
              pcm16: bool = False) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    samples = np.asarray(samples, dtype=np.float64).reshape(-1)
    if pcm16:
        clipped = np.clip(samples, -1.0, 1.0)
        payload = np.round(clipped * 32767.0).astype("<i2").tobytes()
        tag = 1
        bits = 16
    else:
        payload = samples.astype("<f4").tobytes()
        tag = 3
        bits = 32
    block_align = bits // 8
    byte_rate = rate * block_align
    fmt = struct.pack("<HHIIHH", tag, 1, rate, byte_rate, block_align, bits)
    fact = struct.pack("<I", len(samples)) if tag == 3 else b""
    chunks = b"fmt " + struct.pack("<I", len(fmt)) + fmt
    if fact:
        chunks += b"fact" + struct.pack("<I", len(fact)) + fact
    chunks += b"data" + struct.pack("<I", len(payload)) + payload
    header = b"RIFF" + struct.pack("<I", 4 + len(chunks)) + b"WAVE"
    path.write_bytes(header + chunks)


# --------------------------------------------------------------------------
# DSP helpers


def resample_to(samples: "np.ndarray", fs_in: int, fs_out: int) -> "np.ndarray":
    if fs_in == fs_out:
        return samples
    try:
        from scipy.signal import resample_poly
        divisor = math.gcd(fs_in, fs_out)
        return resample_poly(samples, fs_out // divisor, fs_in // divisor)
    except ImportError:
        # Linear fallback: fine for a coarse M0 check, but print a warning.
        print("warning: scipy missing, using linear resampling")
        duration = len(samples) / fs_in
        source = np.arange(len(samples)) / fs_in
        target = np.arange(int(duration * fs_out)) / fs_out
        return np.interp(target, source, samples)


def lr_split(samples: "np.ndarray", fs: int, fc: float,
             order: int = 4) -> tuple["np.ndarray", "np.ndarray"]:
    """Returns Linkwitz-Riley low/high branches of order 2/4/8.

    LR order N is two cascaded Butterworth filters of order N/2. Applying
    ``butter(2)`` twice is LR4; ``butter(4)`` twice is LR8.
    """
    if order not in (2, 4, 8):
        raise ValueError("Linkwitz-Riley order must be 2, 4 or 8")
    butterworth_order = order // 2
    try:
        from scipy.signal import butter, sosfilt
        sos_low = butter(butterworth_order, fc, btype="low", fs=fs,
                         output="sos")
        sos_high = butter(butterworth_order, fc, btype="high", fs=fs,
                          output="sos")
        low = sosfilt(sos_low, sosfilt(sos_low, samples))
        high = sosfilt(sos_high, sosfilt(sos_high, samples))
        return low, high
    except ImportError:
        n = len(samples)
        spectrum = np.fft.rfft(samples)
        frequencies = np.fft.rfftfreq(n, 1.0 / fs)
        ratio = frequencies / fc
        power = ratio ** order
        denominator = 1.0 + power
        low = np.fft.irfft(spectrum * (1.0 / denominator), n)
        high = np.fft.irfft(spectrum * (power / denominator), n)
        return low, high


def lr4_split(samples: "np.ndarray", fs: int,
              fc: float) -> tuple["np.ndarray", "np.ndarray"]:
    """Backward-compatible LR4 wrapper."""
    return lr_split(samples, fs, fc, 4)


def band_signal(samples: "np.ndarray", fs: int, low: float,
                high: float) -> "np.ndarray":
    nyquist = fs / 2.0
    high = min(high, nyquist * 0.95)
    try:
        from scipy.signal import butter, sosfilt
        sos = butter(2, [low, high], btype="band", fs=fs, output="sos")
        return sosfilt(sos, samples)
    except ImportError:
        n = len(samples)
        spectrum = np.fft.rfft(samples)
        frequencies = np.fft.rfftfreq(n, 1.0 / fs)
        mask = (frequencies >= low) & (frequencies <= high)
        return np.fft.irfft(spectrum * mask, n)


def onset_index(samples: "np.ndarray", fs: int,
                threshold_db: float = -30.0,
                hold_ms: float = 2.0) -> int:
    """First sustained crossing of a peak-relative threshold.

    A single 1 ms window can be tripped by a pre-arrival noise spike; requiring
    the envelope to stay above the threshold for ``hold_ms`` makes the onset
    match the audible direct sound on real IRs.
    """
    window = max(1, int(0.001 * fs))
    envelope = np.convolve(np.abs(samples), np.ones(window) / window,
                           mode="same")
    peak = float(envelope.max()) if len(envelope) else 0.0
    if peak <= EPS:
        return 0
    threshold = peak * 10.0 ** (threshold_db / 20.0)
    above = (envelope >= threshold).astype(np.int32)
    hold = max(1, int(hold_ms * fs / 1000.0))
    if hold > len(above):
        return 0
    runs = np.convolve(above, np.ones(hold, dtype=np.int32), mode="valid")
    indices = np.flatnonzero(runs >= hold)
    return int(indices[0]) if len(indices) else 0


def envelope(samples: "np.ndarray", fs: int,
             window_ms: float = 1.0) -> "np.ndarray":
    window = max(1, int(window_ms * fs / 1000.0))
    return np.convolve(np.abs(samples), np.ones(window) / window, mode="same")


def align_shift(fdtd_low: "np.ndarray", measured_low: "np.ndarray",
                fs: int, max_ms: float = 50.0) -> int:
    """Envelope cross-correlation lag that aligns measured onto fdtd.

    Absolute onset detection is sensitive to a noise floor before the direct
    sound, so the default alignment uses the first 300 ms of the 1 ms energy
    envelopes and picks the lag with the highest correlation.  The returned
    value is the delay to apply to the measured branch (positive moves it
    later, negative moves it earlier).
    """
    count = min(len(fdtd_low), len(measured_low), int(0.3 * fs))
    if count <= 0:
        return 0
    first = envelope(fdtd_low[:count], fs)
    second = envelope(measured_low[:count], fs)
    first = first - first.mean()
    second = second - second.mean()
    max_lag = max(1, int(max_ms * fs / 1000.0))
    nfft = 1 << (2 * count - 1).bit_length()
    correlation = np.fft.irfft(
        np.fft.rfft(first, nfft) * np.conj(np.fft.rfft(second, nfft)), nfft)
    # correlation[k] corresponds to lag k - (count - 1); wrap negatives.
    lags = np.arange(nfft)
    lags = np.where(lags >= count, lags - nfft, lags)
    valid = (lags >= -max_lag) & (lags <= max_lag)
    if not np.any(valid):
        return 0
    # Empirically (and matching np.correlate), the peak sits at -d when the
    # measured branch is delayed by d; that is already the correction to apply.
    return int(lags[valid][np.argmax(correlation[valid])])


def shift_samples(samples: "np.ndarray", count: int) -> "np.ndarray":
    if count == 0:
        return samples
    out = np.zeros_like(samples)
    if count > 0:
        if count < len(samples):
            out[count:] = samples[:-count]
    else:
        count = -count
        if count < len(samples):
            out[:-count] = samples[count:]
    return out


def pad_to(samples: "np.ndarray", length: int) -> "np.ndarray":
    if len(samples) >= length:
        return samples[:length]
    out = np.zeros(length, dtype=samples.dtype)
    out[:len(samples)] = samples
    return out


def rms(samples: "np.ndarray") -> float:
    if len(samples) == 0:
        return 0.0
    return float(np.sqrt(np.mean(samples * samples)))


def third_octave_levels(samples: "np.ndarray", fs: int) -> dict[str, float]:
    centres = [31.5, 63.0, 125.0, 250.0, 500.0, 1000.0, 2000.0,
               4000.0, 8000.0, 16000.0]
    n = len(samples)
    if n < 64:
        return {}
    window = np.hanning(n)
    spectrum = np.abs(np.fft.rfft(samples * window)) ** 2
    frequencies = np.fft.rfftfreq(n, 1.0 / fs)
    levels = {}
    for centre in centres:
        low = centre / 2.0 ** (1.0 / 6.0)
        high = centre * 2.0 ** (1.0 / 6.0)
        mask = (frequencies >= low) & (frequencies < high)
        energy = float(spectrum[mask].sum())
        levels[f"{centre:g}"] = 10.0 * math.log10(energy + EPS)
    return levels


def fft_convolve(signal: "np.ndarray",
                 impulse: "np.ndarray") -> "np.ndarray":
    length = len(signal) + len(impulse) - 1
    nfft = 1 << (length - 1).bit_length()
    spectrum = np.fft.rfft(signal, nfft) * np.fft.rfft(impulse, nfft)
    return np.fft.irfft(spectrum, nfft)[:length]


def exponential_sweep(fs: int, seconds: float, f1: float = 20.0,
                      f2: float = 20000.0) -> "np.ndarray":
    count = int(seconds * fs)
    t = np.arange(count) / fs
    ratio = math.log(f2 / f1)
    phase = 2.0 * math.pi * f1 * seconds / ratio * (
        np.exp(t / seconds * ratio) - 1.0)
    sweep = 0.5 * np.sin(phase)
    fade = max(1, int(0.01 * fs))
    ramp = np.linspace(0.0, 1.0, fade)
    sweep[:fade] *= ramp
    sweep[-fade:] *= ramp[::-1]
    return sweep


# --------------------------------------------------------------------------


def default_fdtd(bundle: Path) -> Path:
    folder = bundle / "sim" / "src1"
    preferred = folder / "R001_out_normalised.wav"
    if preferred.exists():
        return preferred
    candidates = sorted(folder.glob("R*_out_normalised.wav"))
    if candidates:
        return candidates[0]
    raise SystemExit(f"no PFFDTD output in {folder}; run the engine and "
                     "fdtd.process_outputs first, or pass --fdtd")


def default_measured(bundle: Path) -> Path:
    folders = [bundle, bundle.parent]
    if len(bundle.parents) > 1:
        folders.append(bundle.parents[1] / "cinema-ir")
    folders.append(Path.cwd() / "cinema-ir")
    candidates = []
    for folder in folders:
        candidates.extend(folder.glob("ir-*.wav"))
    if not candidates:
        raise SystemExit("no measured IR found (ir-*.wav); run "
                         "/cinema_ir 3 in game or pass --measured")
    return max(candidates, key=lambda path: path.stat().st_mtime)


def main() -> int:
    args = parse_args()
    bundle = args.bundle.resolve()
    fdtd_path = args.fdtd or default_fdtd(bundle)
    measured_path = args.measured or default_measured(bundle)
    out_dir = args.out or (bundle / "hybrid")
    out_dir.mkdir(parents=True, exist_ok=True)
    if not fdtd_path.exists():
        raise SystemExit(f"missing FDTD RIR: {fdtd_path}")
    if not measured_path.exists():
        raise SystemExit(f"missing measured IR: {measured_path}")

    fs_fdtd, fdtd = read_wav(fdtd_path)
    fs_meas, measured = read_wav(measured_path)
    fs = 48000
    fdtd = resample_to(fdtd, fs_fdtd, fs)
    measured = resample_to(measured, fs_meas, fs)
    if args.fc <= 0 or args.fc >= fs / 2:
        raise SystemExit("--fc must be between 0 and Nyquist")

    fdtd_low, _ = lr_split(fdtd, fs, args.fc, args.lr_order)
    measured_low, measured_high = lr_split(measured, fs, args.fc,
                                            args.lr_order)

    speaker_lf_path = args.speaker_lf
    if speaker_lf_path is None:
        candidate = bundle / "speaker_lf" / "fl_lf_fir.wav"
        if candidate.exists():
            speaker_lf_path = candidate
    fdtd_low_before_speaker = fdtd_low.copy() if speaker_lf_path else None
    if speaker_lf_path is not None:
        if not speaker_lf_path.exists():
            raise SystemExit(f"missing speaker LF FIR: {speaker_lf_path}")
        fir_fs, fir = read_wav(speaker_lf_path)
        if fir_fs != fs:
            fir = resample_to(fir, fir_fs, fs)
        fdtd_low = fft_convolve(fdtd_low, fir)[:len(fdtd_low)]

    onset_fdtd = onset_index(fdtd_low, fs)
    onset_measured = onset_index(measured_low, fs)
    xcorr_shift = align_shift(fdtd_low, measured_low, fs)
    if args.shift_ms is None:
        # The direct-sound onset is the physical alignment; the envelope
        # cross-correlation is only a diagnostic (it can be biased by a
        # different late-field shape between the wave and geometric IRs).
        shift = onset_fdtd - onset_measured
        alignment = "onset"
    else:
        shift = int(round(args.shift_ms * fs / 1000.0))
        alignment = "manual"
    measured_high = shift_samples(measured_high, shift)
    measured_low = shift_samples(measured_low, shift)

    window = max(1, int(args.match_window_ms * fs / 1000.0))
    start = max(0, onset_fdtd)
    band_low = max(20.0, args.fc * 0.30)
    band_high = args.fc * 0.90
    fdtd_band = band_signal(fdtd_low[start:start + window], fs,
                            band_low, band_high)
    measured_band = band_signal(measured_low[start:start + window], fs,
                                band_low, band_high)
    measured_rms = rms(measured_band)
    fdtd_rms = rms(fdtd_band)
    polarity = 1.0
    if float(np.dot(fdtd_band, measured_band)) < 0.0:
        polarity = -1.0
    if args.gain_db is None:
        if args.calibrate == "low":
            low_gain = (measured_rms / fdtd_rms
                        if fdtd_rms > EPS else 1.0)
            low_gain = min(100.0, max(0.01, low_gain))
            high_gain = 1.0
        else:
            high_gain = (fdtd_rms / measured_rms
                         if measured_rms > EPS else 1.0)
            high_gain = min(100.0, max(0.01, high_gain))
            low_gain = 1.0
    else:
        manual = 10.0 ** (args.gain_db / 20.0)
        low_gain = manual if args.calibrate == "low" else 1.0
        high_gain = manual if args.calibrate == "high" else 1.0
    if args.calibrate == "low":
        low_gain *= polarity
    else:
        high_gain *= polarity

    low = fdtd_low * low_gain
    high = measured_high * high_gain
    length = max(len(low), len(high))
    low = pad_to(low, length)
    high = pad_to(high, length)
    hybrid = low + high
    peak = float(np.max(np.abs(hybrid))) if len(hybrid) else 0.0
    normalised = hybrid * (0.89 / peak) if peak > EPS else hybrid

    write_wav(out_dir / "m0_fdtd_low.wav", fs, low)
    if fdtd_low_before_speaker is not None:
        write_wav(out_dir / "m0_fdtd_low_before_speaker.wav", fs,
                  fdtd_low_before_speaker)
    write_wav(out_dir / "m0_hf_high.wav", fs, high)
    write_wav(out_dir / "m0_hybrid.wav", fs, normalised)

    report = {
        "bundle": str(bundle),
        "fdtd": str(fdtd_path),
        "measured": str(measured_path),
        "sampleRate": fs,
        "fc": args.fc,
        "lrOrder": args.lr_order,
        "speakerLf": None if speaker_lf_path is None else str(speaker_lf_path),
        "onsetsMs": {
            "fdtd": onset_fdtd * 1000.0 / fs,
            "measured": onset_measured * 1000.0 / fs,
        },
        "alignment": alignment,
        "shiftAppliedMs": shift * 1000.0 / fs,
        "xcorrShiftMs": xcorr_shift * 1000.0 / fs,
        "calibration": args.calibrate,
        "lowGainDb": 20.0 * math.log10(max(1.0e-12, abs(low_gain))),
        "hfGainDb": 20.0 * math.log10(max(1.0e-12, abs(high_gain))),
        "gainDb": 20.0 * math.log10(
            max(1.0e-12, abs(low_gain if args.calibrate == "low"
                else high_gain))),
        "polarity": polarity,
        "levels": {
            "fdtdRms": fdtd_rms,
            "measuredRms": measured_rms,
            "hybridPeak": peak,
        },
        "thirdOctaveDb": {
            "fdtdLow": third_octave_levels(low, fs),
            "measuredHigh": third_octave_levels(high, fs),
            "hybrid": third_octave_levels(hybrid, fs),
        },
        "notes": [],
    }
    if args.fc > 1000.0:
        report["notes"].append(
            "fc > 1 kHz: PFFDTD dispersion grows; keep PPW high.")
    if max(abs(report["lowGainDb"]), abs(report["hfGainDb"])) > 12.0:
        report["notes"].append(
            "level match exceeds +/-12 dB; check source gains and the "
            "measured IR path.")
    if args.shift_ms is None and abs(report["shiftAppliedMs"]) > 50.0:
        report["notes"].append(
            "onset shift exceeds 50 ms; verify that both IRs are full "
            "impulse responses, not loopback latency captures.")
    if abs(shift - xcorr_shift) > 0.01 * fs:
        report["notes"].append(
            "onset and envelope cross-correlation disagree by "
            f"{abs(shift - xcorr_shift) * 1000.0 / fs:.1f} ms; listen for "
            "a doubled direct sound and pass --shift-ms if needed.")

    if not args.no_ab:
        sweep = exponential_sweep(fs, args.sweep_seconds)
        sweep = np.concatenate([sweep, np.zeros(fs)])
        measured_full = shift_samples(measured, shift)
        dry = fft_convolve(sweep, measured_full)
        wet = fft_convolve(sweep, hybrid)
        ab_peak = max(float(np.max(np.abs(dry))), float(np.max(np.abs(wet))),
                      EPS)
        scale = 0.89 / ab_peak
        write_wav(out_dir / "ab_measured.wav", fs, dry * scale, pcm16=True)
        write_wav(out_dir / "ab_hybrid.wav", fs, wet * scale, pcm16=True)
        report["ab"] = {
            "sweepSeconds": args.sweep_seconds,
            "measured": "ab_measured.wav",
            "hybrid": "ab_hybrid.wav",
            "note": "same scale for both files; compare loudness, not just "
                    "timbre",
        }

    (out_dir / "m0_report.json").write_text(
        json.dumps(report, indent=2), encoding="utf-8")

    print(f"crossover   : {args.fc:g} Hz (LR{args.lr_order})")
    if speaker_lf_path is not None:
        print(f"speaker LF  : {speaker_lf_path}")
    print(f"onsets      : fdtd {report['onsetsMs']['fdtd']:.2f} ms, "
          f"measured {report['onsetsMs']['measured']:.2f} ms")
    print(f"shift       : {report['shiftAppliedMs']:+.2f} ms applied to HF "
          f"(xcorr {report['xcorrShiftMs']:+.2f} ms)")
    print(f"level match : low {report['lowGainDb']:+.2f} dB / "
          f"HF {report['hfGainDb']:+.2f} dB, "
          f"polarity {'normal' if polarity > 0 else 'inverted'}")
    print(f"hybrid peak : {peak:.4f} (normalised to -1 dBFS)")
    for note in report["notes"]:
        print(f"warning     : {note}")
    print(f"written     : {out_dir}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
