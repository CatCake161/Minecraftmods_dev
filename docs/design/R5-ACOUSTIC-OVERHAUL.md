# R5 acoustic overhaul: multibox, RT, diffraction, directivity, late reverb

> Branch: `r5-acoustic-overhaul`
> Checkpoint: `c883ab4` (`acoustic-simulation` before this work)
> Status: active. Each subsystem lands as its own commit with tests and a
> short note in this file.

## 1. Scope

This stage is a coordinated overhaul, not a single feature:

1. GPU-ARD multi-box low-frequency RIR.
2. CUDA RT room-detection correctness/stability.
3. Specular solver correctness and performance.
4. Edge diffraction (BTMS/UTD or a documented practical approximation).
5. Speaker directivity in the RT/RIR chain.
6. Late reverb calibrated against the ARD wave reference.
7. Versioned dumps, offline rebuilds, and docs for every change.

The existing single-box ARD, discrete early reflections and R2 late path stay
available as fallbacks until each replacement passes parity and in-game A/B.

## 2. Version policy

- `acoustic-simulation` keeps the pre-overhaul checkpoint.
- All work happens on `r5-acoustic-overhaul`.
- One commit per coherent subsystem; do not mix a solver change with a
  detector change unless the test requires it.
- Every acoustic default change must be listed in the commit message and in
  this file, with the user-facing A/B result when available.
- Dumps used for validation live under `run/cinema-ir/debug/` and are not
  committed; the generating command and parameters are documented.

## 3. Multibox ARD

### Geometry

- Decompose the connected air region into axis-aligned boxes on a common
  solver grid.
- All boxes share one `dx`; `dx` is snapped so block boundaries are integer
  solver cells.
- Minimum box thickness must cover the 6-cell interface stencil.
- Every source/listener must be inside exactly one box; otherwise fall back
  to the single detected box.
- Outer faces use per-face material fractions; interior interface faces are
  open (zero wall admittance) because coupling is carried by the interface
  force.

### Coupling

- Six-cell ghost-cell residual interface, x/y/z partial-face support.
- One modal state per box; pressure slices are evaluated from the modes.
- Both pressure and velocity are updated through the interface force.
- The first landing is a 2-box/3-box split of a known single box, compared
  against the single-box ARD (`corr`, band RMS, T30, first arrival).
- Target: no NaN, correlation > 0.90, T30 within 5%, 250 Hz/500 Hz band level
  within 1 dB before enabling it for the live low path.

### Performance

- Camera-ready target is a background solve, not audio-thread work.
- First implementation may use per-step interface kernels; a chunked or
  graph execution path follows only after parity.
- Low RIR solves may use a lower sample rate (e.g. 8 kHz) and resample to
  48 kHz because the band of interest ends at the LR4 521 Hz crossover; this
  is a documented approximation and must be A/B checked.

### Current implementation (2026-12-06)

- `ArdBoxDecomposer` greedily covers a connected air mask on block cells.
- `ArdBoxSceneBuilder` flood-fills the listener-connected air, samples box
  outer-wall materials, and builds a plan on a shared solver grid
  (`subCells` per block).
- `ArdBoxModel` ports the Python/CUDA single-box modal model with open
  interface faces.
- `ArdMultiBoxCudaSolver` runs the validated per-step GPU interface kernels
  with dynamic shared memory; `ard_multibox.ptx` was rebuilt with the 13.4
  compiler for the installed driver. Plans whose interface shared-memory
  requirement exceeds the device limit are rejected before launch instead of
  destroying the ARD context.
- `ArdMultiBoxWaveRirSolver` solves the low set at 4 kHz, normalizes the set
  to `NATIVE_PEAK`, and linearly resamples to 48 kHz for the R3 path.
- `/cinema_rir low ard` uses multibox only when the plan has more than one
  box; any failure falls back to the single-box ARD.
- Synthetic two-box vs single-box parity: `corr=0.951`.

Known limits at this checkpoint:
- per-step host loop; performance is acceptable only as a background solve;
- plan >2 boxes / y-z interfaces are implemented but not yet exercised in a
  real room;
- 4 kHz solve + linear resample must be A/B checked in game;
- no plan dump yet.

## 4. CUDA RT room detection

Landed 2026-12-06:
- `AcousticVoxelGrid.connectedAirOnly(listener)` seals air outside the
  listener-connected region as solid before RT/specular upload. The seal has
  `reflect=0`/`scatter=0`, so it absorbs rather than becoming a perfect
  mirror. This stops rays from entering adjacent rooms through doorways inside
  the RT margin.
- `AcousticRoom.acousticMin/Max` are the union of the ray box and fill, so a
  fill that stops at furniture no longer shrinks the modal/RT bounds.
- RT grid material lookup now uses the same voxel indexing everywhere.

2026-12-10 late/RT pass:
- RT trace now emits direction to the current (last) reflection point,
  not the first hit of the ray.
- `RT_MIN_ORDER=3`: order 1-2 no longer enter the late bins. The exact CPU
  early/diffuse path is kept until a real `RtEarlyField` exists.
- `LATE_RIR_FRAMES_SECONDS=2.50`; the matrix composer now receives the
  intended `0.05 s` onset and `0.05 s` fade instead of `0 / 0.02`.
- The live low path cancels the direct distance gain before mixing; the
  offline calibration reference does the same. Low RIRs already contain
  source-to-receiver propagation, so the previous `1/d` factor was a second
  distance attenuation.

Remaining:
- the large-grid fallback currently drops the room box; it should instead
  clamp around the listener while retaining the nearest walls;
- source/speaker changes and material updates need explicit grid
  invalidation tests;
- taps should be capped and sorted before publishing.

- Separate the ray box, connected-air fill, and RT voxel grid explicitly.
- Never let a fill that stops at furniture shrink the modal box.
- RT bounds must include listener, all active speakers, and the acoustic
  box; sources outside the grid must be rejected or the grid rebuilt.
- Materials and open boundaries come from the same voxel truth as the fill.
- Cache key includes room geometry, materials, scale, listener and speaker
  set; stale grids are a bug, not a performance feature.
- Tests: synthetic L-shape, multi-level ceiling, doorway, listener near a
  wall, source on a box boundary.

## 5. Specular, diffraction, directivity

P0 specular fixes landed on 2026-12-06:
- `CudaSpecularPath` now respects the `cinema.audio.cudaSpecular` opt-in;
- CPU first-order image-source reflections are always published; GPU only
  supplies orders 2-3;
- voxel material lookup uses the `(z*sizeY + y)*sizeX + x` layout and samples
  the solid side of the plane;
- path length is direct distance + relative delay, and all bounce materials
  are aggregated with `AcousticScattering.specularMaterial`;
- the upload cache keys on a plane/material/speaker fingerprint.
- horizontal directivity sign is fixed and covered by a test.

2026-12-10 review fixes:
- `rt_specular.cu` now emits the speaker index; `CudaSpecularSolver.Tap`
  carries it and `CudaSpecularPath` uses that speaker for path length,
  direct-flight delay and the bus key. Duplicate-channel speakers no longer
  collapse onto the first speaker's timing/key.
- `CudaSpecularPath.available()` no longer constructs and closes a solver on
  every reflection update.

Remaining specular work: directivity on GPU and RT NEE, A/B switch
propagation, tap caps, wall validation, stale docs.

- Specular: validate box/image-source parity, remove double distance gain,
  keep order 1-3 CUDA but reject paths through open interfaces incorrectly.
- Diffraction: start with a documented edge-diffraction model (BTMS/UTD
  approximation) driven by the same voxel room; expose on/off and a level
  trim. It must not be silently mixed into the late tail.
- Directivity: use the existing measured/profile data, apply the complex
  on/off-axis response at the speaker source, and keep a scalar trim separate.
  Do not double-apply directivity in early reflection taps.

## 6. Late reverb

Landed 2026-12-06:
- `LateRirPath` no longer bakes `rt:` taps into the base matrix and then
  adds the composer output that already contains those taps. This removes
  the +3..6 dB early-tail double-add.
- An empty bake no longer reports `ready()`; the exact reflection sources
  stay active instead of being replaced by a silent matrix.
- CPU early diffuse is restored until an `RtEarlyField` exists (the old
  switch disabled CPU early diffuse before any RT early field was produced).

Still to fix: low-path distance staging, late matrix gain, 1.5 s truncation,
tail onset at 0 s, no 250/500 Hz late bands, per-speaker RT identity, and
RT tap density. These change acoustic defaults and need A/B sign-off.

- Use ARD low RIR as the reference for decay, band shape and early/late
  overlap.
- Keep direct/early/late gains separate; no master-volume dependence.
- Validate late T30/EDT and 250/500 Hz band levels against ARD on the same
  snapshot.
- The late path must remain stable when RT is unavailable (fallback).

## 7. Validation log

| Date | Commit | Subsystem | Result |
| --- | --- | --- | --- |
| 2026-12-06 | `c883ab4` | checkpoint | preserved pre-overhaul state |
| 2026-12-06 | pending | multibox plan | 2-box synthetic L-shape cover + partial interface test |
| 2026-12-06 | pending | GPU multibox | 2-box vs single-box `corr=0.951` at 4 kHz test rate |
| 2026-12-06 | pending | specular P0 | opt-in gate, CPU order-1 restored, voxel material index, full path length, speaker fingerprint |
| 2026-12-06 | pending | directivity | fixed horizontal sign, added right/left regression test |
| 2026-12-06 | pending | RT grid | seals air outside listener-connected region; oversized room disables RT instead of tracing a cut box |
| 2026-12-06 | pending | early diffuse | CPU early field restored until a real RT early field exists |
| 2026-12-06 | pending | specular timing | GPU specular adds per-channel direct-flight delay |
| 2026-12-06 | pending | late reverb | removed duplicate RT-tap bake; empty bake no longer marks the matrix ready |
| 2026-12-06 | pending | RT state | GPU specular now publishes the mirror-state transition so RT accumulation can restart; disabled with late reverb off |
| 2026-12-10 | `bd8d727` | review fixes | sealed cells absorb (not perfect mirrors); kernel emits speaker index; GPU specular uses per-speaker timing/key; RT failure latch preserved; shared-memory precheck; availability check no longer creates/closes a solver |
| 2026-12-10 | `78e43a9` | review test | multibox rejects a plan above the device interface shared-memory budget |
| 2026-12-10 | `2470ff2` | RT/late pass | last-hit direction, RT late min order 3, 2.5 s matrix, 50 ms onset, low distance cancellation |
| 2026-12-10 | `2470ff2` | voxel/limits | fluid and unloaded cells opaque; specular output and host tap caps; live low distance cancellation |
