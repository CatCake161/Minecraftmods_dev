package com.example.cinema.client.media.audio.rir;

import java.util.Arrays;

/**
 * Immutable, time-aligned room impulse response for every output channel.
 *
 * <p>The sample arrays are copied on construction, so publishing a new RIR is
 * a single reference swap and the audio thread never observes a half-written
 * buffer. Peak level is deliberately not normalised: the RIR keeps the
 * physical/engine level relationship so an update does not change loudness.
 *
 * <p>{@code roomVersion} / {@code speakerVersion} let the playback side reject
 * a result computed for an older room or speaker layout.
 */
public record SpatialRir(
	int sampleRate,
	int channels,
	float[][] samples,
	double validFromSeconds,
	double lengthSeconds,
	long roomVersion,
	long speakerVersion,
	String solverId
) {
	public static final int DEFAULT_SAMPLE_RATE = 48_000;
	public static final String UNKNOWN_SOLVER = "unknown";

	public SpatialRir {
		if (!(sampleRate > 0)) {
			throw new IllegalArgumentException("sample rate must be positive");
		}
		if (channels <= 0) {
			throw new IllegalArgumentException("channels must be positive");
		}
		if (samples == null || samples.length != channels) {
			throw new IllegalArgumentException(
				"samples must have exactly " + channels + " channels");
		}
		int frames = samples[0] == null ? 0 : samples[0].length;
		float[][] copy = new float[channels][];
		for (int channel = 0; channel < channels; channel++) {
			if (samples[channel] == null || samples[channel].length != frames) {
				throw new IllegalArgumentException(
					"all channels must have the same frame count");
			}
			copy[channel] = Arrays.copyOf(samples[channel], frames);
		}
		samples = copy;
		lengthSeconds = Double.isFinite(lengthSeconds) && lengthSeconds > 0.0
			? lengthSeconds : frames / (double) sampleRate;
		validFromSeconds = Double.isFinite(validFromSeconds)
			? Math.max(0.0, Math.min(lengthSeconds, validFromSeconds)) : 0.0;
		solverId = solverId == null || solverId.isBlank()
			? UNKNOWN_SOLVER : solverId;
	}

	public int frames() {
		return samples[0].length;
	}

	public boolean isEmpty() {
		return frames() == 0;
	}

	public SpatialRir withSolverId(String id) {
		return new SpatialRir(sampleRate, channels, samples, validFromSeconds,
			lengthSeconds, roomVersion, speakerVersion, id);
	}

	public static SpatialRir silent(int sampleRate, int channels, int frames,
									long roomVersion, long speakerVersion) {
		float[][] empty = new float[channels][frames];
		return new SpatialRir(sampleRate, channels, empty, 0.0, 0.0,
			roomVersion, speakerVersion, "silent");
	}
}
