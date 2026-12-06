package com.example.cinema.client.media.audio.rir;

import com.example.cinema.client.media.audio.reflection.LateReflectionBus;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LegacyTapBakerTest {
	private static final int SAMPLE_RATE = 8_000;

	@Test
	void bakedMatrixMatchesTheLegacyBus() {
		List<LateReflectionBus.Tap> taps = List.of(
			new LateReflectionBus.Tap(0, 0.0009, 0.7, 9_000.0,
				new int[]{0, 2}, new float[]{0.9f, 0.435f}),
			new LateReflectionBus.Tap(1, 0.0037, 0.35, 2_500.0,
				new int[]{1}, new float[]{1.0f}),
			new LateReflectionBus.Tap(2, 0.0112, 0.2, 7_000.0,
				new int[]{2, 3}, new float[]{0.6f, 0.8f}),
			new LateReflectionBus.Tap(3, 0.02, 0.1, 4_000.0));

		int bakeFrames = 800;
		LegacyTapBaker.BakedMatrix baked = LegacyTapBaker.bake(taps, 4,
			SAMPLE_RATE, bakeFrames);
		assertEquals(4, baked.outputChannels());
		assertEquals(bakeFrames, baked.frames());
		assertTrue(baked.peak() > 0.0);

		int inputFrames = 400;
		Random random = new Random(4321L);
		float[][] input = new float[6][inputFrames];
		for (int channel = 0; channel < 6; channel++) {
			for (int i = 0; i < inputFrames; i++) {
				input[channel][i] = (float) (random.nextGaussian() * 0.1);
			}
		}

		LateReflectionBus bus = new LateReflectionBus(SAMPLE_RATE, 1_024,
			taps.size(), 0.0);
		bus.setOutputCount(4);
		bus.setTaps(taps);
		float[][] expected = new float[4][inputFrames];
		bus.process(input, inputFrames, expected);

		float[][] actual = render(baked, input, inputFrames);
		double peak = 0.0;
		double error = 0.0;
		for (int output = 0; output < 4; output++) {
			for (int i = 0; i < inputFrames; i++) {
				peak = Math.max(peak, Math.abs(expected[output][i]));
				error = Math.max(error,
					Math.abs(actual[output][i] - expected[output][i]));
			}
		}
		assertTrue(error / Math.max(peak, 1.0e-12) < 1.0e-6,
			"baked error " + error + " peak " + peak);
	}

	@Test
	void packagesOneInputChannelAsSpatialRir() {
		List<LateReflectionBus.Tap> taps = List.of(
			new LateReflectionBus.Tap(4, 0.002, 0.5, 6_000.0,
				new int[]{1}, new float[]{1.0f}));
		LegacyTapBaker.BakedMatrix baked = LegacyTapBaker.bake(taps, 2,
			SAMPLE_RATE, 128);
		SpatialRir rir = baked.toSpatialRir(4, 3L, 4L);
		assertEquals(2, rir.channels());
		assertEquals(128, rir.frames());
		assertEquals("legacy-bake", rir.solverId());
		assertEquals(3L, rir.roomVersion());
		assertEquals(4L, rir.speakerVersion());
		assertTrue(Math.abs(rir.samples()[1][16]) > 0.0);
	}

	@Test
	void rejectsInvalidSizes() {
		assertTrue(throwsIllegal(() -> LegacyTapBaker.bake(List.of(), 0,
			SAMPLE_RATE, 128)));
		assertTrue(throwsIllegal(() -> LegacyTapBaker.bake(List.of(), 2,
			1_000, 128)));
		assertTrue(throwsIllegal(() -> LegacyTapBaker.bake(List.of(), 2,
			SAMPLE_RATE, 0)));
		assertTrue(throwsIllegal(() -> LegacyTapBaker.bake(List.of(), 25,
			SAMPLE_RATE, 128)));
	}

	private static float[][] render(LegacyTapBaker.BakedMatrix baked,
									float[][] input, int frames) {
		float[][] output = new float[baked.outputChannels()][frames];
		for (int inputChannel = 0; inputChannel < baked.inputChannels();
			 inputChannel++) {
			float[][] rir = baked.rirForInput(inputChannel);
			for (int outputChannel = 0; outputChannel < baked.outputChannels();
				 outputChannel++) {
				for (int n = 0; n < frames; n++) {
					double sum = 0.0;
					int limit = Math.min(n, rir[outputChannel].length - 1);
					for (int k = 0; k <= limit; k++) {
						sum += input[inputChannel][n - k]
							* (double) rir[outputChannel][k];
					}
					output[outputChannel][n] += (float) sum;
				}
			}
		}
		return output;
	}

	private static boolean throwsIllegal(Runnable action) {
		try {
			action.run();
			return false;
		} catch (IllegalArgumentException expected) {
			return true;
		}
	}
}
