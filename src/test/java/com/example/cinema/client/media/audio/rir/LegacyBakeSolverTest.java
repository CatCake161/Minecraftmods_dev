package com.example.cinema.client.media.audio.rir;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LegacyBakeSolverTest {
	private static final int SAMPLE_RATE = 8_000;
	private static final int BLOCK = 128;

	@Test
	void fractionalDelaySplitsOneTap() {
		LegacyBakeSolver.DirectSpeaker speaker =
			new LegacyBakeSolver.DirectSpeaker(0, new float[]{1.0f},
				0.5 / SAMPLE_RATE, 0.8);
		SpatialRir rir = LegacyBakeSolver.bakeDirect(SAMPLE_RATE, 8, speaker,
			1L, 2L);
		assertEquals(1, rir.channels());
		assertEquals(0.4f, rir.samples()[0][0], 1.0e-6);
		assertEquals(0.4f, rir.samples()[0][1], 1.0e-6);
		assertEquals("legacy-bake", rir.solverId());
	}

	@Test
	void bakedRirMatchesDelayPlusFirRendering() {
		float[] taps = randomTaps(64, 77L);
		double delaySeconds = 3.25 / SAMPLE_RATE;
		double gain = 0.7;
		LegacyBakeSolver.DirectSpeaker speaker =
			new LegacyBakeSolver.DirectSpeaker(2, taps, delaySeconds, gain);
		int rirFrames = 512;
		SpatialRir rir = LegacyBakeSolver.bakeDirect(SAMPLE_RATE, rirFrames,
			speaker, 3L, 4L);

		PartitionedConvolver convolver = new PartitionedConvolver(1,
			SAMPLE_RATE, BLOCK, 8);
		convolver.swap(rir);
		int latency = convolver.latencyFrames();
		int inputFrames = 300;
		int feedFrames = inputFrames + latency + rirFrames + BLOCK;
		float[][] feed = new float[1][feedFrames];
		Random random = new Random(991L);
		for (int i = 0; i < inputFrames; i++) {
			feed[0][i] = (float) (random.nextGaussian() * 0.2);
		}
		float[][] output = new float[1][feedFrames];
		int offset = 0;
		while (offset < feedFrames) {
			int count = Math.min(53, feedFrames - offset);
			float[][] in = new float[1][count];
			float[][] out = new float[1][count];
			System.arraycopy(feed[0], offset, in[0], 0, count);
			convolver.process(in, count, out);
			System.arraycopy(out[0], 0, output[0], offset, count);
			offset += count;
		}

		double delayFrames = delaySeconds * SAMPLE_RATE;
		double peak = 0.0;
		double error = 0.0;
		for (int n = 0; n < inputFrames; n++) {
			double expected = 0.0;
			for (int k = 0; k < taps.length; k++) {
				expected += gain * taps[k]
					* delayed(feed[0], n - k, delayFrames);
			}
			peak = Math.max(peak, Math.abs(expected));
			error = Math.max(error,
				Math.abs(output[0][latency + n] - expected));
		}
		assertTrue(error / Math.max(peak, 1.0e-12) < 1.0e-6,
			"baked direct error " + error + " peak " + peak);
	}

	@Test
	void bakesMultipleSpeakersIntoOneRir() {
		LegacyBakeSolver.DirectSpeaker left = new LegacyBakeSolver.DirectSpeaker(
			0, new float[]{1.0f}, 0.001, 0.5);
		LegacyBakeSolver.DirectSpeaker right = new LegacyBakeSolver.DirectSpeaker(
			1, new float[]{1.0f, -0.25f}, 0.002, 0.25);
		SpatialRir rir = LegacyBakeSolver.bakeDirect(SAMPLE_RATE, 64,
			List.of(left, right), 5L, 6L);
		assertEquals(2, rir.channels());
		assertEquals(64, rir.frames());
		assertTrue(rir.samples()[0][8] > 0.0);
		assertTrue(rir.samples()[1][16] > 0.0);
	}

	@Test
	void rejectsEmptyOrInvalidInput() {
		assertThrows(IllegalArgumentException.class, () -> LegacyBakeSolver
			.bakeDirect(SAMPLE_RATE, 64, List.of(), 0L, 0L));
		assertThrows(IllegalArgumentException.class, () -> LegacyBakeSolver
			.bakeDirect(0, 64, List.of(new LegacyBakeSolver.DirectSpeaker(
				0, new float[]{1.0f}, 0.0, 1.0)), 0L, 0L));
		assertThrows(IllegalArgumentException.class, () -> LegacyBakeSolver
			.bakeDirect(SAMPLE_RATE, 0, List.of(
				new LegacyBakeSolver.DirectSpeaker(0, new float[]{1.0f}, 0.0,
					1.0)), 0L, 0L));
		assertThrows(IllegalArgumentException.class,
			() -> new LegacyBakeSolver.DirectSpeaker(-1, new float[]{1.0f},
				0.0, 1.0));
	}

	private static float[] randomTaps(int length, long seed) {
		Random random = new Random(seed);
		float[] taps = new float[length];
		for (int i = 0; i < length; i++) {
			taps[i] = (float) (random.nextGaussian() * 0.05);
		}
		return taps;
	}

	private static double delayed(float[] input, int index, double delayFrames) {
		double position = index - delayFrames;
		int first = (int) Math.floor(position);
		double fraction = position - first;
		double value = 0.0;
		if (first >= 0 && first < input.length) {
			value += input[first] * (1.0 - fraction);
		}
		int second = first + 1;
		if (fraction > 0.0 && second >= 0 && second < input.length) {
			value += input[second] * fraction;
		}
		return value;
	}
}
