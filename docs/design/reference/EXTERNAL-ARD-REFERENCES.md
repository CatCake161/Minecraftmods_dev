# External ARD / multibox references

Date: 2026-12-06. This file records what was found online, its license, and
what we are allowed to reuse. It is deliberately separate from the
implementation notes so the provenance stays auditable.

## 1. Repositories

### thecodeboss/AcousticSimulator

- URL: https://github.com/thecodeboss/AcousticSimulator
- License: MIT
- Content: C++/FFTW ARD, rectangular decomposition, 6th-order interface,
  PML; the authored scenes are 2.5D (constant depth), but the data
  structures and interface code are 3D.
- Use: **port/reference allowed** under MIT with attribution. This is the
  primary reference for the decomposition and interface operator.

### jinnsjj/ARD-simulator

- URL: https://github.com/jinnsjj/ARD-simulator
- License: none declared on GitHub
- Content: a C++/FFTW/OpenGL variant of the same ARD family, 2.5D scenes,
  explicit PML and interface forcing.
- Use: **reference only**; do not copy code without permission. The public
  paper and equations can still be used.

### TheComet/wavesim

- URL: https://github.com/TheComet/wavesim
- License: Apache-2.0
- Content: 3D mesh/voxel decomposition is implemented; the ARD time loop in
  `simulation_ard.c` is commented out/incomplete.
- Use: decomposition ideas and Apache-licensed code may be reused with
  attribution; it is not a working solver.

### jotachango/adaptive-boxes-gpu

- URL: https://github.com/jotachango/adaptive-boxes-gpu
- License: none declared on GitHub
- Content: CUDA 2D rectangular decomposition for ARD preprocessing.
- Use: algorithm reference only. Our 3D cover is implemented independently.

### GPU-ARD / MPARD papers

- N. Raghuvanshi, R. Narain, M. C. Lin, *Efficient and Accurate Sound
  Propagation Using Adaptive Rectangular Decomposition*, IEEE TVCG 2009.
- R. Mehra et al., *An efficient GPU-based time domain solver for the
  acoustic wave equation*, Applied Acoustics 2012.
- N. Morales et al., *MPARD: A high-frequency wave-based acoustic solver
  for very large compute clusters*, Applied Acoustics 2017.
- No public solver source was found for the GPU/MPARD variants.

## 2. What we reuse

- The 6-cell ghost interface stencil and the pressure/velocity correction
  formulation (implemented independently in `ard_multibox.cu`).
- Greedy maximal-rectangle cover and merge ideas (implemented
  independently in `ArdBoxDecomposer`).
- Physical validation cases (single box split into 2/3 boxes).

## 3. What we do not reuse

- No copied code from unlicensed repositories.
- No PML layer in the runtime path yet. The current multibox interface is
  embedded in the room air box; outer walls use H5 absorption or uniform
  RT60. A PML layer can be added later if the boundary reflection from the
  truncated modal box is measurable.
- No 2.5D scene assumptions from the reference projects.

## 4. Current local evidence

- `ArdMultiBoxCudaSolverTest`: 2-box x split vs single box, 4 kHz test rate,
  `corr=0.951`.
- `ArdMultiBoxCudaSolverTest`: y split transmits through a vertical
  interface (finite, non-zero IR).
- `ArdBoxDecomposerTest`: L-shape cover, partial face, thin-box rejection.
