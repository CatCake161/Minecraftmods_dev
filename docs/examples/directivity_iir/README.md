# Directivity IIR Budget Study

Offline feasibility harness for the planned "directivity IIR" (historical TODO R7):
how many RBJ biquad sections are needed to reproduce
`SpeakerDataProfile.gainDb(horizontal, vertical, frequency)` for real
measured speakers.

It is analysis-only. It reads the local profiles, never writes them, and does
not touch any production code path.

## What it does

- loads every `*.json` profile from `<game>/cinema/speaker_data/profiles`
  (the workspace uses `run/cinema/speaker_data/profiles`);
- samples the real `gainDb(h, v, f)` on a log grid from 20.5 Hz to 20 kHz;
- fits RBJ peaking / low-shelf / high-shelf cascades of 1..N sections with
  damped least squares (Levenberg-Marquardt) in the dB domain, at 48 kHz;
- reports RMS / 95th percentile / max error, per speaker type, per frequency
  band, and the design time;
- models the angle cache two ways: separable H + V chains (the profile sums
  the two cuts in dB) and a direct 2D fit for validation;
- measures 5 deg vs 2 deg binning: fit error at the bucket centre plus the
  "hold" error at the inner directions of the bucket.

## Run

```powershell
$env:JAVA_HOME='<path-to-jdk-25+>'
.\gradlew.bat directivityIirReport --console=plain --no-daemon --args="--out build/reports/directivity.md"
```

Useful options:

| option | meaning |
| --- | --- |
| `--profiles <dir>` | profile folder (default `run/cinema/speaker_data/profiles`) |
| `--limit <n>` | analyse only the first n profiles |
| `--max-sections <n>` | fit 1..n sections (default 6) |
| `--smooth-octaves <x>` | Gaussian smoothing of the target in log-frequency (0 = exact) |
| `--direct-2d-profiles <n>` | profiles used for the direct 2D validation |
| `--dense-profiles <n>` | profiles used for the 5 deg / 2 deg binning scan |
| `--out <file>` | Markdown output (default `build/reports/directivity-iir-budget.md`) |

Examples:

```powershell
# exact measured target, full profile set, all scans (~1 min on 8+ cores)
.\gradlew.bat directivityIirReport --console=plain --no-daemon --args="--direct-2d-profiles 6 --dense-profiles 6"

# smoothed target (1/6 octave), enough to see the practical section count
.\gradlew.bat directivityIirReport --console=plain --no-daemon --args="--smooth-octaves 0.167 --out build/reports/directivity-smoothed.md"
```

The harness also has a small unit test that checks the RBJ magnitude formulas
and that a known 2-section target is recovered to < 0.1 dB:

```powershell
.\gradlew.bat test --tests "com.example.cinema.client.media.audio.speaker.DirectivityIirFitTest"
```

## Files

- `src/test/java/com/example/cinema/client/media/audio/speaker/DirectivityIirFit.java`
  - RBJ biquad magnitude, LM fit, greedy section seeding, statistics.
- `src/test/java/com/example/cinema/client/media/audio/speaker/DirectivityIirReport.java`
  - profile loading, scans, Markdown report.
- `src/test/java/com/example/cinema/client/media/audio/speaker/DirectivityIirFitTest.java`
  - fitter regression test (runs in `gradlew build`).

Results are written to `docs/acoustics/reference/DIRECTIVITY-IIR-BUDGET.md`.
