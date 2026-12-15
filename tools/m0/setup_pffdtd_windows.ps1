# One-time native-Windows setup for the Cinema M0 validation (CPU only).
#
# Run from a normal PowerShell (no administrator rights needed):
#   powershell -ExecutionPolicy Bypass -File tools\m0\setup_pffdtd_windows.ps1
#
# This installs a conda environment, clones PFFDTD, applies the Windows/NumPy
# compatibility patches, and smoke-tests the Python engine.  It does NOT need
# WSL, Linux or CUDA.  The trade-off is speed: see
# docs/acoustics/stages/M0-PFFDTD-VALIDATION.md.

$ErrorActionPreference = "Stop"

$RepoRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$Conda = Join-Path $env:USERPROFILE "anaconda3\Scripts\conda.exe"
$EnvName = "pffdtd"
$PffdtdDir = Join-Path $env:USERPROFILE "pffdtd"
$PatchScript = Join-Path $RepoRoot "tools\m0\patch_pffdtd.py"

if (-not (Test-Path $Conda)) {
    Write-Error "conda not found at $Conda; install Miniconda/Anaconda first."
}

Write-Host "== Cinema M0: native Windows CPU setup =="
Write-Host "conda : $Conda"
Write-Host "env   : $EnvName"
Write-Host "PFFDTD: $PffdtdDir"
Write-Host ""

Write-Host "Checking conda environment..."
& $Conda run -n $EnvName python -c "print('env ok')" 2>$null
if ($LASTEXITCODE -ne 0) {
    Write-Host "Creating conda environment (one-time, a few minutes)..."
    & $Conda create -y -n $EnvName -c conda-forge `
        python=3.12 "numpy=1.26.4" "scipy=1.13.1" h5py "numba=0.60.0" `
        matplotlib resampy tqdm psutil memory_profiler
    if ($LASTEXITCODE -ne 0) {
        Write-Error "conda environment creation failed."
    }
} else {
    Write-Host "Environment already exists."
}

if (-not (Test-Path (Join-Path $PffdtdDir "python\sim_setup.py"))) {
    Write-Host "Cloning PFFDTD (GitHub can be slow; this is a 8 MB repo)..."
    git clone --depth 1 https://github.com/bsxfun/pffdtd.git $PffdtdDir
    if ($LASTEXITCODE -ne 0) {
        Write-Error "git clone failed; retry or use the WSL path."
    }
} else {
    Write-Host "PFFDTD checkout already exists."
}

Write-Host "Applying PFFDTD compatibility patches (NumPy + Windows shared memory)..."
& $Conda run -n $EnvName python $PatchScript --pffdtd $PffdtdDir
if ($LASTEXITCODE -ne 0) {
    Write-Error "PFFDTD patch failed."
}

Write-Host "Running smoke test (imports + BLAS matmul + sim_setup)..."
$smoke = @"
import sys
sys.path.insert(0, r'$PffdtdDir\python')
import numpy as np
print('numpy', np.__version__)
print(np.eye(3) @ np.eye(3))
import sim_setup
print('PFFDTD native setup OK')
"@
& $Conda run -n $EnvName python -c $smoke
if ($LASTEXITCODE -ne 0) {
    Write-Error "smoke test failed."
}

Write-Host ""
Write-Host "Done."
Write-Host "Always run the scripts through 'conda run -n pffdtd', not python.exe"
Write-Host "directly: the conda environment also provides the BLAS/OpenMP DLL path."
Write-Host ""
Write-Host "Next: export a bundle in game (/cinema_m0 export room, /cinema_ir 3), then:"
Write-Host ""
Write-Host "  conda run -n pffdtd python tools\m0\m0_pffdtd.py --bundle <bundle> --pffdtd $PffdtdDir --engine cpu-python --fmax 500 --ppw 6 --duration 2.0 --nprocs 1"
Write-Host ""
Write-Host "Run the engine/post-process commands it prints, then:"
Write-Host ""
Write-Host "  conda run -n pffdtd python tools\m0\assemble.py --bundle <bundle> --fc 500"
