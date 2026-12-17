package com.example.cinema.client.media.audio.rir;

import com.example.cinema.client.media.audio.acousticfir.MaterialReflectionFilter;
import com.example.cinema.client.media.audio.reflection.LateReflectionBus;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FastLateTapBakerTest {
	private static final int SAMPLE_RATE = 8_000;
	private static final int FRAMES = 400;

	@Test
	void matchesTheFullLateBusBake() {
		List<LateReflectionBus.Tap> taps = List.of(
			new LateReflectionBus.Tap(0, 0.0009, 0.7, 9_000.0,
				new float[]{0.0f, 0.0f, -1.0f}, new int[]{0, 1},
				new float[]{0.8f, 0.6f}),
			new LateReflectionBus.Tap(1, 0.0037, 0.35, 2_500.0,
				new float[]{0.0f, 0.0f, -1.0f}, new int[]{1},
				new float[]{1.0f}),
			new LateReflectionBus.Tap(2, 0.0112, 0.2, 7_000.0,
				new float[]{0.6f, 0.0f, -0.8f}, new int[]{0, 1},
				new float[]{0.6f, 0.8f}));
		LegacyTapBaker.BakedMatrix reference = LegacyTapBaker.bake(taps, 2,
			SAMPLE_RATE, FRAMES);
		LegacyTapBaker.BakedMatrix fast = FastLateTapBaker.bake(taps,
			SAMPLE_RATE, FRAMES, 2, 0.02);

		double peak = 0.0;
		double error = 0.0;
		for (int input = 0; input < 6; input++) {
			for (int output = 0; output < 2; output++) {
				for (int i = 0; i < FRAMES; i++) {
					double a = reference.sample(input, output, i);
					double b = fast.sample(input, output, i);
					peak = Math.max(peak, Math.abs(a));
					error = Math.max(error, Math.abs(a - b));
				}
			}
		}
		assertTrue(error / Math.max(peak, 1.0e-12) < 1.0e-3,
			"bake error " + error + " peak " + peak);
	}

	@Test
	void respectsFractionalDelayAndWeights() {
		LateReflectionBus.Tap tap = new LateReflectionBus.Tap(0,
			0.5 / SAMPLE_RATE, 0.5, 10_000.0, new float[]{0.0f, 0.0f, -1.0f},
			new int[]{1}, new float[]{1.0f});
		LegacyTapBaker.BakedMatrix fast = FastLateTapBaker.bake(List.of(tap),
			SAMPLE_RATE, 32, 2, 0.005);
		assertEquals(0.25, fast.sample(0, 1, 0), 1.0e-5);
		assertEquals(0.25, fast.sample(0, 1, 1), 1.0e-5);
		assertEquals(0.0, fast.sample(0, 0, 0), 1.0e-6);
	}

	@Test
	void materialFilterChangesResponse() {
		MaterialReflectionFilter filter = MaterialReflectionFilter.of(null);
		assertTrue(filter.isFlat());
		LateReflectionBus.Tap tap = new LateReflectionBus.Tap(0, 0.001, 0.5,
			10_000.0, new float[]{0.0f, 0.0f, -1.0f}, new int[]{0},
			new float[]{1.0f}, "", filter, 0);
		LegacyTapBaker.BakedMatrix baked = FastLateTapBaker.bake(List.of(tap),
			SAMPLE_RATE, 32, 1, 0.005);
		assertEquals(0.5, baked.sample(0, 0, 8), 1.0e-4);
	}

	@Test
	void bandsShapeTheHighFrequencies() {
		int rate = 48_000;
		float[] bands = {1.0f, 1.0f, 1.0f, 0.5f, 0.25f, 0.125f, 0.0625f,
			0.0625f};
		LateReflectionBus.Tap tap = new LateReflectionBus.Tap(0, 0.0, 1.0,
			7_000.0, new float[]{0.0f, 0.0f, -1.0f}, new int[]{0},
			new float[]{1.0f}, "band", MaterialReflectionFilter.FLAT, 0,
			bands);
		LegacyTapBaker.BakedMatrix baked = FastLateTapBaker.bake(List.of(tap),
			rate, 2_048, 1, 0.04);
		double low = magnitude(baked, 1_000.0, rate, 2_048);
		double mid = magnitude(baked, 4_000.0, rate, 2_048);
		double high = magnitude(baked, 8_000.0, rate, 2_048);
		System.out.printf(java.util.Locale.ROOT,
			"[bands-eq] 1k=%.4f 4k=%.4f 8k=%.4f%n", low, mid, high);
		assertTrue(mid < low * 0.8,
			"4 kHz must be below 1 kHz: low=" + low + " mid=" + mid);
		assertTrue(high < low * 0.45,
			"8 kHz must be well below 1 kHz: low=" + low + " high=" + high);
		assertTrue(high < mid, "8 kHz must be below 4 kHz");
	}

	@Test
	void measuredBandsReplaceTheHeuristicDamping() {
		int rate = 48_000;
		LateReflectionBus.Tap damped = new LateReflectionBus.Tap(0, 0.0, 1.0,
			3_000.0, new float[]{0.0f, 0.0f, -1.0f}, new int[]{0},
			new float[]{1.0f}, "damped", MaterialReflectionFilter.FLAT, 0);
		float[] flatBands = {1.0f, 1.0f, 1.0f, 1.0f, 1.0f, 1.0f, 1.0f,
			1.0f};
		LateReflectionBus.Tap flat = new LateReflectionBus.Tap(0, 0.0, 1.0,
			3_000.0, new float[]{0.0f, 0.0f, -1.0f}, new int[]{0},
			new float[]{1.0f}, "flat", MaterialReflectionFilter.FLAT, 0,
			flatBands);
		LegacyTapBaker.BakedMatrix dampedBake = FastLateTapBaker.bake(
			List.of(damped), rate, 2_048, 1, 0.04);
		LegacyTapBaker.BakedMatrix flatBake = FastLateTapBaker.bake(
			List.of(flat), rate, 2_048, 1, 0.04);
		double dampedHigh = magnitude(dampedBake, 8_000.0, rate, 2_048);
		double flatHigh = magnitude(flatBake, 8_000.0, rate, 2_048);
		assertTrue(flatHigh > dampedHigh * 1.1,
			"flat measured bands must bypass the 3 kHz damping: damped="
				+ dampedHigh + " flat=" + flatHigh);
	}

	@Test
	void rejectsInvalidResponseAndShapeBounds() {
		assertThrows(IllegalArgumentException.class,
			() -> FastLateTapBaker.bake(List.of(), 0, 32, 1, 0.005));
		assertThrows(IllegalArgumentException.class,
			() -> FastLateTapBaker.bake(List.of(), SAMPLE_RATE, 0, 1, 0.005));
		assertThrows(IllegalArgumentException.class,
			() -> FastLateTapBaker.bake(List.of(), SAMPLE_RATE, 32, 0, 0.005));
		assertThrows(IllegalArgumentException.class,
			() -> FastLateTapBaker.bake(List.of(), SAMPLE_RATE, 32, 25, 0.005));
		for (double seconds : new double[]{0.0, -0.01, Double.NaN,
			Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY}) {
			assertThrows(IllegalArgumentException.class,
				() -> FastLateTapBaker.bake(List.of(), SAMPLE_RATE, 32, 1,
					seconds));
		}
		// Response frame limit.
		assertThrows(IllegalArgumentException.class,
			() -> FastLateTapBaker.bake(List.of(), 1, 32, 1, 8_000_001.0));
		assertThrows(IllegalArgumentException.class,
			() -> FastLateTapBaker.bake(List.of(), 1, 32, 1,
				Double.MAX_VALUE));
		// Total output sample limit.
		assertThrows(IllegalArgumentException.class,
			() -> FastLateTapBaker.bake(List.of(), SAMPLE_RATE, 222_223, 24,
				0.001));
	}

	@Test
	void skipsHugeOrOutOfRangeDelaysWithoutOverflow() {
		LateReflectionBus.Tap huge = new LateReflectionBus.Tap(0,
			1.0e300, 1.0, 9_000.0, new float[]{0.0f, 0.0f, -1.0f},
			new int[]{1}, new float[]{1.0f});
		LegacyTapBaker.BakedMatrix baked = FastLateTapBaker.bake(
			List.of(huge), SAMPLE_RATE, 32, 2, 0.005);
		for (int input = 0; input < 6; input++) {
			for (int output = 0; output < 2; output++) {
				for (int frame = 0; frame < 32; frame++) {
					assertEquals(0.0f, baked.sample(input, output, frame));
				}
			}
		}
	}

	@Test
	void clampsOrSkipsInvalidTapScalars() {
		LateReflectionBus.Tap nan = new LateReflectionBus.Tap(0,
			Double.NaN, Double.NaN, Double.NaN,
			new float[]{0.0f, 0.0f, -1.0f}, new int[]{0},
			new float[]{1.0f});
		LegacyTapBaker.BakedMatrix baked = FastLateTapBaker.bake(
			List.of(nan), SAMPLE_RATE, 16, 1, 0.004);
		assertEquals(1, baked.outputChannels());
		assertEquals(0.0f, baked.sample(0, 0, 0));
	}

	/** One-sided DFT magnitude of one baked impulse response. */
	private static double magnitude(LegacyTapBaker.BakedMatrix baked,
									double frequencyHz, int sampleRate,
									int frames) {
		double re = 0.0;
		double im = 0.0;
		for (int n = 0; n < frames; n++) {
			double value = baked.sample(0, 0, n);
			double phase = 2.0 * Math.PI * frequencyHz * n / sampleRate;
			re += value * Math.cos(phase);
			im -= value * Math.sin(phase);
		}
		return Math.hypot(re, im);
	}
}
