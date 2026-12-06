package com.example.cinema.client.media.audio.rir;

import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MatrixPartitionedConvolverTest {
	private static final int SAMPLE_RATE = 8_000;
	private static final int BLOCK = 128;
	private static final int INPUTS = 6;

	@Test
	void matchesDirectMatrixConvolution() {
		int outputs = 3;
		int rirFrames = 300;
		int frames = BLOCK * 5;
		Random random = new Random(77L);
		float[][][] rirs = new float[INPUTS][outputs][rirFrames];
		for (int input = 0; input < INPUTS; input++) {
			for (int output = 0; output < outputs; output++) {
				for (int i = 0; i < rirFrames; i++) {
					rirs[input][output][i] =
						(float) (random.nextGaussian() * 0.05);
				}
			}
		}
		// One silent pair exercises the sparse storage path.
		java.util.Arrays.fill(rirs[INPUTS - 1][outputs - 1], 0.0f);
		LegacyTapBaker.BakedMatrix matrix = LegacyTapBaker.BakedMatrix.of(
			SAMPLE_RATE, rirs);

		MatrixPartitionedConvolver convolver = new MatrixPartitionedConvolver(
			INPUTS, outputs, SAMPLE_RATE, BLOCK, 0.1);
		convolver.swap(matrix);
		assertEquals(0, convolver.latencyFrames());

		float[][] input = new float[INPUTS][frames];
		for (int channel = 0; channel < INPUTS; channel++) {
			for (int i = 0; i < frames; i++) {
				input[channel][i] = (float) (random.nextGaussian() * 0.2);
			}
		}
		float[][] output = new float[outputs][frames];
		for (int block = 0; block < frames / BLOCK; block++) {
			float[][] in = new float[INPUTS][BLOCK];
			float[][] out = new float[outputs][BLOCK];
			for (int channel = 0; channel < INPUTS; channel++) {
				System.arraycopy(input[channel], block * BLOCK, in[channel], 0,
					BLOCK);
			}
			convolver.processBlock(in, BLOCK, out);
			for (int channel = 0; channel < outputs; channel++) {
				System.arraycopy(out[channel], 0, output[channel],
					block * BLOCK, BLOCK);
			}
		}
		assertEquals(INPUTS * outputs - 1,
			convolver.currentMatrix().pairCount());

		double peak = 0.0;
		double error = 0.0;
		for (int out = 0; out < outputs; out++) {
			for (int n = 0; n < frames; n++) {
				double expected = 0.0;
				for (int in = 0; in < INPUTS; in++) {
					int limit = Math.min(n, rirFrames - 1);
					for (int k = 0; k <= limit; k++) {
						expected += input[in][n - k]
							* (double) rirs[in][out][k];
					}
				}
				peak = Math.max(peak, Math.abs(expected));
				error = Math.max(error,
					Math.abs(output[out][n] - expected));
			}
		}
		assertTrue(error / Math.max(peak, 1.0e-12) < 1.0e-6,
			"matrix error " + error + " peak " + peak);
	}

	@Test
	void partialFinalBlockIsZeroPadded() {
		int outputs = 1;
		int rirFrames = 64;
		float[][][] rirs = new float[INPUTS][outputs][rirFrames];
		for (int input = 0; input < INPUTS; input++) {
			rirs[input][0][input] = 1.0f;
		}
		MatrixPartitionedConvolver convolver = new MatrixPartitionedConvolver(
			INPUTS, outputs, SAMPLE_RATE, BLOCK, 0.05);
		convolver.swap(LegacyTapBaker.BakedMatrix.of(SAMPLE_RATE, rirs));

		float[][] input = new float[INPUTS][BLOCK + 37];
		input[0][0] = 1.0f;
		input[5][0] = 0.5f;
		float[][] output = new float[outputs][BLOCK + 37];
		float[][] first = new float[INPUTS][BLOCK];
		float[][] firstOut = new float[outputs][BLOCK];
		for (int channel = 0; channel < INPUTS; channel++) {
			System.arraycopy(input[channel], 0, first[channel], 0, BLOCK);
		}
		convolver.processBlock(first, BLOCK, firstOut);
		float[][] rest = new float[INPUTS][37];
		float[][] restOut = new float[outputs][37];
		for (int channel = 0; channel < INPUTS; channel++) {
			System.arraycopy(input[channel], BLOCK, rest[channel], 0, 37);
		}
		convolver.processBlock(rest, 37, restOut);
		System.arraycopy(firstOut[0], 0, output[0], 0, BLOCK);
		System.arraycopy(restOut[0], 0, output[0], BLOCK, 37);

		assertEquals(1.0, output[0][0], 1.0e-6);
		assertEquals(0.5, output[0][5], 1.0e-6);
	}

	@Test
	void rejectsWrongShapeAndCapacity() {
		float[][][] rirs = new float[INPUTS][2][300];
		LegacyTapBaker.BakedMatrix matrix = LegacyTapBaker.BakedMatrix.of(
			SAMPLE_RATE, rirs);
		MatrixPartitionedConvolver convolver = new MatrixPartitionedConvolver(
			INPUTS, 2, SAMPLE_RATE, BLOCK, 0.01);
		org.junit.jupiter.api.Assertions.assertThrows(
			IllegalArgumentException.class, () -> convolver.prepare(matrix));
	}
}
