package com.example.cinema.client.media.audio.rir;

import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PartitionedConvolverTest {
	private static final int SAMPLE_RATE = 8_000;
	private static final int BLOCK = 128;

	@Test
	void matchesDirectConvolutionForEveryChunkSize() {
		int rirFrames = 357;
		int inputFrames = 565;
		Random random = new Random(20261203L);
		float[][] rirSamples = new float[2][rirFrames];
		float[][] input = new float[2][inputFrames];
		for (int channel = 0; channel < 2; channel++) {
			for (int i = 0; i < rirFrames; i++) {
				rirSamples[channel][i] = (float) (random.nextGaussian() * 0.1);
			}
			for (int i = 0; i < inputFrames; i++) {
				input[channel][i] = (float) (random.nextGaussian() * 0.2);
			}
		}
		SpatialRir rir = new SpatialRir(SAMPLE_RATE, 2, rirSamples, 0.0, 0.0,
			1L, 2L, "test");

		PartitionedConvolver convolver = new PartitionedConvolver(2,
			SAMPLE_RATE, BLOCK, 8);
		convolver.swap(rir);

		int latency = convolver.latencyFrames();
		int feedFrames = inputFrames + latency + rirFrames + BLOCK;
		float[][] feed = new float[2][feedFrames];
		for (int channel = 0; channel < 2; channel++) {
			System.arraycopy(input[channel], 0, feed[channel], 0, inputFrames);
		}
		float[][] output = new float[2][feedFrames];
		int offset = 0;
		int[] chunks = {97, 1, 64, 233, 17};
		int chunkIndex = 0;
		while (offset < feedFrames) {
			int count = Math.min(chunks[chunkIndex % chunks.length],
				feedFrames - offset);
			float[][] in = new float[2][count];
			float[][] out = new float[2][count];
			for (int channel = 0; channel < 2; channel++) {
				System.arraycopy(feed[channel], offset, in[channel], 0, count);
			}
			convolver.process(in, count, out);
			for (int channel = 0; channel < 2; channel++) {
				System.arraycopy(out[channel], 0, output[channel], offset,
					count);
			}
			offset += count;
			chunkIndex++;
		}

		for (int channel = 0; channel < 2; channel++) {
			double[] expected = direct(input[channel], rirSamples[channel],
				inputFrames);
			double peak = 0.0;
			double error = 0.0;
			for (int i = 0; i < inputFrames; i++) {
				peak = Math.max(peak, Math.abs(expected[i]));
				error = Math.max(error,
					Math.abs(output[channel][latency + i] - expected[i]));
			}
			assertTrue(error / Math.max(peak, 1.0e-12) < 1.0e-6,
				"channel " + channel + " error " + error + " peak " + peak);
		}
	}

	@Test
	void crossfadeReachesNewKernelAfterSwap() {
		int frames = 1_024;
		PartitionedConvolver convolver = new PartitionedConvolver(1,
			SAMPLE_RATE, BLOCK, 8);
		convolver.swap(kernel(1.0f, frames));
		frames(convolver, new float[1][BLOCK * 4]);
		convolver.swap(kernel(0.5f, frames));
		frames(convolver, new float[1][BLOCK * 4]);

		float[][] impulse = new float[1][BLOCK * 2];
		impulse[0][0] = 1.0f;
		float[][] output = new float[1][BLOCK * 2];
		convolver.process(impulse, BLOCK * 2, output);

		assertEquals(0.5,
			output[0][convolver.latencyFrames()], 1.0e-5);
	}

	@Test
	void channelsUseTheirOwnRirChannel() {
		int rirFrames = 32;
		float[][] samples = new float[2][rirFrames];
		samples[0][0] = 1.0f;
		samples[1][10] = 1.0f;
		PartitionedConvolver convolver = new PartitionedConvolver(2,
			SAMPLE_RATE, BLOCK, 2);
		convolver.swap(new SpatialRir(SAMPLE_RATE, 2, samples, 0.0, 0.0,
			0L, 0L, "test"));

		float[][] input = new float[2][BLOCK + 64];
		input[0][0] = 1.0f;
		input[1][0] = 1.0f;
		float[][] output = new float[2][BLOCK + 64];
		convolver.process(input, input[0].length, output);

		int latency = convolver.latencyFrames();
		assertEquals(1.0, output[0][latency], 1.0e-6);
		assertEquals(0.0, output[1][latency], 1.0e-6);
		assertEquals(1.0, output[1][latency + 10], 1.0e-6);
	}

	@Test
	void blockApiAddsNoDelayAndMatchesDirect() {
		int rirFrames = 300;
		int blocks = 5;
		Random random = new Random(2026L);
		float[] rirSamples = new float[rirFrames];
		float[] input = new float[BLOCK * blocks];
		for (int i = 0; i < rirFrames; i++) {
			rirSamples[i] = (float) (random.nextGaussian() * 0.1);
		}
		for (int i = 0; i < input.length; i++) {
			input[i] = (float) (random.nextGaussian() * 0.2);
		}
		PartitionedConvolver convolver = new PartitionedConvolver(1,
			SAMPLE_RATE, BLOCK, 8);
		convolver.swap(new SpatialRir(SAMPLE_RATE, 1,
			new float[][]{rirSamples}, 0.0, 0.0, 0L, 0L, "test"));
		assertEquals(0, convolver.blockLatencyFrames());

		float[][] output = new float[1][input.length];
		for (int block = 0; block < blocks; block++) {
			float[][] in = new float[1][BLOCK];
			float[][] out = new float[1][BLOCK];
			System.arraycopy(input, block * BLOCK, in[0], 0, BLOCK);
			convolver.processBlock(in, BLOCK, out);
			System.arraycopy(out[0], 0, output[0], block * BLOCK, BLOCK);
		}

		double[] expected = direct(input, rirSamples, input.length);
		double peak = 0.0;
		double error = 0.0;
		for (int i = 0; i < input.length; i++) {
			peak = Math.max(peak, Math.abs(expected[i]));
			error = Math.max(error, Math.abs(output[0][i] - expected[i]));
		}
		assertTrue(error / Math.max(peak, 1.0e-12) < 1.0e-6,
			"block API error " + error + " peak " + peak);
	}

	@Test
	void rejectsMixingStreamingAndBlockApis() {
		PartitionedConvolver convolver = new PartitionedConvolver(1,
			SAMPLE_RATE, BLOCK, 4);
		convolver.swap(kernel(1.0f, BLOCK));
		float[][] in = new float[1][BLOCK];
		float[][] out = new float[1][BLOCK];
		convolver.process(in, BLOCK, out);
		assertThrows(IllegalStateException.class,
			() -> convolver.processBlock(in, BLOCK, out));
		convolver.reset();
		convolver.processBlock(in, BLOCK, out);
		assertThrows(IllegalStateException.class,
			() -> convolver.process(in, BLOCK, out));
	}

	@Test
	void rejectsIncompatibleRir() {
		PartitionedConvolver convolver = new PartitionedConvolver(1,
			SAMPLE_RATE, BLOCK, 2);
		PartitionedConvolver.PreparedKernel kernel = convolver.prepare(
			new SpatialRir(SAMPLE_RATE, 1, new float[][]{new float[16]},
				0.0, 0.0, 0L, 0L, "test"));
		assertEquals(1, kernel.channels());
		assertEquals(1, kernel.partitions());

		assertThrows(IllegalArgumentException.class, () -> convolver.prepare(
			new SpatialRir(SAMPLE_RATE, 2,
				new float[][]{new float[16], new float[16]},
				0.0, 0.0, 0L, 0L, "test")));
		assertThrows(IllegalArgumentException.class, () -> convolver.prepare(
			new SpatialRir(SAMPLE_RATE * 2, 1,
				new float[][]{new float[16]}, 0.0, 0.0, 0L, 0L, "test")));
		assertThrows(IllegalArgumentException.class, () -> convolver.prepare(
			new SpatialRir(SAMPLE_RATE, 1,
				new float[][]{new float[BLOCK * 3]}, 0.0, 0.0, 0L, 0L,
				"test")));
	}

	@Test
	void kernelKeepsVersionAndSolverMetadata() {
		PartitionedConvolver convolver = new PartitionedConvolver(1,
			SAMPLE_RATE, BLOCK, 4);
		PartitionedConvolver.PreparedKernel kernel = convolver.prepare(
			new SpatialRir(SAMPLE_RATE, 1, new float[][]{new float[BLOCK]},
				0.0, 0.25, 11L, 12L, "legacy-bake"));
		assertEquals(11L, kernel.roomVersion());
		assertEquals(12L, kernel.speakerVersion());
		assertEquals("legacy-bake", kernel.solverId());
		assertEquals(0.25, kernel.lengthSeconds(), 1.0e-12);
		assertEquals(BLOCK, convolver.latencyFrames() + 1);
	}

	private static SpatialRir kernel(float firstTap, int frames) {
		float[][] samples = new float[1][frames];
		samples[0][0] = firstTap;
		return new SpatialRir(SAMPLE_RATE, 1, samples, 0.0, 0.0, 0L, 0L,
			"test");
	}

	private static void frames(PartitionedConvolver convolver,
							   float[][] input) {
		float[][] output = new float[input.length][input[0].length];
		convolver.process(input, input[0].length, output);
	}

	private static double[] direct(float[] input, float[] rir, int frames) {
		double[] output = new double[frames];
		for (int n = 0; n < frames; n++) {
			double sum = 0.0;
			int limit = Math.min(n, rir.length - 1);
			for (int k = 0; k <= limit; k++) {
				sum += input[n - k] * (double) rir[k];
			}
			output[n] = sum;
		}
		return output;
	}
}
