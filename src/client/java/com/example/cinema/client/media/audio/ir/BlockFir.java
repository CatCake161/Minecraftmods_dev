package com.example.cinema.client.media.audio.ir;

import java.util.Arrays;

/**
 * Streaming linear FIR convolution in fixed 512-frame blocks. The taps are
 * partitioned into 512-frame chunks and each chunk is transformed once; each
 * instance keeps only the FFT delay line, one overlap-add tail and its scratch
 * buffers, so memory no longer grows with the rendered length.
 */
final class BlockFir {
	static final int BLOCK_FRAMES = LoopbackIrEngine.BLOCK_FRAMES;
	static final int FFT_SIZE = BLOCK_FRAMES * 2;

	static final class Kernel {
		private final double[][] re;
		private final double[][] im;
		private final int partitions;

		private Kernel(double[][] re, double[][] im) {
			this.re = re;
			this.im = im;
			this.partitions = re.length;
		}

		int partitions() {
			return partitions;
		}
	}

	private final Kernel kernel;
	private final double[][] historyRe;
	private final double[][] historyIm;
	private final double[] inputRe = new double[FFT_SIZE];
	private final double[] inputIm = new double[FFT_SIZE];
	private final double[] sumRe = new double[FFT_SIZE];
	private final double[] sumIm = new double[FFT_SIZE];
	private final double[] tail = new double[BLOCK_FRAMES];
	private final float[] output = new float[BLOCK_FRAMES];
	private int historyIndex;

	BlockFir(Kernel kernel) {
		if (kernel == null || kernel.partitions <= 0) {
			throw new IllegalArgumentException("kernel needs at least one partition");
		}
		this.kernel = kernel;
		this.historyRe = new double[kernel.partitions][FFT_SIZE];
		this.historyIm = new double[kernel.partitions][FFT_SIZE];
	}

	static Kernel prepare(float[] taps) {
		if (taps == null || taps.length == 0) {
			throw new IllegalArgumentException("taps must not be empty");
		}
		int partitions = (taps.length + BLOCK_FRAMES - 1) / BLOCK_FRAMES;
		double[][] re = new double[partitions][FFT_SIZE];
		double[][] im = new double[partitions][FFT_SIZE];
		for (int partition = 0; partition < partitions; partition++) {
			int start = partition * BLOCK_FRAMES;
			int count = Math.min(BLOCK_FRAMES, taps.length - start);
			for (int i = 0; i < count; i++) {
				re[partition][i] = taps[start + i];
			}
			IrFft.transform(re[partition], im[partition], false);
		}
		return new Kernel(re, im);
	}

	/** Consumes exactly one input block and returns the matching output block. */
	float[] process(float[] input) {
		Arrays.fill(inputRe, 0.0);
		Arrays.fill(inputIm, 0.0);
		int count = Math.min(input.length, BLOCK_FRAMES);
		for (int i = 0; i < count; i++) {
			inputRe[i] = input[i];
		}
		int slot = historyIndex;
		IrFft.transform(inputRe, inputIm, false);
		System.arraycopy(inputRe, 0, historyRe[slot], 0, FFT_SIZE);
		System.arraycopy(inputIm, 0, historyIm[slot], 0, FFT_SIZE);

		Arrays.fill(sumRe, 0.0);
		Arrays.fill(sumIm, 0.0);
		int partitions = kernel.partitions;
		for (int partition = 0; partition < partitions; partition++) {
			int historySlot = slot - partition;
			if (historySlot < 0) {
				historySlot += partitions;
			}
			double[] xr = historyRe[historySlot];
			double[] xi = historyIm[historySlot];
			double[] hr = kernel.re[partition];
			double[] hi = kernel.im[partition];
			for (int i = 0; i < FFT_SIZE; i++) {
				sumRe[i] += xr[i] * hr[i] - xi[i] * hi[i];
				sumIm[i] += xr[i] * hi[i] + xi[i] * hr[i];
			}
		}
		IrFft.transform(sumRe, sumIm, true);
		for (int i = 0; i < BLOCK_FRAMES; i++) {
			output[i] = (float) (sumRe[i] + tail[i]);
			tail[i] = sumRe[BLOCK_FRAMES + i];
		}
		historyIndex = slot + 1;
		if (historyIndex >= partitions) {
			historyIndex = 0;
		}
		return output;
	}
}
