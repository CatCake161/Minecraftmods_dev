package com.example.cinema.client.media.audio.rir;

import com.example.cinema.client.media.audio.dsp.Fft;

import java.util.Arrays;

/**
 * Uniform partitioned overlap-save (UPOLS) convolution of a continuous
 * {@link SpatialRir}.
 *
 * <p>Every channel is convolved with its own RIR channel. The RIR is split
 * into {@link #blockFrames()} sized partitions and each partition is stored as
 * a 2N-point spectrum, where N is twice the block size. At runtime the input
 * history is kept as a frequency-domain delay line, so one block costs one
 * forward FFT, one complex multiply-add per partition and one inverse FFT per
 * channel.
 *
 * <p>The caller feeds arbitrary frame counts. The streaming {@link #process}
 * method delays output by {@link #latencyFrames()} frames because a uniform
 * partition can only be convolved once its block is complete. When the caller
 * already owns whole {@link #blockFrames()} blocks (the playback engine does),
 * use {@link #processBlock} instead: it returns the same block immediately and
 * adds no extra delay. {@link #swap(PreparedKernel)} is O(1) and crossfades
 * old/new kernels at the output; use {@link #prepare(SpatialRir)} on a
 * background thread and only publish the result on the audio thread.
 *
 * <p>This class is not thread-safe for concurrent {@code process} calls; only
 * {@code swap} may be called from another thread.
 */
public final class PartitionedConvolver {
	public static final int DEFAULT_BLOCK_FRAMES = 2048;
	public static final double DEFAULT_MAX_RIR_SECONDS = 5.0;
	private static final double DEFAULT_CROSSFADE_SECONDS = 0.05;
	private static final int MODE_NONE = 0;
	private static final int MODE_STREAM = 1;
	private static final int MODE_BLOCK = 2;

	private final int channels;
	private final int sampleRate;
	private final int blockFrames;
	private final int fftSize;
	private final int maxPartitions;
	private final int crossfadeFrames;

	/** [channel][partition][interleaved re/im], input frequency-domain delay line. */
	private final double[][][] history;
	private int historyHead;

	private final float[][] previousBlock;
	private final float[][] inputBlock;
	private int inputFill;

	private final float[][] outputFifo;
	private final int fifoCapacity;
	private int fifoHead;
	private int fifoCount;
	private final float[][] blockOutput;

	private final double[] segmentRe;
	private final double[] segmentIm;
	private final double[] accumRe;
	private final double[] accumIm;
	private final double[] fadeRe;
	private final double[] fadeIm;
	private final double[] blockOut;
	private final double[] fadeOut;

	private PreparedKernel current;
	private volatile PreparedKernel pending;
	private PreparedKernel fading;
	private int fadeRemaining;
	private int mode = MODE_NONE;

	public PartitionedConvolver(int channels, int sampleRate) {
		this(channels, sampleRate, DEFAULT_BLOCK_FRAMES,
			DEFAULT_MAX_RIR_SECONDS);
	}

	public PartitionedConvolver(int channels, int sampleRate, int blockFrames,
								double maxRirSeconds) {
		this(channels, sampleRate, blockFrames,
			maxPartitionsFor(maxRirSeconds, sampleRate, blockFrames));
	}

	public PartitionedConvolver(int channels, int sampleRate, int blockFrames,
								int maxPartitions) {
		if (channels <= 0) {
			throw new IllegalArgumentException("channels must be positive");
		}
		if (sampleRate <= 0) {
			throw new IllegalArgumentException("sample rate must be positive");
		}
		if (blockFrames <= 0 || (blockFrames & (blockFrames - 1)) != 0) {
			throw new IllegalArgumentException(
				"block frames must be a power of two");
		}
		if (maxPartitions <= 0) {
			throw new IllegalArgumentException("max partitions must be positive");
		}
		this.channels = channels;
		this.sampleRate = sampleRate;
		this.blockFrames = blockFrames;
		this.fftSize = blockFrames * 2;
		this.maxPartitions = maxPartitions;
		this.crossfadeFrames = Math.max(1, Math.min(blockFrames * 2,
			(int) Math.round(sampleRate * DEFAULT_CROSSFADE_SECONDS)));
		this.history = new double[channels][maxPartitions][fftSize * 2];
		this.previousBlock = new float[channels][blockFrames];
		this.inputBlock = new float[channels][blockFrames];
		this.fifoCapacity = blockFrames * 2;
		this.outputFifo = new float[channels][fifoCapacity];
		this.blockOutput = new float[channels][blockFrames];
		this.segmentRe = new double[fftSize];
		this.segmentIm = new double[fftSize];
		this.accumRe = new double[fftSize];
		this.accumIm = new double[fftSize];
		this.fadeRe = new double[fftSize];
		this.fadeIm = new double[fftSize];
		this.blockOut = new double[blockFrames];
		this.fadeOut = new double[blockFrames];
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

	public int maxPartitions() {
		return maxPartitions;
	}

	/** Exact output delay of the streaming API from silence. */
	public int latencyFrames() {
		return blockFrames - 1;
	}

	public double latencySeconds() {
		return latencyFrames() / (double) sampleRate;
	}

	/** The whole-block API adds no delay relative to its input block. */
	public int blockLatencyFrames() {
		return 0;
	}

	public PreparedKernel currentKernel() {
		return current;
	}

	/** True when a current or pending kernel is available. */
	public boolean hasKernel() {
		return current != null || pending != null;
	}

	/**
	 * Turns a RIR into partition spectra. Allocates; call off the audio thread.
	 */
	public PreparedKernel prepare(SpatialRir rir) {
		if (rir == null) {
			throw new IllegalArgumentException("rir must not be null");
		}
		if (rir.channels() != channels) {
			throw new IllegalArgumentException("RIR has " + rir.channels() +
				" channels, convolver expects " + channels);
		}
		return prepareKernel(rir, sampleRate, blockFrames, maxPartitions);
	}

	/**
	 * Stateless RIR preparation: builds the partition spectra without touching
	 * any live convolver state, so it can run on a client/background thread.
	 */
	public static PreparedKernel prepareKernel(SpatialRir rir, int sampleRate,
											   int blockFrames,
											   int maxPartitions) {
		if (rir == null) {
			throw new IllegalArgumentException("rir must not be null");
		}
		if (rir.sampleRate() != sampleRate) {
			throw new IllegalArgumentException("RIR sample rate " +
				rir.sampleRate() + " does not match " + sampleRate);
		}
		int channels = rir.channels();
		if (channels <= 0) {
			throw new IllegalArgumentException("RIR needs channels");
		}
		int fftSize = blockFrames * 2;
		int frames = rir.frames();
		int partitions = Math.max(1,
			(frames + blockFrames - 1) / blockFrames);
		if (partitions > maxPartitions) {
			throw new IllegalArgumentException("RIR needs " + partitions +
				" partitions but capacity is " + maxPartitions +
				" (" + maxPartitions * blockFrames + " frames)");
		}
		double[][][] spectra = new double[channels][partitions][fftSize * 2];
		double[] segmentRe = new double[fftSize];
		double[] segmentIm = new double[fftSize];
		for (int channel = 0; channel < channels; channel++) {
			float[] taps = rir.samples()[channel];
			for (int partition = 0; partition < partitions; partition++) {
				Arrays.fill(segmentRe, 0.0);
				Arrays.fill(segmentIm, 0.0);
				int offset = partition * blockFrames;
				int copy = Math.min(blockFrames, frames - offset);
				for (int i = 0; i < copy; i++) {
					segmentRe[i] = taps[offset + i];
				}
				Fft.transform(segmentRe, segmentIm, false);
				interleave(segmentRe, segmentIm, spectra[channel][partition]);
			}
		}
		return new PreparedKernel(channels, sampleRate, blockFrames, partitions,
			rir.frames(), rir.lengthSeconds(), rir.roomVersion(),
			rir.speakerVersion(), rir.solverId(), spectra);
	}

	/** Publishes a prepared kernel; the next block starts a short crossfade. */
	public void swap(PreparedKernel kernel) {
		if (kernel == null) {
			throw new IllegalArgumentException("kernel must not be null");
		}
		if (kernel.channels != channels || kernel.sampleRate != sampleRate
			|| kernel.blockFrames != blockFrames) {
			throw new IllegalArgumentException(
				"kernel format does not match this convolver");
		}
		pending = kernel;
	}

	/** Convenience for offline use: prepare and publish in one call. */
	public void swap(SpatialRir rir) {
		swap(prepare(rir));
	}

	public void reset() {
		for (double[][] channel : history) {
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
		for (float[] channel : outputFifo) {
			Arrays.fill(channel, 0.0f);
		}
		historyHead = 0;
		inputFill = 0;
		fifoHead = 0;
		fifoCount = 0;
		fading = null;
		fadeRemaining = 0;
		mode = MODE_NONE;
	}

	/**
	 * Streaming API: consumes arbitrary frame counts and writes the same number
	 * of output frames. The first block introduces {@link #latencyFrames()}
	 * frames of delay. Do not mix with {@link #processBlock( float[][], int,
	 * float[][])} without {@link #reset()}.
	 */
	public void process(float[][] input, int frames, float[][] output) {
		validate(input, frames, "input");
		validate(output, frames, "output");
		if (mode == MODE_BLOCK) {
			throw new IllegalStateException(
				"reset before switching from processBlock to process");
		}
		mode = MODE_STREAM;
		if (frames == 0) {
			return;
		}
		for (int frame = 0; frame < frames; frame++) {
			for (int channel = 0; channel < channels; channel++) {
				inputBlock[channel][inputFill] = input[channel][frame];
			}
			inputFill++;
			if (inputFill == blockFrames) {
				streamBlock();
				inputFill = 0;
			}
			if (fifoCount > 0) {
				for (int channel = 0; channel < channels; channel++) {
					output[channel][frame] = outputFifo[channel][fifoHead];
				}
				fifoHead++;
				if (fifoHead == fifoCapacity) {
					fifoHead = 0;
				}
				fifoCount--;
			} else {
				for (int channel = 0; channel < channels; channel++) {
					output[channel][frame] = 0.0f;
				}
			}
		}
	}

	/**
	 * Whole-block API: processes exactly one input block and returns that same
	 * block with no additional delay. {@code frames} may be smaller than
	 * {@link #blockFrames()} only for the final partial block; shorter blocks
	 * are zero-padded and still advance the internal history by one full block.
	 * Do not mix with {@link #process(float[][], int, float[][])} without
	 * {@link #reset()}.
	 */
	public void processBlock(float[][] input, int frames, float[][] output) {
		validate(input, frames, "input");
		validate(output, frames, "output");
		if (frames > blockFrames) {
			throw new IllegalArgumentException(
				"block has " + frames + " frames, maximum " + blockFrames);
		}
		if (mode == MODE_STREAM) {
			throw new IllegalStateException(
				"reset before switching from process to processBlock");
		}
		mode = MODE_BLOCK;
		if (frames == 0) {
			return;
		}
		for (int channel = 0; channel < channels; channel++) {
			for (int i = 0; i < frames; i++) {
				inputBlock[channel][i] = input[channel][i];
			}
			Arrays.fill(inputBlock[channel], frames, blockFrames, 0.0f);
		}
		computeBlock();
		for (int channel = 0; channel < channels; channel++) {
			System.arraycopy(blockOutput[channel], 0, output[channel], 0,
				frames);
		}
	}

	private void streamBlock() {
		computeBlock();
		for (int i = 0; i < blockFrames; i++) {
			int index = fifoHead + fifoCount;
			if (index >= fifoCapacity) {
				index -= fifoCapacity;
			}
			for (int channel = 0; channel < channels; channel++) {
				outputFifo[channel][index] = blockOutput[channel][i];
			}
			fifoCount++;
		}
	}

	private void computeBlock() {
		applyPending();

		PreparedKernel kernel = current;
		for (int channel = 0; channel < channels; channel++) {
			Arrays.fill(segmentRe, 0.0);
			Arrays.fill(segmentIm, 0.0);
			for (int i = 0; i < blockFrames; i++) {
				segmentRe[i] = previousBlock[channel][i];
				segmentRe[blockFrames + i] = inputBlock[channel][i];
			}
			Fft.transform(segmentRe, segmentIm, false);
			interleave(segmentRe, segmentIm, history[channel][historyHead]);

			if (kernel != null) {
				convolve(kernel, channel, blockOut);
			} else {
				Arrays.fill(blockOut, 0.0);
			}

			if (fading != null && fadeRemaining > 0 && kernel != null) {
				convolve(fading, channel, fadeOut);
				int fade = Math.min(fadeRemaining, blockFrames);
				double start = 1.0 - fadeRemaining / (double) crossfadeFrames;
				double end = 1.0 - (fadeRemaining - fade)
					/ (double) crossfadeFrames;
				for (int i = 0; i < fade; i++) {
					double weight = fade == 1 ? end
						: start + (end - start) * i / (double) (fade - 1);
					blockOut[i] = fadeOut[i] * (1.0 - weight)
						+ blockOut[i] * weight;
				}
			}

			if (kernel == null) {
				for (int i = 0; i < blockFrames; i++) {
					blockOutput[channel][i] = 0.0f;
				}
			} else {
				for (int i = 0; i < blockFrames; i++) {
					blockOutput[channel][i] = (float) blockOut[i];
				}
			}

			System.arraycopy(inputBlock[channel], 0, previousBlock[channel], 0,
				blockFrames);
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
	}

	private void applyPending() {
		PreparedKernel next = pending;
		if (next == null || next == current) {
			return;
		}
		pending = null;
		fading = current;
		current = next;
		fadeRemaining = fading == null ? 0 : crossfadeFrames;
	}

	/**
	 * Computes one output block for one channel. {@code historyHead} must
	 * already point at the segment that ends with the current input block.
	 */
	private void convolve(PreparedKernel kernel, int channel, double[] out) {
		Arrays.fill(accumRe, 0.0);
		Arrays.fill(accumIm, 0.0);
		int partitions = Math.min(kernel.partitions, maxPartitions);
		double[][][] spectra = kernel.spectra;
		for (int partition = 0; partition < partitions; partition++) {
			int index = historyHead - partition;
			if (index < 0) {
				index += maxPartitions;
			}
			double[] inputSpectrum = history[channel][index];
			double[] kernelSpectrum = spectra[channel][partition];
			for (int bin = 0; bin < fftSize; bin++) {
				int i = bin << 1;
				double xr = inputSpectrum[i];
				double xi = inputSpectrum[i + 1];
				double hr = kernelSpectrum[i];
				double hi = kernelSpectrum[i + 1];
				accumRe[bin] += xr * hr - xi * hi;
				accumIm[bin] += xr * hi + xi * hr;
			}
		}
		Fft.transform(accumRe, accumIm, true);
		for (int i = 0; i < blockFrames; i++) {
			out[i] = accumRe[blockFrames + i];
		}
	}

	private static void interleave(double[] re, double[] im, double[] target) {
		for (int i = 0, j = 0; i < re.length; i++, j += 2) {
			target[j] = re[i];
			target[j + 1] = im[i];
		}
	}

	private void validate(float[][] buffers, int frames, String name) {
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

	private static int maxPartitionsFor(double seconds, int sampleRate,
										int blockFrames) {
		if (!(seconds > 0.0)) {
			throw new IllegalArgumentException(
				"max RIR seconds must be positive");
		}
		int frames = (int) Math.ceil(seconds * sampleRate);
		return Math.max(1, (frames + blockFrames - 1) / blockFrames);
	}

	/**
	 * Immutable partition spectra ready for {@link #swap(PreparedKernel)}.
	 */
	public static final class PreparedKernel {
		private final int channels;
		private final int sampleRate;
		private final int blockFrames;
		private final int partitions;
		private final int frames;
		private final double lengthSeconds;
		private final long roomVersion;
		private final long speakerVersion;
		private final String solverId;
		private final double[][][] spectra;

		private PreparedKernel(int channels, int sampleRate, int blockFrames,
							   int partitions, int frames,
							   double lengthSeconds, long roomVersion,
							   long speakerVersion, String solverId,
							   double[][][] spectra) {
			this.channels = channels;
			this.sampleRate = sampleRate;
			this.blockFrames = blockFrames;
			this.partitions = partitions;
			this.frames = frames;
			this.lengthSeconds = lengthSeconds;
			this.roomVersion = roomVersion;
			this.speakerVersion = speakerVersion;
			this.solverId = solverId;
			this.spectra = spectra;
		}

		public int channels() {
			return channels;
		}

		public int sampleRate() {
			return sampleRate;
		}

		public int partitions() {
			return partitions;
		}

		public int frames() {
			return frames;
		}

		public double lengthSeconds() {
			return lengthSeconds;
		}

		public long roomVersion() {
			return roomVersion;
		}

		public long speakerVersion() {
			return speakerVersion;
		}

		public String solverId() {
			return solverId;
		}
	}
}
