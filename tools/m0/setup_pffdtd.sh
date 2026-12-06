#!/usr/bin/env bash
# One-time PFFDTD setup for the Cinema M0 validation (Ubuntu/WSL2).
#
# Run inside Ubuntu, not PowerShell:
#   bash tools/m0/setup_pffdtd.sh
#
# What it does:
#   1. checks the NVIDIA GPU is visible inside WSL
#   2. installs build tools, HDF5 and the CUDA toolkit (if nvcc is missing)
#   3. clones PFFDTD and patches its Makefile for the GPU's compute capability
#      (the stock Makefile says sm_35, which CUDA 12/13 no longer supports)
#   4. builds the CPU and GPU engines
#   5. creates a lean Python venv with the packages PFFDTD actually needs
#
# It is idempotent: re-running skips what already exists.

set -euo pipefail

PFFDTD_DIR="${PFFDTD_DIR:-$HOME/pffdtd}"
VENV="${VENV:-$HOME/pffdtd-venv}"
CUDA_PKG="${CUDA_PKG:-cuda-toolkit-12-8}"
CUDA_FALLBACK_PKG="${CUDA_FALLBACK_PKG:-cuda-toolkit-13-0}"
REPO_URL="${REPO_URL:-https://github.com/bsxfun/pffdtd.git}"

say() {
    printf '\n== %s ==\n' "$*"
}

die() {
    printf 'error: %s\n' "$*" >&2
    exit 1
}

if [[ "$(id -u)" -eq 0 ]]; then
    die "run as your normal user; the script uses sudo where needed"
fi

if ! grep -qi microsoft /proc/version 2>/dev/null; then
    printf 'note: this does not look like WSL; continuing on native Linux.\n'
fi

say "GPU check"
if ! command -v nvidia-smi >/dev/null 2>&1; then
    die "nvidia-smi is missing. On WSL, install the Windows NVIDIA driver and reboot; do not install a Linux display driver inside WSL."
fi
nvidia-smi -L
nvidia-smi --query-gpu=name,memory.total,driver_version,compute_cap --format=csv

say "apt packages"
sudo apt-get update
sudo apt-get install -y --no-install-recommends \
    build-essential git curl ca-certificates \
    python3 python3-venv python3-pip \
    libhdf5-dev

# PFFDTD's Makefile hardcodes the Ubuntu serial HDF5 paths. Keep them
# available if a future image changes the default.
if [[ ! -e /usr/include/hdf5/serial ]]; then
    printf 'warning: /usr/include/hdf5/serial not found; check libhdf5-dev layout.\n'
fi

say "CUDA toolkit"
export PATH="/usr/local/cuda/bin:${PATH}"
if ! command -v nvcc >/dev/null 2>&1; then
    tmp="$(mktemp -d)"
    keyring="$tmp/cuda-keyring_1.1-1_all.deb"
    curl -fsSL -o "$keyring" \
        "https://developer.download.nvidia.com/compute/cuda/repos/wsl-ubuntu/x86_64/cuda-keyring_1.1-1_all.deb"
    sudo dpkg -i "$keyring"
    rm -rf "$tmp"
    sudo apt-get update
    if ! sudo apt-get install -y "$CUDA_PKG"; then
        printf 'warning: %s not available, trying %s\n' "$CUDA_PKG" "$CUDA_FALLBACK_PKG"
        sudo apt-get install -y "$CUDA_FALLBACK_PKG"
    fi
else
    printf 'nvcc already present: '
    nvcc --version | tail -n 1
fi

# The cuda-toolkit metapackage does not always create /usr/local/cuda.
CUDA_BIN=""
for candidate in /usr/local/cuda/bin /usr/local/cuda-*/bin; do
    if [[ -x "$candidate/nvcc" ]]; then
        CUDA_BIN="$candidate"
        break
    fi
done
if [[ -n "$CUDA_BIN" ]]; then
    export PATH="$CUDA_BIN:${PATH}"
fi
if ! command -v nvcc >/dev/null 2>&1; then
    die "nvcc still missing after installation; see docs/design/M0-PFFDTD-VALIDATION.md"
fi
printf 'nvcc: %s\n' "$(command -v nvcc)"
if [[ -n "$CUDA_BIN" ]] && ! grep -qF "$CUDA_BIN" "$HOME/.bashrc" 2>/dev/null; then
    printf '\nexport PATH=%s:$PATH\n' "$CUDA_BIN" >> "$HOME/.bashrc"
fi

say "PFFDTD checkout"
if [[ ! -d "$PFFDTD_DIR/.git" ]]; then
    git clone "$REPO_URL" "$PFFDTD_DIR"
else
    git -C "$PFFDTD_DIR" pull --ff-only || true
fi
cd "$PFFDTD_DIR"

say "patch PFFDTD for modern NumPy / Windows"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
python3 "$SCRIPT_DIR/patch_pffdtd.py" --pffdtd "$PFFDTD_DIR"

say "patch compute capability"
CAP="$(nvidia-smi --query-gpu=compute_cap --format=csv,noheader 2>/dev/null | head -n1 | tr -d ' .' || true)"
if [[ -z "${CAP}" ]]; then
    CAP=120
    printf 'warning: could not query compute capability, assuming sm_120\n'
fi
printf 'using -arch=sm_%s (was sm_35 in the stock Makefile)\n' "$CAP"
sed -i -E "s/-arch=sm_[0-9]+/-arch=sm_${CAP}/g" c_cuda/Makefile
grep -n -- '-arch=sm_' c_cuda/Makefile || true

say "build engines"
make -C c_cuda clean >/dev/null 2>&1 || true
make -C c_cuda cpu
if make -C c_cuda gpu; then
    printf 'GPU engine: %s\n' "$PFFDTD_DIR/c_cuda/fdtd_main_gpu_single.x"
else
    printf 'warning: GPU build failed; the CPU engine is still usable for M0.\n'
    printf 'Re-run this script after fixing the CUDA error, or run with --fmax lower.\n'
fi

say "python environment"
if [[ ! -x "$VENV/bin/python" ]]; then
    python3 -m venv "$VENV"
fi
# shellcheck disable=SC1091
source "$VENV/bin/activate"
export MPLBACKEND=Agg
if ! grep -q 'MPLBACKEND=Agg' "$HOME/.bashrc" 2>/dev/null; then
    printf '\nexport MPLBACKEND=Agg\n' >> "$HOME/.bashrc"
fi
python -m pip install --upgrade pip wheel >/dev/null
# mayavi/vtk/polyscope are only needed for draw_vox=True; M0 runs headless.
# PFFDTD (2021) still uses np.float_/np.float, which NumPy 2 removed, so pin
# the last NumPy 1.x line and matching wheels instead of "upgrading".
python -m pip install \
    "numpy==1.26.4" "scipy==1.13.1" "h5py==3.11.0" "numba==0.60.0" \
    "matplotlib==3.9.2" "resampy==0.4.3" "memory_profiler>=0.61" \
    "tqdm>=4.64" "psutil>=5.9"

say "import check"
python - <<'PY'
import h5py, numba, numpy, scipy, matplotlib, resampy
print("numpy", numpy.__version__)
print("scipy", scipy.__version__)
print("numba", numba.__version__)
print("h5py", h5py.__version__)
PY

say "PFFDTD smoke test"
PYTHONPATH="$PFFDTD_DIR/python" python - <<'PY'
import pathlib
import tempfile
import numpy as np
from materials.adm_funcs import fit_to_Sabs_oct_11
with tempfile.TemporaryDirectory() as folder:
    fit_to_Sabs_oct_11(np.full(11, 0.5), filename=pathlib.Path(folder) / "smoke.h5")
import sim_setup  # imports the voxelizer and FDTD modules
print("PFFDTD imports and material fit OK")
PY

say "done"
printf 'PFFDTD_HOME=%s\n' "$PFFDTD_DIR"
printf 'venv: source %s/bin/activate\n' "$VENV"
ls -l "$PFFDTD_DIR"/c_cuda/*.x 2>/dev/null || true
cat <<EOF

Next steps:
  1. source $VENV/bin/activate
  2. export PFFDTD_HOME=$PFFDTD_DIR
  3. copy the Cinema M0 bundle into WSL, for example:
       mkdir -p ~/m0
       cp -r "/mnt/c/Users/Whuch/Documents/我的文档/Minecraftmods_dev/run/cinema-m0/room-..." ~/m0/
       cp "/mnt/c/Users/Whuch/Documents/我的文档/Minecraftmods_dev/run/cinema-ir/ir-....wav" ~/m0/
  4. python3 tools/m0/m0_pffdtd.py --bundle ~/m0/room-... --fmax 800 --ppw 5
  5. run the engine and post-process commands printed by that script
  6. python3 tools/m0/assemble.py --bundle ~/m0/room-... \
       --measured ~/m0/ir-....wav --fc 800
EOF
