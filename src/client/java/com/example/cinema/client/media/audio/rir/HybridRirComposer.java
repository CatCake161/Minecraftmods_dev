package com.example.cinema.client.media.audio.rir;

/**
 * Composes a low-frequency wave RIR and a high-frequency geometric RIR with an
 * LR4 crossover.
 *
 * <p>The low solver is expected to own roughly {@code 20 Hz..fc}; the high
 * solver owns {@code fc..Nyquist}. This class applies the LR4 low branch to the
 * low RIR and the LR4 high branch to the high RIR, then sums them. The result
 * is a normal {@link SpatialRir} and keeps the low solver's version metadata.
 *
 * <p>Both inputs must have the same sample rate and channel count; different
 * lengths are zero-padded to the longer one.
 */
public final class HybridRirComposer {
	private HybridRirComposer() {
	}

	public static SpatialRir compose(SpatialRir low, SpatialRir high,
									 double fcHz) {
		if (low == null || high == null) {
			throw new IllegalArgumentException("low/high RIR must not be null");
		}
		if (low.sampleRate() != high.sampleRate()) {
			throw new IllegalArgumentException("sample rate mismatch");
		}
		if (low.channels() != high.channels()) {
			throw new IllegalArgumentException("channel count mismatch");
		}
		if (!(fcHz > 0.0) || fcHz >= low.sampleRate() * 0.5) {
			throw new IllegalArgumentException(
				"crossover must be between 0 and Nyquist");
		}
		int channels = low.channels();
		int frames = Math.max(low.frames(), high.frames());
		float[][] lowSamples = pad(low, channels, frames);
		float[][] highSamples = pad(high, channels, frames);
		float[][] lowBand = new float[channels][frames];
		float[][] discardedLow = new float[channels][frames];
		float[][] discardedHigh = new float[channels][frames];
		float[][] highBand = new float[channels][frames];
		new Lr4Crossover(channels, low.sampleRate(), fcHz)
			.split(lowSamples, frames, lowBand, discardedLow);
		new Lr4Crossover(channels, low.sampleRate(), fcHz)
			.split(highSamples, frames, discardedHigh, highBand);
		for (int channel = 0; channel < channels; channel++) {
			for (int frame = 0; frame < frames; frame++) {
				lowBand[channel][frame] += highBand[channel][frame];
			}
		}
		return new SpatialRir(low.sampleRate(), channels, lowBand,
			Math.max(low.validFromSeconds(), high.validFromSeconds()),
			0.0, Math.max(low.roomVersion(), high.roomVersion()),
			Math.max(low.speakerVersion(), high.speakerVersion()),
			"hybrid:" + low.solverId() + "+" + high.solverId());
	}

	private static float[][] pad(SpatialRir rir, int channels, int frames) {
		float[][] samples = new float[channels][frames];
		for (int channel = 0; channel < channels; channel++) {
			float[] source = rir.samples()[channel];
			System.arraycopy(source, 0, samples[channel], 0,
				Math.min(source.length, frames));
		}
		return samples;
	}
}
