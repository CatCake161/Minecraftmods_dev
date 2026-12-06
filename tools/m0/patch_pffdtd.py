#!/usr/bin/env python3
"""Apply the Windows/modern-NumPy compatibility patches to a PFFDTD checkout.

PFFDTD (2021) assumes Linux and NumPy < 1.24:

* ``np.float`` / ``np.float_`` / ``np.bool8`` were removed;
* its veto voxelizer closes a ``SharedMemory`` mmap while NumPy views still
  exist, which raises ``BufferError`` on Windows.

This script is intentionally textual and idempotent.  It is used by
``setup_pffdtd.sh`` (WSL/Linux) and ``setup_pffdtd_windows.ps1``.

Usage:
    python tools/m0/patch_pffdtd.py --pffdtd C:\\Users\\you\\pffdtd
"""

from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path


def replace_once(path: Path, old: str, new: str, label: str) -> str:
    text = path.read_text(encoding="utf-8")
    if new in text:
        return f"{label}: already patched"
    if old not in text:
        raise SystemExit(f"{label}: expected text not found in {path}; "
                         "PFFDTD may have changed")
    path.write_text(text.replace(old, new, 1), encoding="utf-8")
    return f"{label}: patched"


def patch_numpy(path: Path) -> list[str]:
    text = path.read_text(encoding="utf-8")
    original = text
    text = text.replace("np.float_", "np.float64")
    text = text.replace("np.bool8", "np.bool_")
    text = re.sub(r"np\.float([^0-9A-Za-z_]|$)", r"float\1", text)
    if text != original:
        path.write_text(text, encoding="utf-8")
        return [f"{path.name}: modern NumPy aliases"]
    return []


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--pffdtd", required=True, type=Path,
                        help="PFFDTD checkout root")
    args = parser.parse_args()
    python_dir = args.pffdtd.resolve() / "python"
    if not (python_dir / "sim_setup.py").exists():
        raise SystemExit(f"not a PFFDTD checkout: {args.pffdtd}")

    changes: list[str] = []
    for path in python_dir.rglob("*.py"):
        changes.extend(patch_numpy(path))

    vox_base = python_dir / "voxelizer" / "vox_grid_base.py"
    changes.append(replace_once(
        vox_base,
        """            #create shared memory
            Ntris_vox_shm = shared_memory.SharedMemory(create=True,size=Nvox*np.dtype(np.int64).itemsize)
            Ntris_vox = np.frombuffer(Ntris_vox_shm.buf, dtype=np.int64)
            #alternative syntax
            #Ntris_vox = np.ndarray((Nvox,), dtype=np.int64, buffer=Ntris_vox_shm.buf)

            #use as buffer view to np array
            N_tribox_tests_shm = shared_memory.SharedMemory(create=True,size=Nvox*np.dtype(np.int64).itemsize)
            N_tribox_tests = np.frombuffer(N_tribox_tests_shm.buf, dtype=np.int64)
""",
        """            # Nprocs==1 on Windows cannot close an mmap while NumPy views
            # still exist, so use plain arrays for the single-process path.
            if Nprocs == 1:
                Ntris_vox = np.zeros(Nvox, dtype=np.int64)
                N_tribox_tests = np.zeros(Nvox, dtype=np.int64)
            else:
                #create shared memory
                Ntris_vox_shm = shared_memory.SharedMemory(create=True,size=Nvox*np.dtype(np.int64).itemsize)
                Ntris_vox = np.frombuffer(Ntris_vox_shm.buf, dtype=np.int64)

                #use as buffer view to np array
                N_tribox_tests_shm = shared_memory.SharedMemory(create=True,size=Nvox*np.dtype(np.int64).itemsize)
                N_tribox_tests = np.frombuffer(N_tribox_tests_shm.buf, dtype=np.int64)
""",
        "vox_grid_base: single-process arrays"))

    changes.append(replace_once(
        vox_base,
        """            #cleanup shared memory
            Ntris_vox_shm.close()
            Ntris_vox_shm.unlink()

            N_tribox_tests_shm.close()
            N_tribox_tests_shm.unlink()
""",
        """            #cleanup shared memory
            if Nprocs > 1:
                del Ntris_vox, N_tribox_tests
                Ntris_vox_shm.close()
                Ntris_vox_shm.unlink()

                N_tribox_tests_shm.close()
                N_tribox_tests_shm.unlink()
""",
        "vox_grid_base: guarded cleanup"))

    vox_scene = python_dir / "voxelizer" / "vox_scene.py"
    changes.append(replace_once(
        vox_scene,
        """        #set up shared memory
        Nb_proc_shm = shared_memory.SharedMemory(create=True,size=Nprocs*np.dtype(np.int64).itemsize)
        Nb_proc = np.frombuffer(Nb_proc_shm.buf,dtype=np.int64)
        Nb_proc[:] = 0 
""",
        """        #set up shared memory
        if Nprocs == 1:
            Nb_proc = np.zeros(1, dtype=np.int64)
        else:
            Nb_proc_shm = shared_memory.SharedMemory(create=True,size=Nprocs*np.dtype(np.int64).itemsize)
            Nb_proc = np.frombuffer(Nb_proc_shm.buf,dtype=np.int64)
        Nb_proc[:] = 0
""",
        "vox_scene: single-process counters"))

    changes.append(replace_once(
        vox_scene,
        """        Nb_proc_shm.close()
        Nb_proc_shm.unlink()
""",
        """        if Nprocs > 1:
            del Nb_proc
            Nb_proc_shm.close()
            Nb_proc_shm.unlink()
""",
        "vox_scene: guarded cleanup"))

    for change in changes:
        print(change)
    print("PFFDTD compatibility patches applied")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
