package com.example.cinema.client.media.audio.rir;

import java.nio.file.Path;

/**
 * R3a offline FDTD solver.
 *
 * <p>Today this is a thin wrapper over {@link PrecomputedWaveRirSolver}: the
 * PFFDTD run happens outside the client, and the resulting per-source WAV is
 * loaded here. R3b can replace the delegate with an in-process/background
 * PFFDTD invocation without changing the {@link WaveRirSolver} contract.
 */
public final class FdtdWaveRirSolver implements WaveRirSolver {
	private final PrecomputedWaveRirSolver delegate;

	public FdtdWaveRirSolver(Path wav) {
		this.delegate = new PrecomputedWaveRirSolver(wav);
	}

	@Override
	public SpatialRir solve(RirRequest request) {
		return delegate.solve(request);
	}

	@Override
	public String id() {
		return "fdtd-offline:" + delegate.file().getFileName();
	}

	@Override
	public boolean available() {
		return delegate.available();
	}
}
