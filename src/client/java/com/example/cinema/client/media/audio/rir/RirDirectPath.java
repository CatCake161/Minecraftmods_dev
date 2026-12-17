package com.example.cinema.client.media.audio.rir;

import com.example.cinema.client.media.audio.dsp.MinimumPhaseFir;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Per-speaker direct-path RIR convolution for the legacy engine.
 *
 * <p>The engine has one direct source per physical speaker and already applies
 * its own fractional propagation delay before this stage. This class only
 * replaces the per-speaker {@code MinimumPhaseFir} with a continuous RIR, so
 * channel {@code i} is the FIR of speaker {@code i}. Filters are compared by
 * identity/content; an unchanged layout does not rebuild the partition
 * spectra.
 *
 * <p>Uses the whole-block {@link PartitionedConvolver#processBlock} API and
 * therefore adds no extra delay. Callers must feed block-aligned frames
 * (the playback engine already works in 2048-frame blocks); only the final
 * partial block may be shorter and is zero-padded.
 */
public final class RirDirectPath {
	public static final double MAX_RIR_SECONDS = 0.2;

	private final int sampleRate;
	private final int blockFrames;
	private final int maxRirFrames;
	private volatile PartitionedConvolver convolver;
	private volatile List<MinimumPhaseFir> filters = List.of();
	private volatile SpatialRir lastRir;
	private volatile PreparedInfo prepared;
	private final AtomicLong processedBlocks = new AtomicLong();
	private volatile double averageBlockNanos;

	public RirDirectPath(int sampleRate, int blockFrames) {
		this(sampleRate, blockFrames, MAX_RIR_SECONDS);
	}

	public RirDirectPath(int sampleRate, int blockFrames, double maxRirSeconds) {
		if (!(sampleRate > 0)) {
			throw new IllegalArgumentException("sample rate must be positive");
		}
		if (blockFrames <= 0) {
			throw new IllegalArgumentException("block frames must be positive");
		}
		this.sampleRate = sampleRate;
		this.blockFrames = blockFrames;
		this.maxRirFrames = Math.max(1, (int) Math.ceil(
			maxRirSeconds * sampleRate));
	}

	public int channels() {
		return filters.size();
	}

	public int latencyFrames() {
		return 0;
	}

	public double latencySeconds() {
		return 0.0;
	}

	public PartitionedConvolver currentConvolver() {
		return convolver;
	}

	/** Latest prepared direct RIR, retained for the IR export command. */
	public SpatialRir lastRir() {
		return lastRir;
	}

	/** Immutable diagnostics snapshot; safe to read from the client thread. */
	public record PreparedInfo(int channels, int frames, int partitions,
							   String solverId, long roomVersion,
							   long speakerVersion) {
	}

	public PreparedInfo preparedInfo() {
		return prepared;
	}

	/** Blocks actually convolved since the last reset; proves the path is live. */
	public long processedBlocks() {
		return processedBlocks.get();
	}

	/** Smoothed audio-thread time for one whole-block convolution. */
	public double averageBlockMillis() {
		return averageBlockNanos / 1.0e6;
	}

	/** Estimated fraction of one core used by this path, in percent. */
	public double corePercent(int sampleRate) {
		if (sampleRate <= 0 || averageBlockNanos <= 0.0) {
			return 0.0;
		}
		double blockSeconds = blockFrames / (double) sampleRate;
		return averageBlockNanos / 1.0e9 / blockSeconds * 100.0;
	}

	/**
	 * Rebuilds the RIR kernels when the filter list changes. Runs on the caller
	 * thread; preparation and kernel publication are safe to do off the audio
	 * thread because {@link PartitionedConvolver#swap} is a volatile O(1)
	 * publish.
	 */
	public synchronized boolean publish(List<MinimumPhaseFir> next) {
		List<MinimumPhaseFir> safe = next == null ? List.of() : next;
		if (safe.equals(filters)) {
			return false;
		}
		if (safe.isEmpty()) {
			filters = List.of();
			convolver = null;
			lastRir = null;
			prepared = null;
			return true;
		}
		int frames = 1;
		for (MinimumPhaseFir filter : safe) {
			if (filter != null) {
				frames = Math.max(frames, filter.length());
			}
		}
		if (frames > maxRirFrames) {
			throw new IllegalArgumentException("filter has " + frames
				+ " taps, maximum " + maxRirFrames);
		}
		int partitions = (frames + blockFrames - 1) / blockFrames;
		float[][] samples = new float[safe.size()][frames];
		for (int channel = 0; channel < safe.size(); channel++) {
			MinimumPhaseFir filter = safe.get(channel);
			if (filter == null) {
				continue;
			}
			float[] taps = filter.taps();
			System.arraycopy(taps, 0, samples[channel], 0,
				Math.min(taps.length, frames));
		}
		SpatialRir rir = new SpatialRir(sampleRate, safe.size(), samples, 0.0,
			0.0, 0L, 0L, LegacyBakeSolver.SOLVER_ID);
		PartitionedConvolver live = convolver;
		if (live == null || live.channels() != safe.size()
			|| live.maxPartitions() < partitions) {
			PartitionedConvolver replacement = new PartitionedConvolver(
				safe.size(), sampleRate, blockFrames, partitions);
			replacement.swap(PartitionedConvolver.prepareKernel(rir,
				sampleRate, blockFrames, partitions));
			convolver = replacement;
		} else {
			live.swap(PartitionedConvolver.prepareKernel(rir, sampleRate,
				blockFrames, live.maxPartitions()));
		}
		lastRir = rir;
		filters = List.copyOf(safe);
		prepared = new PreparedInfo(safe.size(), frames, partitions,
			LegacyBakeSolver.SOLVER_ID, 0L, 0L);
		return true;
	}

	/** Backwards-compatible preparation entry point. */
	public void update(List<MinimumPhaseFir> next) {
		publish(next);
	}

	/** Whole-block process; no additional delay. */
	public void process(float[][] input, int frames, float[][] output) {
		if (frames > blockFrames) {
			throw new IllegalArgumentException("block has " + frames
				+ " frames, maximum " + blockFrames);
		}
		PartitionedConvolver active = convolver;
		if (active == null) {
			for (int channel = 0; channel < output.length; channel++) {
				java.util.Arrays.fill(output[channel], 0, frames, 0.0f);
			}
			return;
		}
		long start = System.nanoTime();
		active.processBlock(input, frames, output);
		long elapsed = System.nanoTime() - start;
		double previous = averageBlockNanos;
		averageBlockNanos = previous <= 0.0 ? elapsed
			: previous * 0.95 + elapsed * 0.05;
		processedBlocks.incrementAndGet();
	}

	public void reset() {
		processedBlocks.set(0);
		averageBlockNanos = 0.0;
		if (convolver != null) {
			convolver.reset();
		}
	}
}
