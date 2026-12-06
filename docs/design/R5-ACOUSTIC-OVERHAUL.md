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

## 4. CUDA RT room detection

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

- Specular: validate box/image-source parity, remove double distance gain,
  keep order 1-3 CUDA but reject paths through open interfaces incorrectly.
- Diffraction: start with a documented edge-diffraction model (BTMS/UTD
  approximation) driven by the same voxel room; expose on/off and a level
  trim. It must not be silently mixed into the late tail.
- Directivity: use the existing measured/profile data, apply the complex
  on/off-axis response at the speaker source, and keep a scalar trim separate.
  Do not double-apply directivity in early reflection taps.

## 6. Late reverb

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
