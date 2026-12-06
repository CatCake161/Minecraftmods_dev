package com.example.cinema.client.media.audio.rir;

import com.example.cinema.client.media.audio.dsp.Fft;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Whole-block matrix partitioned convolution for the late field.
 *
 * <p>Unlike {@link PartitionedConvolver}, which maps output channel {@code i}
 * to input channel {@code i}, this convolver supports a full
 * {@code inputChannels x outputChannels} RIR matrix. It is intended for the
 * 6-input / N-output legacy late bus, where every tap reads one 5.1 channel and
 * writes one or more wet points.
 *
 * <p>Only nonzero input/output pairs are stored. Each input block is FFT'd
 * once, every output is accumulated from its sparse pair list, then IFFT'd
 * once. The whole-block API adds no extra delay.
 */
public final class MatrixPartitionedConvolver {
	private static final int MODE_BLOCK = 2;
	private static final double DEFAULT_CROSSFADE_SECONDS = 0.05;
	private static final double NONZERO_EPSILON = 1.0e-9;

	private final int inputChannels;
	private final int outputChannels;
	private final int sampleRate;
	private final int blockFrames;
	private final int fftSize;
	private final int maxPartitions;
	private final int crossfadeFrames;

	private final double[][][] inputHistory;
	private final float[][] previousBlock;
	private final float[][] inputBlock;
	private final float[][] blockOutput;
	private final double[] segmentRe;
	private final double[] segmentIm;
	private final double[][] accumRe;
	private final double[][] accumIm;
	private final double[] blockScratch;
	private final double[] fadeScratch;
	private int historyHead;

	private PreparedMatrix current;
	private volatile PreparedMatrix pending;
	private PreparedMatrix fading;
	private int fadeRemaining;
	private int mode = MODE_BLOCK;

	public MatrixPartitionedConvolver(int inputChannels, int outputChannels,
									  int sampleRate, int blockFrames,
									  double maxRirSeconds) {
		if (inputChannels <= 0 || outputChannels <= 0) {
			throw new IllegalArgumentException("channels must be positive");
		}
		if (sampleRate <= 0) {
			throw new IllegalArgumentException("sample rate must be positive");
		}
		if (blockFrames <= 0 || (blockFrames & (blockFrames - 1)) != 0) {
			throw new IllegalArgumentException(
				"block frames must be a power of two");
		}
		if (!(maxRirSeconds > 0.0)) {
			throw new IllegalArgumentException(
				"max RIR seconds must be positive");
		}
		this.inputChannels = inputChannels;
		this.outputChannels = outputChannels;
		this.sampleRate = sampleRate;
		this.blockFrames = blockFrames;
		this.fftSize = blockFrames * 2;
		int frames = (int) Math.ceil(maxRirSeconds * sampleRate);
		this.maxPartitions = Math.max(1,
			(frames + blockFrames - 1) / blockFrames);
		this.crossfadeFrames = Math.max(1, Math.min(blockFrames * 2,
			(int) Math.round(sampleRate * DEFAULT_CROSSFADE_SECONDS)));
		this.inputHistory = new double[inputChannels][maxPartitions][fftSize * 2];
		this.previousBlock = new float[inputChannels][blockFrames];
		this.inputBlock = new float[inputChannels][blockFrames];
		this.blockOutput = new float[outputChannels][blockFrames];
		this.segmentRe = new double[fftSize];
		this.segmentIm = new double[fftSize];
		this.accumRe = new double[outputChannels][fftSize];
		this.accumIm = new double[outputChannels][fftSize];
		this.blockScratch = new double[blockFrames];
		this.fadeScratch = new double[blockFrames];
	}

	public int inputChannels() {
		return inputChannels;
	}

	public int outputChannels() {
		return outputChannels;
	}

	public int sampleRate() {
		return sampleRate;
	}

	public int blockFrames() {
		return blockFrames;
	}

	public int latencyFrames() {
		return 0;
	}

	public PreparedMatrix currentMatrix() {
		return current;
	}

	/** True when a current or pending kernel is available. */
	public boolean hasKernel() {
		return current != null || pending != null;
	}

	/** Turns a baked tap matrix into partition spectra. Allocates. */
	public PreparedMatrix prepare(LegacyTapBaker.BakedMatrix matrix) {
		if (matrix == null) {
			throw new IllegalArgumentException("matrix must not be null");
		}
		if (matrix.sampleRate() != sampleRate) {
			throw new IllegalArgumentException("RIR sample rate " +
				matrix.sampleRate() + " does not match " + sampleRate);
		}
		if (matrix.inputChannels() != inputChannels
			|| matrix.outputChannels() != outputChannels) {
			throw new IllegalArgumentException("matrix shape " +
				matrix.inputChannels() + "x" + matrix.outputChannels() +
				" does not match " + inputChannels + "x" + outputChannels);
		}
		int frames = matrix.frames();
		int partitions = Math.max(1,
			(frames + blockFrames - 1) / blockFrames);
		if (partitions > maxPartitions) {
			throw new IllegalArgumentException("matrix needs " + partitions +
				" partitions but capacity is " + maxPartitions);
		}

		List<Pair> pairs = new ArrayList<>();
		int[] counts = new int[outputChannels];
		for (int input = 0; input < inputChannels; input++) {
			float[][] rirs = matrix.rirForInput(input);
			for (int output = 0; output < outputChannels; output++) {
				float[] taps = rirs[output];
				boolean nonzero = false;
				for (float tap : taps) {
					if (Math.abs(tap) > NONZERO_EPSILON) {
						nonzero = true;
						break;
					}
				}
				if (!nonzero) {
					continue;
				}
				double[][] spectra = new double[partitions][fftSize * 2];
				double[] re = new double[fftSize];
				double[] im = new double[fftSize];
				for (int partition = 0; partition < partitions; partition++) {
					Arrays.fill(re, 0.0);
					Arrays.fill(im, 0.0);
					int offset = partition * blockFrames;
					int copy = Math.min(blockFrames, frames - offset);
					for (int i = 0; i < copy; i++) {
						re[i] = taps[offset + i];
					}
					Fft.transform(re, im, false);
					double[] target = spectra[partition];
					for (int bin = 0, j = 0; bin < fftSize; bin++, j += 2) {
						target[j] = re[bin];
						target[j + 1] = im[bin];
					}
				}
				pairs.add(new Pair(input, output, spectra));
				counts[output]++;
			}
		}
		int[][] pairsByOutput = new int[outputChannels][];
		for (int output = 0; output < outputChannels; output++) {
			pairsByOutput[output] = new int[counts[output]];
		}
		int[] written = new int[outputChannels];
		for (int index = 0; index < pairs.size(); index++) {
			Pair pair = pairs.get(index);
			int output = pair.output;
			pairsByOutput[output][written[output]++] = index;
		}
		return new PreparedMatrix(inputChannels, outputChannels, partitions,
			frames, pairs, pairsByOutput);
	}

	/** Publishes a prepared matrix; the next block starts a short crossfade. */
	public void swap(PreparedMatrix matrix) {
		if (matrix == null) {
			throw new IllegalArgumentException("matrix must not be null");
		}
		if (matrix.inputChannels != inputChannels
			|| matrix.outputChannels != outputChannels) {
			throw new IllegalArgumentException(
				"matrix format does not match this convolver");
		}
		pending = matrix;
	}

	public void swap(LegacyTapBaker.BakedMatrix matrix) {
		swap(prepare(matrix));
	}

	public void reset() {
		for (double[][] channel : inputHistory) {
			for (double[] partition : channel) {
				Arrays.fill(partition, 0.0);
			}
		}
		for (float[] channel : previousBlock) {
			Arrays.fill(channel, 0.0f);
		}
		for (float[] channel : inputBlock) {
			Arrays.fill(channel, 0.0f);
		}
		for (float[] channel : blockOutput) {
			Arrays.fill(channel, 0.0f);
		}
		historyHead = 0;
		fading = null;
		fadeRemaining = 0;
		mode = MODE_BLOCK;
	}

	/** Processes exactly one input block and returns the same block. */
	public void processBlock(float[][] input, int frames, float[][] output) {
		validate(input, frames, "input");
		validate(output, frames, "output");
		if (frames > blockFrames) {
			throw new IllegalArgumentException("block has " + frames
				+ " frames, maximum " + blockFrames);
		}
		if (frames == 0) {
			return;
		}
		for (int inputChannel = 0; inputChannel < inputChannels;
			 inputChannel++) {
			for (int i = 0; i < frames; i++) {
				inputBlock[inputChannel][i] = input[inputChannel][i];
			}
			Arrays.fill(inputBlock[inputChannel], frames, blockFrames, 0.0f);
		}

		applyPending();
		for (int inputChannel = 0; inputChannel < inputChannels;
			 inputChannel++) {
			Arrays.fill(segmentRe, 0.0);
			Arrays.fill(segmentIm, 0.0);
			for (int i = 0; i < blockFrames; i++) {
				segmentRe[i] = previousBlock[inputChannel][i];
				segmentRe[blockFrames + i] = inputBlock[inputChannel][i];
			}
			Fft.transform(segmentRe, segmentIm, false);
			interleave(segmentRe, segmentIm,
				inputHistory[inputChannel][historyHead]);
		}

		PreparedMatrix kernel = current;
		for (int outputChannel = 0; outputChannel < outputChannels;
			 outputChannel++) {
			if (kernel == null) {
				Arrays.fill(blockOutput[outputChannel], 0, frames, 0.0f);
				continue;
			}
			computeOutput(kernel, outputChannel, blockScratch);
			if (fading != null && fadeRemaining > 0) {
				computeOutput(fading, outputChannel, fadeScratch);
				int fade = Math.min(fadeRemaining, blockFrames);
				double start = 1.0 - fadeRemaining / (double) crossfadeFrames;
				double end = 1.0 - (fadeRemaining - fade)
					/ (double) crossfadeFrames;
				for (int i = 0; i < fade; i++) {
					double weight = fade == 1 ? end
						: start + (end - start) * i / (double) (fade - 1);
					blockScratch[i] = fadeScratch[i] * (1.0 - weight)
						+ blockScratch[i] * weight;
				}
			}
			for (int i = 0; i < frames; i++) {
				blockOutput[outputChannel][i] = (float) blockScratch[i];
			}
		}

		for (int inputChannel = 0; inputChannel < inputChannels;
			 inputChannel++) {
			System.arraycopy(inputBlock[inputChannel], 0,
				previousBlock[inputChannel], 0, blockFrames);
		}
		if (fading != null && fadeRemaining > 0) {
			fadeRemaining = Math.max(0, fadeRemaining - blockFrames);
			if (fadeRemaining == 0) {
				fading = null;
			}
		}
		historyHead++;
		if (historyHead == maxPartitions) {
			historyHead = 0;
		}
		for (int outputChannel = 0; outputChannel < outputChannels;
			 outputChannel++) {
			System.arraycopy(blockOutput[outputChannel], 0,
				output[outputChannel], 0, frames);
		}
	}

	private void computeOutput(PreparedMatrix matrix, int outputChannel,
							   double[] target) {
		int[] pairIndices = matrix.pairsByOutput[outputChannel];
		if (pairIndices.length == 0) {
			Arrays.fill(target, 0.0);
			return;
		}
		Arrays.fill(accumRe[outputChannel], 0.0);
		Arrays.fill(accumIm[outputChannel], 0.0);
		for (int pairIndex : pairIndices) {
			Pair pair = matrix.pairs.get(pairIndex);
			for (int partition = 0; partition < matrix.partitions;
				 partition++) {
				int index = historyHead - partition;
				if (index < 0) {
					index += maxPartitions;
				}
				double[] inputSpectrum = inputHistory[pair.input][index];
				double[] kernelSpectrum = pair.spectra[partition];
				for (int bin = 0; bin < fftSize; bin++) {
					int i = bin << 1;
					double xr = inputSpectrum[i];
					double xi = inputSpectrum[i + 1];
					double hr = kernelSpectrum[i];
					double hi = kernelSpectrum[i + 1];
					accumRe[outputChannel][bin] += xr * hr - xi * hi;
					accumIm[outputChannel][bin] += xr * hi + xi * hr;
				}
			}
		}
		Fft.transform(accumRe[outputChannel], accumIm[outputChannel], true);
		for (int i = 0; i < blockFrames; i++) {
			target[i] = accumRe[outputChannel][blockFrames + i];
		}
	}

	private void applyPending() {
		PreparedMatrix next = pending;
		if (next == null || next == current) {
			return;
		}
		pending = null;
		fading = current;
		current = next;
		fadeRemaining = fading == null ? 0 : crossfadeFrames;
	}

	private static void interleave(double[] re, double[] im, double[] target) {
		for (int i = 0, j = 0; i < re.length; i++, j += 2) {
			target[j] = re[i];
			target[j + 1] = im[i];
		}
	}

	private void validate(float[][] buffers, int frames, String name) {
		int expected = name.equals("input") ? inputChannels : outputChannels;
		if (buffers == null || buffers.length < expected) {
			throw new IllegalArgumentException(
				name + " needs " + expected + " channels");
		}
		if (frames < 0) {
			throw new IllegalArgumentException("frames must not be negative");
		}
		for (int channel = 0; channel < expected; channel++) {
			if (buffers[channel] == null || buffers[channel].length < frames) {
				throw new IllegalArgumentException(
					name + " channel " + channel + " is too short");
			}
		}
	}

	/** Immutable prepared matrix spectra. */
	public static final class PreparedMatrix {
		private final int inputChannels;
		private final int outputChannels;
		private final int partitions;
		private final int frames;
		private final List<Pair> pairs;
		private final int[][] pairsByOutput;

		private PreparedMatrix(int inputChannels, int outputChannels,
							   int partitions, int frames, List<Pair> pairs,
							   int[][] pairsByOutput) {
			this.inputChannels = inputChannels;
			this.outputChannels = outputChannels;
			this.partitions = partitions;
			this.frames = frames;
			this.pairs = pairs;
			this.pairsByOutput = pairsByOutput;
		}

		public int inputChannels() {
			return inputChannels;
		}

		public int outputChannels() {
			return outputChannels;
		}

		public int partitions() {
			return partitions;
		}

		public int frames() {
			return frames;
		}

		public int pairCount() {
			return pairs.size();
		}
	}

	private static final class Pair {
		private final int input;
		private final int output;
		private final double[][] spectra;

		private Pair(int input, int output, double[][] spectra) {
			this.input = input;
			this.output = output;
			this.spectra = spectra;
		}
	}
}
