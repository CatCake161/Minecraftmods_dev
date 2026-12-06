#!/usr/bin/env python3
"""Prepare and run the M0 PFFDTD validation for a Cinema export bundle.

The Cinema client writes a bundle under ``<game>/cinema-m0/<name>-<stamp>/``
(``/cinema_m0 export``).  This script turns that bundle into a PFFDTD
simulation, using the material table and the triangle model in the bundle.

It must run on the machine that has PFFDTD and its Python environment
(``numpy``, ``scipy``, ``numba``, ``h5py``).  The CUDA engine is Linux/WSL
only; ``--engine cpu-python`` uses PFFDTD's numba engine, which also runs
natively on Windows (slower, Cartesian grid).

Typical use::

    # Linux/WSL + CUDA
    python3 tools/m0/m0_pffdtd.py --bundle /path/to/bundle \
        --pffdtd ~/src/pffdtd --fmax 800 --ppw 5 --duration 2.5

    # native Windows, CPU only
    conda run -n pffdtd python tools/m0/m0_pffdtd.py \
        --bundle <bundle> --pffdtd %USERPROFILE%\\pffdtd \
        --engine cpu-python --fmax 500 --ppw 6 --duration 2.0 --nprocs 1

The script only writes inside the bundle (``materials/``, ``sim/srcN/``,
``pffdtd/run-info.json``).  It never modifies PFFDTD.
"""

from __future__ import annotations

import argparse
import json
import math
import os
import re
import shutil
import sys
from pathlib import Path


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=__doc__,
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--bundle", required=True, type=Path,
                        help="Cinema M0 bundle directory")
    parser.add_argument("--pffdtd", type=Path,
                        default=Path(os.environ["PFFDTD_HOME"])
                        if os.environ.get("PFFDTD_HOME") else None,
                        help="PFFDTD checkout (or set PFFDTD_HOME)")
    parser.add_argument("--fmax", type=float, default=800.0,
                        help="highest simulated frequency in Hz (default 800)")
    parser.add_argument("--ppw", type=float, default=None,
                        help="points per wavelength; default 5 (CUDA/FCC) "
                             "or 7 (CPU/Cartesian)")
    parser.add_argument("--duration", type=float, default=2.5,
                        help="simulation duration in seconds (default 2.5)")
    parser.add_argument("--source", type=int, default=1,
                        help="1-based source index in pffdtd/model.json")
    parser.add_argument("--tc", type=float, default=20.0,
                        help="air temperature in Celsius (default 20)")
    parser.add_argument("--rh", type=float, default=50.0,
                        help="relative humidity in %% (default 50)")
    parser.add_argument("--engine", choices=("cuda", "cpu-python"),
                        default="cuda",
                        help="cuda = C/CUDA engine (Linux/WSL); "
                             "cpu-python = PFFDTD's numba engine (native "
                             "Windows works, slower)")
    parser.add_argument("--cartesian", action="store_true",
                        help="use the 7-point Cartesian scheme instead of FCC")
    parser.add_argument("--nprocs", type=int, default=0,
                        help="voxelizer processes; cpu-python defaults to 1 "
                             "(avoids Windows multiprocessing)")
    parser.add_argument("--threads", type=int, default=0,
                        help="numba threads for cpu-python; default is min(8, cores-2)")
    parser.add_argument("--materials-only", action="store_true",
                        help="generate material .h5 files but do not run sim_setup")
    parser.add_argument("--force", action="store_true",
                        help="regenerate material .h5 files that already exist")
    parser.add_argument("--dry-run", action="store_true",
                        help="print the plan and estimated resources, do nothing")
    return parser.parse_args()


def load_json(path: Path) -> dict:
    with path.open("r", encoding="utf-8") as handle:
        return json.load(handle)


def check_bundle(bundle: Path) -> tuple[dict, dict, dict]:
    scene_file = bundle / "scene.json"
    model_file = bundle / "pffdtd" / "model.json"
    materials_file = bundle / "pffdtd" / "materials.json"
    for path in (scene_file, model_file, materials_file):
        if not path.exists():
            raise SystemExit(f"missing bundle file: {path}")
    scene = load_json(scene_file)
    model = load_json(model_file)
    materials = load_json(materials_file)
    if scene.get("format") != "cinema-m0-scene/1":
        raise SystemExit(f"unsupported scene format: {scene.get('format')}")
    if not model.get("mats_hash"):
        raise SystemExit("pffdtd/model.json has no materials")
    if not model.get("sources"):
        raise SystemExit("pffdtd/model.json has no sources")
    return scene, model, materials


def model_bounds(model: dict) -> tuple[list[float], list[float]]:
    points = []
    for material in model["mats_hash"].values():
        points.extend(material["pts"])
    if not points:
        raise SystemExit("model has no triangle points")
    low = [min(p[i] for p in points) for i in range(3)]
    high = [max(p[i] for p in points) for i in range(3)]
    return low, high


def estimate_grid(model: dict, fmax: float, ppw: float, tc: float,
                  engine: str = "cuda") -> dict:
    c = 331.3 + 0.606 * tc
    h = c / (fmax * ppw)
    low, high = model_bounds(model)
    # PFFDTD adds a 3.5-cell offset around the model bounds.
    dims = [int(math.ceil((high[i] - low[i]) / h)) + 7 for i in range(3)]
    cells = dims[0] * dims[1] * dims[2]
    # FCC single precision is compact; the Python engine keeps several
    # float64 fields per cell.
    bytes_per_cell = 16 if engine == "cuda" else 80
    return {
        "soundSpeed": c,
        "stepMeters": h,
        "grid": dims,
        "cells": cells,
        "roughMemoryGB": cells * bytes_per_cell / 1e9,
    }


def prepare_pffdtd(pffdtd: Path) -> None:
    python_dir = pffdtd / "python"
    if not (python_dir / "sim_setup.py").exists():
        raise SystemExit(f"not a PFFDTD checkout (missing {python_dir / 'sim_setup.py'})")
    sys.path.insert(0, str(python_dir))


def write_materials(bundle: Path, model: dict, materials: dict,
                    force: bool) -> dict[str, str]:
    try:
        import numpy as np
        from materials.adm_funcs import fit_to_Sabs_oct_11
    except ImportError as error:
        raise SystemExit(
            "cannot import PFFDTD material tools; run this script inside the "
            "PFFDTD conda environment (numpy/scipy/h5py required): "
            f"{error}") from error

    folder = bundle / "materials"
    folder.mkdir(exist_ok=True)
    files: dict[str, str] = {}
    table = materials.get("materials", {})
    used_names: set[str] = set()

    def safe_filename(name: str) -> str:
        base = re.sub(r"[^A-Za-z0-9_.-]+", "_", name).strip("._")
        if not base:
            base = "material"
        candidate = base
        suffix = 2
        while candidate in used_names:
            candidate = f"{base}_{suffix}"
            suffix += 1
        used_names.add(candidate)
        return candidate

    for name in model["mats_hash"]:
        entry = table.get(name)
        if entry is None:
            raise SystemExit(f"material {name!r} is in the model but not in "
                             "pffdtd/materials.json")
        absorption = entry.get("absorption11")
        if not absorption or len(absorption) != 11:
            raise SystemExit(f"material {name!r} has no 11-band absorption")
        values = np.array([max(0.0, min(0.999, float(v)))
                           for v in absorption], dtype=np.float64)
        target = folder / f"{safe_filename(name)}.h5"
        files[name] = target.name
        if target.exists() and not force:
            continue
        # fit_to_Sabs_oct_11 expects Path-like filenames.
        fit_to_Sabs_oct_11(values, filename=target, plot=False)
    return files


def engine_command(pffdtd: Path, cartesian: bool) -> Path:
    name = "fdtd_main_cpu_double.x" if cartesian else "fdtd_main_gpu_single.x"
    return pffdtd / "c_cuda" / name


def python_prefix() -> str:
    """Command prefix that also works without an activated conda env.

    On Windows the conda environment's ``Library\\bin`` must be on PATH for
    NumPy's BLAS to load, so the safe form is ``conda run -n <env>``.
    """
    if os.name != "nt":
        return f'"{sys.executable}"'
    executable = Path(sys.executable)
    if executable.parent.parent.name == "envs":
        env = executable.parent.name
    else:
        env = os.environ.get("CONDA_DEFAULT_ENV") or "base"
    return f"conda run -n {env}"


def main() -> int:
    args = parse_args()
    bundle = args.bundle.resolve()
    scene, model, materials = check_bundle(bundle)
    sources = model["sources"]
    if not 1 <= args.source <= len(sources):
        raise SystemExit(f"--source must be 1..{len(sources)}")
    ppw = args.ppw if args.ppw else (5.0 if args.engine == "cuda" else 7.0)
    cartesian = args.engine == "cpu-python" or args.cartesian
    estimate = estimate_grid(model, args.fmax, ppw, args.tc, args.engine)
    source = sources[args.source - 1]
    print(f"bundle      : {bundle}")
    print(f"model       : {len(model['mats_hash'])} materials, "
          f"{len(sources)} sources, {len(model['receivers'])} receivers")
    print(f"source      : #{args.source} {source.get('name', '')} "
          f"xyz={source['xyz']}")
    print(f"engine      : {args.engine}")
    print(f"fmax / PPW  : {args.fmax:g} Hz / {ppw:g} "
          f"({'Cartesian' if cartesian else 'FCC'})")
    print(f"grid step   : {estimate['stepMeters'] * 1000:.1f} mm")
    print(f"grid size   : {estimate['grid'][0]} x {estimate['grid'][1]} x "
          f"{estimate['grid'][2]} = {estimate['cells']:,} cells")
    kind = "float64, CPU" if args.engine == "cpu-python" else "single precision, FCC"
    print(f"rough memory: ~{estimate['roughMemoryGB']:.2f} GB ({kind})")

    if args.dry_run:
        return 0

    if args.pffdtd is None:
        raise SystemExit("--pffdtd (or PFFDTD_HOME) is required")
    pffdtd = args.pffdtd.resolve()
    prepare_pffdtd(pffdtd)

    files = write_materials(bundle, model, materials, args.force)
    print(f"materials   : {len(files)} .h5 files in {bundle / 'materials'}")
    if args.materials_only:
        return 0

    from sim_setup import sim_setup

    sim_folder = bundle / "sim" / f"src{args.source}"
    if sim_folder.exists() and any(sim_folder.iterdir()):
        if not args.force:
            raise SystemExit(f"{sim_folder} already has data; pass --force to "
                             "overwrite (PFFDTD setup files will be replaced)")
        shutil.rmtree(sim_folder)
    sim_folder.mkdir(parents=True, exist_ok=True)
    nprocs = args.nprocs if args.nprocs > 0 else (
        1 if args.engine == "cpu-python" else None)
    if args.engine == "cpu-python" and not args.cartesian:
        print("note        : the Python engine uses the Cartesian/CCP grid; "
              "FCC is not available there")
    sim_setup(
        model_json_file=str(bundle / "pffdtd" / "model.json"),
        mat_folder=str(bundle / "materials"),
        mat_files_dict=files,
        source_num=args.source,
        insig_type="impulse",
        diff_source=True,
        duration=args.duration,
        Tc=args.tc,
        rh=args.rh,
        fcc_flag=not cartesian,
        PPW=ppw,
        fmax=args.fmax,
        save_folder=str(sim_folder),
        save_folder_gpu=str(sim_folder) if args.engine == "cuda" else None,
        Nprocs=nprocs,
        compress=0,
    )

    python = python_prefix()
    if os.name == "nt":
        postprocess = (
            f'{python} --cwd "{pffdtd / "python"}" --live-stream python '
            f'-m fdtd.process_outputs '
            f'--data_dir="{sim_folder}" --fcut_lowpass {args.fmax:g} '
            f'--N_order_lowpass 8 --symmetric_lowpass --fcut_lowcut 10 '
            f'--N_order_lowcut 4 --air_abs_filter stokes --save_wav'
        )
    else:
        postprocess = (
            f'cd "{pffdtd / "python"}" && {python} -m fdtd.process_outputs '
            f'--data_dir="{sim_folder}" --fcut_lowpass {args.fmax:g} '
            f'--N_order_lowpass 8 --symmetric_lowpass --fcut_lowcut 10 '
            f'--N_order_lowcut 4 --air_abs_filter stokes --save_wav'
        )
    threads = None
    if args.engine == "cpu-python":
        threads = args.threads if args.threads > 0 else max(
            1, min(8, (os.cpu_count() or 8) - 2))
        if os.name == "nt":
            engine_run = (
                f'{python} --cwd "{pffdtd / "python"}" --live-stream python '
                f'-m fdtd.sim_fdtd '
                f'--data_dir="{sim_folder}" --nthreads {threads}')
        else:
            engine_run = (
                f'cd "{pffdtd / "python"}" && {python} -m fdtd.sim_fdtd '
                f'--data_dir="{sim_folder}" --nthreads {threads}')
    else:
        engine_path = engine_command(pffdtd, args.cartesian)
        engine_run = f'cd "{sim_folder}" && "{engine_path}"'
    info = {
        "bundle": str(bundle),
        "pffdtd": str(pffdtd),
        "engine": args.engine,
        "nprocs": nprocs,
        "threads": threads,
        "source": args.source,
        "sourceName": source.get("name", ""),
        "fmax": args.fmax,
        "ppw": ppw,
        "duration": args.duration,
        "cartesian": cartesian,
        "estimate": estimate,
        "engineCommand": engine_run,
        "postprocessCommand": postprocess,
    }
    (bundle / "pffdtd" / "run-info.json").write_text(
        json.dumps(info, indent=2), encoding="utf-8")

    print()
    print("setup done. Run the engine:")
    print(f"  {engine_run}")
    print()
    print("then post-process to 48 kHz RIR WAVs:")
    print(f"  {postprocess}")
    print()
    print("then stitch with the measured high-frequency IR:")
    assemble_script = Path(__file__).resolve().with_name("assemble.py")
    assemble_python = f"{python} python" if os.name == "nt" else python
    print(f'  {assemble_python} "{assemble_script}" --bundle "{bundle}" '
          f'--fdtd "{sim_folder / "R001_out_normalised.wav"}" '
          f'--measured "<game>/cinema-ir/ir-YYYYMMDD-HHMMSS.wav" '
          f'--fc {min(args.fmax, 1200):g}')
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
