package com.example.cinema.client.media.audio.rir;

import java.util.Arrays;

/**
 * Per-source low-frequency convolution path for R3.
 *
 * <p>Each direct source gets one low RIR from the wave solver. All sources are
 * shifted by the same global first-arrival sample, so the earliest speaker
 * starts at t=0 while inter-speaker arrival differences are preserved. The
 * engine feeds raw (undelayed) speaker channels and mixes the result with the
 * high-passed direct path.
 *
 * <p>Preparation is offline/background; the audio thread only publishes the
 * prepared kernel and runs {@link #processBlock}.
 */
public final class LowFrequencyPath {
	private final int channels;
	private final int sampleRate;
	private final int blockFrames;
	private final PartitionedConvolver convolver;
	private volatile PartitionedConvolver.PreparedKernel pending;
	private volatile SpatialRir lastRir;
	private volatile int preparedFrames;
	private volatile int globalShift;

	public LowFrequencyPath(int channels, int sampleRate, int blockFrames,
							double maxRirSeconds) {
		if (channels <= 0) {
			throw new IllegalArgumentException("channels must be positive");
		}
		this.channels = channels;
		this.sampleRate = sampleRate;
		this.blockFrames = blockFrames;
		this.convolver = new PartitionedConvolver(channels, sampleRate,
			blockFrames, maxRirSeconds);
	}

	public int channels() {
		return channels;
	}

	public int sampleRate() {
		return sampleRate;
	}

	public int blockFrames() {
		return blockFrames;
	}

	public int preparedFrames() {
		return preparedFrames;
	}

	public int globalShift() {
		return globalShift;
	}

	/** Aligns and prepares the per-source low RIRs. Allocates. */
	public PartitionedConvolver.PreparedKernel prepare(LowRirSet set) {
		if (set == null || set.entries().isEmpty()) {
			throw new IllegalArgumentException("low RIR set is empty");
		}
		if (set.sampleRate() != sampleRate) {
			throw new IllegalArgumentException("low RIR sample rate " +
				set.sampleRate() + " does not match " + sampleRate);
		}
		int shift = Math.max(0, set.firstArrivalFrame());
		int frames = Math.max(1, set.frames() - shift);
		float[][] samples = new float[channels][frames];
		int count = Math.min(channels, set.entries().size());
		for (int channel = 0; channel < count; channel++) {
			float[] source = set.entries().get(channel).rir().samples()[0];
			int copy = Math.min(frames, Math.max(0, source.length - shift));
			for (int i = 0; i < copy; i++) {
				samples[channel][i] = source[shift + i];
			}
		}
		preparedFrames = frames;
		globalShift = shift;
		String bundle = set.bundle() == null ? "ard"
			: set.bundle().getFileName().toString();
		SpatialRir rir = new SpatialRir(sampleRate, channels, samples,
			0.0, 0.0, 0L, 0L, "r3-low:" + bundle);
		lastRir = rir;
		return convolver.prepare(rir);
	}

	/** Latest aligned low RIR, retained for the IR export command. */
	public SpatialRir lastRir() {
		return lastRir;
	}

	/** Audio thread: publish a prepared kernel and convolve one block. */
	public boolean processBlock(float[][] input, int frames, float[][] output) {
		PartitionedConvolver.PreparedKernel next = pending;
		if (next != null) {
			pending = null;
			convolver.swap(next);
		}
		if (!convolver.hasKernel()) {
			for (float[] channel : output) {
				Arrays.fill(channel, 0.0f);
			}
			return false;
		}
		convolver.processBlock(input, frames, output);
		return true;
	}

	public void setPending(PartitionedConvolver.PreparedKernel prepared) {
		pending = prepared;
	}

	public boolean hasKernel() {
		return pending != null || convolver.hasKernel();
	}

	/** Clears convolution history while keeping the loaded low RIR. */
	public void resetState() {
		convolver.reset();
	}

	public void reset() {
		pending = null;
		convolver.reset();
	}
}
