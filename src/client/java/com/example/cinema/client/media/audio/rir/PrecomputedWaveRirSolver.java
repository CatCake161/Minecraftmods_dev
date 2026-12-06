package com.example.cinema.client.media.audio.rir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Offline bridge: exposes a precomputed FDTD/hybrid WAV as a
 * {@link WaveRirSolver}.
 *
 * <p>This is the R3a path: M0 (or a future offline exporter) writes the low RIR;
 * the game loads it by path. It deliberately does not run PFFDTD inside the
 * client. A single-channel WAV is valid for the FL single-source demo; the
 * eventual per-speaker path will load one WAV per output channel.
 */
public final class PrecomputedWaveRirSolver implements WaveRirSolver {
	private final Path file;
	private volatile RirWavReader.Result cached;
	private volatile long cachedMillis = Long.MIN_VALUE;

	public PrecomputedWaveRirSolver(Path file) {
		this.file = file == null ? null : file.toAbsolutePath().normalize();
	}

	public Path file() {
		return file;
	}

	@Override
	public SpatialRir solve(RirRequest request) {
		if (file == null || !Files.isRegularFile(file)) {
			throw new IllegalStateException("precomputed RIR not found: " + file);
		}
		RirWavReader.Result result = load();
		if (result.sampleRate() != request.sampleRate()) {
			throw new IllegalArgumentException("RIR sample rate " +
				result.sampleRate() + " does not match request " +
				request.sampleRate());
		}
		return new SpatialRir(result.sampleRate(), result.channels(),
			result.samples(), 0.0, result.lengthSeconds(),
			request.roomVersion(), request.speakerVersion(), id());
	}

	@Override
	public String id() {
		return "precomputed:" + (file == null ? "none"
			: file.getFileName().toString());
	}

	@Override
	public boolean available() {
		return file != null && Files.isRegularFile(file);
	}

	private RirWavReader.Result load() {
		try {
			long modified = Files.getLastModifiedTime(file).toMillis();
			RirWavReader.Result value = cached;
			if (value == null || modified != cachedMillis) {
				value = RirWavReader.read(file);
				cached = value;
				cachedMillis = modified;
			}
			return value;
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}
}
