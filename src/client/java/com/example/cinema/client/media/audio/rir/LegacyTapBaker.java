package com.example.cinema.client.media.audio.rir;

import com.example.cinema.client.media.audio.reflection.LateReflectionBus;

import java.util.Arrays;
import java.util.List;

/**
 * Bakes the legacy {@link LateReflectionBus} tap list into continuous RIRs.
 *
 * <p>The legacy bus is a 6-input / N-output matrix: every tap reads one 5.1
 * source channel, applies a fractional delay, a one-pole damping filter and an
 * optional three-band material filter, then writes the result to one or more
 * output points with VBAP weights. Rendering an impulse through the real bus
 * keeps the bake bit-for-bit consistent with the current playback path,
 * including all filter and weight details.
 *
 * <p>The result is a sparse matrix represented as one mono RIR per input
 * channel and output channel. A mono signal on input {@code c} produces
 * {@code output[c][o]} on output {@code o}; sum over {@code c} for a full
 * 5.1-to-output render.
 *
 * <p>This class is offline/background only. It allocates and runs the legacy
 * bus once per input channel.
 */
public final class LegacyTapBaker {
	public static final int INPUT_CHANNELS = LateReflectionBus.CHANNELS;

	private LegacyTapBaker() {
	}

	public static BakedMatrix bake(List<LateReflectionBus.Tap> taps,
								   int outputChannels, int sampleRate,
								   int frames) {
		if (taps == null) {
			throw new IllegalArgumentException("taps must not be null");
		}
		if (outputChannels <= 0) {
			throw new IllegalArgumentException("output channels must be positive");
		}
		if (outputChannels > LateReflectionBus.MAX_OUTPUT_CHANNELS) {
			throw new IllegalArgumentException("at most " +
				LateReflectionBus.MAX_OUTPUT_CHANNELS + " output channels");
		}
		if (sampleRate < 8_000) {
			throw new IllegalArgumentException("sample rate too low");
		}
		if (frames <= 0) {
			throw new IllegalArgumentException("frames must be positive");
		}
		int historyFrames = nextPowerOfTwo(Math.max(2, frames + 1));
		int outputs = outputChannels;
		float[][][] samples = new float[INPUT_CHANNELS][outputs][frames];
		for (int inputChannel = 0; inputChannel < INPUT_CHANNELS;
			 inputChannel++) {
			LateReflectionBus bus = new LateReflectionBus(sampleRate,
				historyFrames, Math.max(1, taps.size()), 0.0);
			bus.setOutputCount(outputs);
			bus.setOutputGain(1.0f);
			bus.setTaps(taps);
			float[][] input = new float[INPUT_CHANNELS][frames];
			input[inputChannel][0] = 1.0f;
			float[][] output = new float[outputs][frames];
			bus.process(input, frames, output);
			for (int outputChannel = 0; outputChannel < outputs;
				 outputChannel++) {
				System.arraycopy(output[outputChannel], 0,
					samples[inputChannel][outputChannel], 0, frames);
			}
		}
		return new BakedMatrix(sampleRate, frames, outputs, samples);
	}

	private static int nextPowerOfTwo(int value) {
		int result = 1;
		while (result < value) {
			result <<= 1;
		}
		return result;
	}

	/** Immutable input-to-output RIR matrix. */
	public static final class BakedMatrix {
		private final int sampleRate;
		private final int frames;
		private final int outputChannels;
		private final float[][][] samples;

		private BakedMatrix(int sampleRate, int frames, int outputChannels,
							float[][][] samples) {
			this.sampleRate = sampleRate;
			this.frames = frames;
			this.outputChannels = outputChannels;
			this.samples = samples;
		}

		/** Builds a matrix from caller-provided samples (copied). */
		public static BakedMatrix of(int sampleRate, float[][][] samples) {
			if (!(sampleRate > 0)) {
				throw new IllegalArgumentException("sample rate must be positive");
			}
			if (samples == null || samples.length != INPUT_CHANNELS) {
				throw new IllegalArgumentException(
					"samples need " + INPUT_CHANNELS + " input channels");
			}
			int outputs = samples[0] == null ? 0 : samples[0].length;
			if (outputs <= 0) {
				throw new IllegalArgumentException(
					"at least one output channel is required");
			}
			int frames = samples[0][0] == null ? 0 : samples[0][0].length;
			if (frames <= 0) {
				throw new IllegalArgumentException("frames must be positive");
			}
			float[][][] copy = new float[INPUT_CHANNELS][outputs][frames];
			for (int input = 0; input < INPUT_CHANNELS; input++) {
				if (samples[input] == null
					|| samples[input].length != outputs) {
					throw new IllegalArgumentException(
						"all inputs need " + outputs + " outputs");
				}
				for (int output = 0; output < outputs; output++) {
					if (samples[input][output] == null
						|| samples[input][output].length != frames) {
						throw new IllegalArgumentException(
							"all outputs need " + frames + " frames");
					}
					copy[input][output] = Arrays.copyOf(
						samples[input][output], frames);
				}
			}
			return new BakedMatrix(sampleRate, frames, outputs, copy);
		}

		public int inputChannels() {
			return INPUT_CHANNELS;
		}

		public int outputChannels() {
			return outputChannels;
		}

		public int frames() {
			return frames;
		}

		public int sampleRate() {
			return sampleRate;
		}

		public double lengthSeconds() {
			return frames / (double) sampleRate;
		}

		/** Adds another matrix with the same shape and returns a new matrix. */
		public BakedMatrix plus(BakedMatrix other) {
			if (other == null || other.sampleRate != sampleRate
				|| other.frames != frames
				|| other.outputChannels != outputChannels) {
				throw new IllegalArgumentException("matrix shape mismatch");
			}
			float[][][] sum = new float[INPUT_CHANNELS][outputChannels][frames];
			for (int input = 0; input < INPUT_CHANNELS; input++) {
				for (int output = 0; output < outputChannels; output++) {
					for (int frame = 0; frame < frames; frame++) {
						sum[input][output][frame] = samples[input][output][frame]
							+ other.samples[input][output][frame];
					}
				}
			}
			return new BakedMatrix(sampleRate, frames, outputChannels, sum);
		}

		/** Returns a copy of one [output][frame] RIR block. */
		public float[][] rirForInput(int inputChannel) {
			checkInput(inputChannel);
			float[][] copy = new float[outputChannels][frames];
			for (int output = 0; output < outputChannels; output++) {
				copy[output] = Arrays.copyOf(samples[inputChannel][output],
					frames);
			}
			return copy;
		}

		public float sample(int inputChannel, int outputChannel, int frame) {
			checkInput(inputChannel);
			if (outputChannel < 0 || outputChannel >= outputChannels) {
				throw new IllegalArgumentException("invalid output channel");
			}
			if (frame < 0 || frame >= frames) {
				throw new IllegalArgumentException("invalid frame");
			}
			return samples[inputChannel][outputChannel][frame];
		}

		/** Packages one input channel as a diagonal {@link SpatialRir}. */
		public SpatialRir toSpatialRir(int inputChannel, long roomVersion,
									   long speakerVersion) {
			float[][] rir = rirForInput(inputChannel);
			SpatialRir result = new SpatialRir(sampleRate, outputChannels, rir,
				0.0, lengthSeconds(), roomVersion, speakerVersion,
				"legacy-bake");
			return result;
		}

		/** Largest absolute sample across the whole matrix. */
		public double peak() {
			double peak = 0.0;
			for (float[][] input : samples) {
				for (float[] output : input) {
					for (float value : output) {
						peak = Math.max(peak, Math.abs(value));
					}
				}
			}
			return peak;
		}

		private void checkInput(int inputChannel) {
			if (inputChannel < 0 || inputChannel >= INPUT_CHANNELS) {
				throw new IllegalArgumentException("invalid input channel");
			}
		}
	}
}
