package com.example.cinema.client.media.audio.ir;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class BlockFirTest {
	private static final int BLOCK = LoopbackIrEngine.BLOCK_FRAMES;

	@Test
	void blockConvolutionMatchesNaiveAcrossPartitions() {
		float[] taps = new float[1_300];
		for (int i = 0; i < taps.length; i++) {
			taps[i] = (float) (Math.sin(i * 0.017) * Math.exp(-i / 700.0));
		}
		int frames = 1_700;
		float[] input = new float[frames];
		for (int i = 0; i < frames; i++) {
			input[i] = (float) (Math.cos(i * 0.031)
				* (0.4 + 0.3 * Math.sin(i * 0.007)));
		}
		float[] expected = naive(input, taps);
		BlockFir fir = new BlockFir(BlockFir.prepare(taps));
		int blocks = (expected.length + BLOCK - 1) / BLOCK;
		float[] actual = new float[blocks * BLOCK];
		float[] block = new float[BLOCK];
		for (int b = 0; b < blocks; b++) {
			java.util.Arrays.fill(block, 0.0f);
			int count = Math.max(0,
				Math.min(BLOCK, frames - b * BLOCK));
			if (count > 0) {
				System.arraycopy(input, b * BLOCK, block, 0, count);
			}
			float[] out = fir.process(block);
			System.arraycopy(out, 0, actual, b * BLOCK, BLOCK);
		}
		double maxError = 0.0;
		for (int i = 0; i < expected.length; i++) {
			maxError = Math.max(maxError,
				Math.abs(actual[i] - expected[i]));
		}
		if (maxError > 1.0e-4) {
			assertEquals(0.0, maxError, 1.0e-4);
		}
	}

	private static float[] naive(float[] input, float[] taps) {
		float[] out = new float[input.length + taps.length - 1];
		for (int n = 0; n < out.length; n++) {
			double sum = 0.0;
			int start = Math.max(0, n - taps.length + 1);
			int end = Math.min(input.length - 1, n);
			for (int i = start; i <= end; i++) {
				sum += input[i] * (double) taps[n - i];
			}
			out[n] = (float) sum;
		}
		return out;
	}
}
