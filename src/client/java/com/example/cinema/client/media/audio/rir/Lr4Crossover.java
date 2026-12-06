package com.example.cinema.client.media.audio.rir;

import com.example.cinema.client.media.audio.dsp.Biquad;

/**
 * Streaming 4th-order Linkwitz-Riley crossover (LR4).
 *
 * <p>LR4 is two cascaded 2nd-order Butterworth sections per branch, each
 * section at -3 dB at the crossover, so both branches are -6 dB and in phase
 * at {@code fc}. Low plus high is a flat-magnitude all-pass.
 *
 * <p>Filter state is kept per channel and carried across blocks, so splitting
 * a long signal in chunks gives exactly the same result as one call. The two
 * branches share the same input and no extra delay, which keeps their phase
 * relationship intact.
 */
public final class Lr4Crossover {
	private static final double BUTTERWORTH_Q = 1.0 / Math.sqrt(2.0);

	private final int channels;
	private final int sampleRate;
	private final double crossoverHz;
	private final Biquad lowFirst;
	private final Biquad lowSecond;
	private final Biquad highFirst;
	private final Biquad highSecond;
	private final double[][] lowState;
	private final double[][] highState;

	public Lr4Crossover(int channels, int sampleRate, double crossoverHz) {
		if (channels <= 0) {
			throw new IllegalArgumentException("channels must be positive");
		}
		if (!(sampleRate > 0.0)) {
			throw new IllegalArgumentException("sample rate must be positive");
		}
		if (!(crossoverHz > 0.0) || crossoverHz >= sampleRate * 0.5) {
			throw new IllegalArgumentException(
				"crossover must be between 0 and Nyquist");
		}
		this.channels = channels;
		this.sampleRate = sampleRate;
		this.crossoverHz = crossoverHz;
		this.lowFirst = Biquad.lowPass(crossoverHz, BUTTERWORTH_Q, sampleRate);
		this.lowSecond = lowFirst;
		this.highFirst = Biquad.highPass(crossoverHz, BUTTERWORTH_Q, sampleRate);
		this.highSecond = highFirst;
		this.lowState = new double[channels][4];
		this.highState = new double[channels][4];
	}

	public int channels() {
		return channels;
	}

	public int sampleRate() {
		return sampleRate;
	}

	public double crossoverHz() {
		return crossoverHz;
	}

	/** Splits {@code input} (one array per channel) into low and high. */
	public void split(float[][] input, float[][] low, float[][] high) {
		if (input == null || input.length < channels) {
			throw new IllegalArgumentException("input needs " + channels + " channels");
		}
		split(input, input[0].length, low, high);
	}

	public void split(float[][] input, int frames, float[][] low,
					  float[][] high) {
		validate(input, frames, low, high);
		for (int channel = 0; channel < channels; channel++) {
			splitChannel(input[channel], frames, low[channel], high[channel],
				lowState[channel], highState[channel]);
		}
	}

	public void reset() {
		for (double[] state : lowState) {
			java.util.Arrays.fill(state, 0.0);
		}
		for (double[] state : highState) {
			java.util.Arrays.fill(state, 0.0);
		}
	}

	/** Magnitude of the LR4 low branch in dB, for diagnostics and tests. */
	public static double lowMagnitudeDb(double crossoverHz, double frequencyHz,
										double sampleRate) {
		Biquad section = Biquad.lowPass(crossoverHz, BUTTERWORTH_Q, sampleRate);
		return 2.0 * section.magnitudeDb(frequencyHz, sampleRate);
	}

	/** Magnitude of the LR4 high branch in dB, for diagnostics and tests. */
	public static double highMagnitudeDb(double crossoverHz, double frequencyHz,
										 double sampleRate) {
		Biquad section = Biquad.highPass(crossoverHz, BUTTERWORTH_Q, sampleRate);
		return 2.0 * section.magnitudeDb(frequencyHz, sampleRate);
	}

	private static double step(Biquad section, double input, double[] state,
							   int offset) {
		double output = section.b0() * input + state[offset];
		state[offset] = section.b1() * input - section.a1() * output
			+ state[offset + 1];
		state[offset + 1] = section.b2() * input - section.a2() * output;
		return output;
	}

	private void splitChannel(float[] input, int frames, float[] low,
							  float[] high, double[] lowState,
							  double[] highState) {
		for (int frame = 0; frame < frames; frame++) {
			double value = input[frame];
			double lowValue = step(lowFirst, value, lowState, 0);
			lowValue = step(lowSecond, lowValue, lowState, 2);
			double highValue = step(highFirst, value, highState, 0);
			highValue = step(highSecond, highValue, highState, 2);
			low[frame] = (float) lowValue;
			high[frame] = (float) highValue;
		}
	}

	private void validate(float[][] input, int frames, float[][] low,
						  float[][] high) {
		validateBuffers(input, frames, "input");
		validateBuffers(low, frames, "low");
		validateBuffers(high, frames, "high");
	}

	private void validateBuffers(float[][] buffers, int frames, String name) {
		if (buffers == null || buffers.length < channels) {
			throw new IllegalArgumentException(
				name + " needs " + channels + " channels");
		}
		if (frames < 0) {
			throw new IllegalArgumentException("frames must not be negative");
		}
		for (int channel = 0; channel < channels; channel++) {
			if (buffers[channel] == null || buffers[channel].length < frames) {
				throw new IllegalArgumentException(
					name + " channel " + channel + " is too short");
			}
		}
	}
}
