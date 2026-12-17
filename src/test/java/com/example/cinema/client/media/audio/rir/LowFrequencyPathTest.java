package com.example.cinema.client.media.audio.rir;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LowFrequencyPathTest {
	private static final int SAMPLE_RATE = 8_000;
	private static final int BLOCK = 128;

	@Test
	void alignsAllSourcesByGlobalFirstArrival() {
		LowRirSet set = new LowRirSet(Path.of("test"), List.of(
			entry(1, 10), entry(2, 20)));
		LowFrequencyPath path = new LowFrequencyPath(2, SAMPLE_RATE, BLOCK,
			0.05);
		path.setPending(path.prepare(set));
		assertEquals(10, path.globalShift());
		assertEquals(90, path.preparedFrames());

		float[][] input = new float[2][BLOCK];
		input[0][0] = 1.0f;
		input[1][0] = 1.0f;
		float[][] output = new float[2][BLOCK];
		assertTrue(path.processBlock(input, BLOCK, output));
		assertEquals(1.0, output[0][0], 1.0e-5);
		assertEquals(1.0, output[1][10], 1.0e-5);
	}

	@Test
	void zeroPadsMissingSources() {
		LowRirSet set = new LowRirSet(Path.of("test"),
			List.of(entry(1, 4)));
		LowFrequencyPath path = new LowFrequencyPath(3, SAMPLE_RATE, BLOCK,
			0.05);
		path.setPending(path.prepare(set));
		float[][] input = new float[3][BLOCK];
		input[0][0] = 1.0f;
		float[][] output = new float[3][BLOCK];
		assertTrue(path.processBlock(input, BLOCK, output));
		assertEquals(1.0, output[0][0], 1.0e-5);
		assertEquals(0.0, output[1][0], 1.0e-6);
		assertEquals(0.0, output[2][0], 1.0e-6);
	}

	@Test
	void resetStateClearsHistoryButKeepsTheLoadedKernel() {
		LowRirSet set = new LowRirSet(Path.of("test"), List.of(entry(1, 1)));
		LowFrequencyPath path = new LowFrequencyPath(1, SAMPLE_RATE, BLOCK,
			0.05);
		path.setPending(path.prepare(set));
		float[][] input = new float[1][BLOCK];
		float[][] output = new float[1][BLOCK];
		input[0][0] = 1.0f;
		assertTrue(path.processBlock(input, BLOCK, output));
		assertTrue(hasEnergy(output), "impulse should produce low-path energy");

		path.resetState();
		assertTrue(path.hasKernel(), "resetState must keep the loaded kernel");
		assertNotNull(path.lastRir());
		float[][] zero = new float[1][BLOCK];
		assertTrue(path.processBlock(zero, BLOCK, output));
		assertTrue(!hasEnergy(output), "convolution history must be cleared");
		assertTrue(path.processBlock(input, BLOCK, output));
		assertTrue(hasEnergy(output), "the retained kernel should still convolve");
	}

	private static boolean hasEnergy(float[][] output) {
		for (float[] channel : output) {
			for (float value : channel) {
				if (Math.abs(value) > 1.0e-6f) {
					return true;
				}
			}
		}
		return false;
	}

	private static LowRirSet.Entry entry(int source, int delay) {
		float[] samples = new float[100];
		samples[delay] = 1.0f;
		SpatialRir rir = new SpatialRir(SAMPLE_RATE, 1,
			new float[][]{samples}, 0.0, 0.0, 0L, 0L, "test");
		return new LowRirSet.Entry(source, Path.of("src" + source + ".wav"),
			rir);
	}
}
