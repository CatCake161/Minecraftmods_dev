#!/usr/bin/env python3
"""Apply one speaker's low-frequency response to its M0 FDTD RIR.

This is the first, isolated step of per-speaker calibration:

    FDTD room RIR (one source)  *  speaker LF minimum-phase FIR

It does not touch the 5.1 mix or the measured high band.  The profile JSON is
the same file the mod writes under ``cinema/speaker_data/profiles``.

Outputs (default ``<bundle>/speaker_lf``):

    m0_fdtd_low_raw.wav       FDTD low band, no speaker response
    m0_fdtd_low_speaker.wav   FDTD low band after the speaker LF FIR
    fl_lf_fir.wav             the designed minimum-phase FIR
    speaker_lf_report.json    profile, taps, response error, peaks
"""

from __future__ import annotations

import argparse
import json
import math
import sys
from pathlib import Path

import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parent))
import assemble  # noqa: E402  (same tools/m0 helpers)

EPS = 1.0e-12
DEFAULT_TAPS = 8192


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description=__doc__,
        formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--bundle", required=True, type=Path)
    parser.add_argument("--source", type=int, default=1,
                        help="1-based source index used by PFFDTD (default 1)")
    parser.add_argument("--source-name", default=None,
                        help="role name, default from run-info.json")
    parser.add_argument("--profile-json", type=Path, default=None,
                        help="override the speaker profile JSON")
    parser.add_argument("--fc", type=float, default=521.0,
                        help="crossover/upper limit for the LF response")
    parser.add_argument("--taps", type=int, default=DEFAULT_TAPS)
    parser.add_argument("--out", type=Path, default=None)
    parser.add_argument("--no-ab", action="store_true",
                        help="skip the sweep A/B files")
    return parser.parse_args()


def find_game_dir(bundle: Path) -> Path:
    # <game>/cinema-m0/<room>/ -> <game>
    return bundle.parents[1] if len(bundle.parents) > 1 else bundle


def load_json(path: Path) -> dict:
    return json.loads(path.read_text(encoding="utf-8"))


def speaker_for_source(bundle: Path, source: int,
                       source_name: str | None) -> tuple[dict, dict]:
    scene = load_json(bundle / "scene.json")
    run_info = {}
    run_info_path = bundle / "pffdtd" / "run-info.json"
    if run_info_path.exists():
        run_info = load_json(run_info_path)
    name = source_name or run_info.get("sourceName")
    if not name:
        model = load_json(bundle / "pffdtd" / "model.json")
        if 1 <= source <= len(model["sources"]):
            name = model["sources"][source - 1].get("name")
    if not name:
        raise SystemExit("cannot determine source name; pass --source-name")
    for speaker in scene.get("speakers", []):
        if speaker.get("role") == name:
            return scene, speaker
    raise SystemExit(f"no speaker with role {name!r} in scene.json")


def profile_path(bundle: Path, speaker: dict,
                 override: Path | None) -> Path:
    if override is not None:
        return override
    profile_id = speaker.get("profileId")
    if not profile_id:
        raise SystemExit(f"speaker {speaker.get('role')} has no profileId")
    path = (find_game_dir(bundle) / "cinema" / "speaker_data" / "profiles"
            / f"{profile_id}.json")
    if not path.exists():
        raise SystemExit(f"profile JSON not found: {path}")
    return path


def minimum_phase_fir(freqs: np.ndarray, db: np.ndarray, fs: int, taps: int,
                      fc: float) -> tuple[np.ndarray, dict]:
    nfft = 1
    while nfft < taps * 8:
        nfft <<= 1
    f = np.fft.rfftfreq(nfft, 1.0 / fs)
    fmin = max(1.0, float(freqs[0]))
    fmax = min(fs / 2.0, float(freqs[-1]))
    target_db = np.interp(np.clip(f, fmin, fmax), freqs, db)
    magnitude = 10.0 ** (target_db / 20.0)
    low_band = (f >= 20.0) & (f <= fc)
    reference = math.sqrt(float(np.mean(magnitude[low_band] ** 2)))
    magnitude /= max(EPS, reference)

    cepstrum = np.fft.irfft(np.log(np.maximum(magnitude, 1.0e-6)), nfft)
    folded = np.zeros(nfft)
    folded[0] = cepstrum[0]
    folded[1:nfft // 2] = 2.0 * cepstrum[1:nfft // 2]
    folded[nfft // 2] = cepstrum[nfft // 2]
    minimum = np.fft.irfft(np.exp(np.fft.rfft(folded, nfft)), nfft)
    fir = minimum[:taps].copy()
    fade = max(1, int(taps * 0.05))
    fir[-fade:] *= np.linspace(1.0, 0.0, fade)

    response = np.fft.rfft(fir, nfft)
    response_db = 20.0 * np.log10(np.maximum(EPS, np.abs(response)))
    band = (f >= 20.0) & (f <= fc)
    gain = math.sqrt(float(np.mean(np.abs(response[band]) ** 2)))
    fir /= max(EPS, gain)
    response = np.fft.rfft(fir, nfft)
    response_db = 20.0 * np.log10(np.maximum(EPS, np.abs(response)))
    error = float(np.mean(np.abs(response_db[band] - target_db[band])))
    metrics = {
        "taps": taps,
        "fftSize": nfft,
        "referenceRms": reference,
        "lowBandRmsGainDb": 20.0 * math.log10(max(EPS, gain)),
        "meanAbsErrorDb": error,
        "maxAbsErrorDb": float(np.max(np.abs(
            response_db[band] - target_db[band]))),
    }
    return fir, metrics


def main() -> int:
    args = parse_args()
    bundle = args.bundle.resolve()
    out_dir = args.out or (bundle / "speaker_lf")
    out_dir.mkdir(parents=True, exist_ok=True)

    scene, speaker = speaker_for_source(bundle, args.source, args.source_name)
    p_path = profile_path(bundle, speaker, args.profile_json)
    profile = load_json(p_path)
    freqs = np.asarray(profile["frequencies"], dtype=np.float64)
    on_axis = np.asarray(profile["onAxis"], dtype=np.float64)
    if freqs.size < 2 or on_axis.size != freqs.size:
        raise SystemExit(f"invalid profile response in {p_path}")
    # SpeakerDataProfile.onAxisEqGainDb(): raw on-axis SPL minus the full-band
    # energy average. This keeps only the speaker's shape, not its absolute SPL.
    reference_db = 10.0 * math.log10(float(np.mean(10.0 ** (on_axis / 10.0))))
    target_db = on_axis - reference_db

    fs, fdtd = assemble.read_wav(
        bundle / "sim" / f"src{args.source}" / "R001_out_normalised.wav")
    if fs != 48000:
        fdtd = assemble.resample_to(fdtd, fs, 48000)
        fs = 48000
    fir, metrics = minimum_phase_fir(freqs, target_db, fs, args.taps, args.fc)

    speaker_low = assemble.fft_convolve(fdtd, fir)[:len(fdtd)]
    raw_peak = float(np.max(np.abs(fdtd)))
    speaker_peak = float(np.max(np.abs(speaker_low)))
    scale = 0.89 / max(raw_peak, speaker_peak, EPS)
    assemble.write_wav(out_dir / "m0_fdtd_low_raw.wav", fs, fdtd * scale)
    assemble.write_wav(out_dir / "m0_fdtd_low_speaker.wav", fs,
                       speaker_low * scale)
    assemble.write_wav(out_dir / "fl_lf_fir.wav", fs, fir)

    ab = None
    if not args.no_ab:
        sweep = assemble.exponential_sweep(fs, 8.0)
        sweep = np.concatenate([sweep, np.zeros(fs)])
        dry = assemble.fft_convolve(sweep, fdtd)
        wet = assemble.fft_convolve(sweep, speaker_low)
        ab_peak = max(float(np.max(np.abs(dry))),
                      float(np.max(np.abs(wet))), EPS)
        ab_scale = 0.89 / ab_peak
        assemble.write_wav(out_dir / "ab_raw.wav", fs, dry * ab_scale,
                           pcm16=True)
        assemble.write_wav(out_dir / "ab_speaker.wav", fs, wet * ab_scale,
                           pcm16=True)
        ab = {"raw": "ab_raw.wav", "speaker": "ab_speaker.wav",
              "note": "same scale for both files"}

    report = {
        "bundle": str(bundle),
        "source": args.source,
        "sourceName": speaker.get("role"),
        "speakerType": speaker.get("type"),
        "profileId": speaker.get("profileId"),
        "profileJson": str(p_path),
        "fc": args.fc,
        "sampleRate": fs,
        "fir": metrics,
        "peaks": {
            "raw": raw_peak,
            "speaker": speaker_peak,
            "commonScale": scale,
        },
        "ab": ab,
        "notes": [
            "This is FL/source-only: it does not include the other 5.1 "
            "speakers or the measured high band.",
            "The FIR is minimum-phase and normalized to 0 dB mean in 20..fc.",
        ],
    }
    (out_dir / "speaker_lf_report.json").write_text(
        json.dumps(report, indent=2), encoding="utf-8")

    print(f"source      : {speaker.get('role')} / {speaker.get('type')}")
    print(f"profile     : {speaker.get('profileId')} ({p_path.name})")
    print(f"taps        : {metrics['taps']} "
          f"(FFT {metrics['fftSize']})")
    print(f"response err: mean {metrics['meanAbsErrorDb']:.2f} dB, "
          f"max {metrics['maxAbsErrorDb']:.2f} dB (20..{args.fc:g} Hz)")
    print(f"outputs     : {out_dir}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
