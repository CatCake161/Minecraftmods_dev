package com.example.cinema.client.media.audio.rir;

import com.example.cinema.client.media.audio.dsp.Biquad;
import com.example.cinema.client.media.audio.dsp.CudaRayTracer;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LateRirComposerTest {
	private static final int SAMPLE_RATE = 8_000;
	private static final int FRAMES = 1_200;
	private static final int INPUTS = 6;
	private static final int OUTPUTS = 2;

	@Test
	void keepsEarlyTapsAndReplacesLateOnset() {
		float[][][] taps = new float[INPUTS][OUTPUTS][FRAMES];
		taps[0][0][100] = 1.0f;
		taps[0][0][500] = 0.5f;
		taps[1][1][800] = 0.5f;
		LegacyTapBaker.BakedMatrix baked = LegacyTapBaker.BakedMatrix.of(
			SAMPLE_RATE, taps);
		LateRirComposer.Parameters parameters = new LateRirComposer.Parameters(
			SAMPLE_RATE, FRAMES, 0.05, 0.02, 3_000.0, 42L);
		LegacyTapBaker.BakedMatrix composed =
			LateRirComposer.compose(baked, parameters);

		assertEquals(1.0f, composed.sample(0, 0, 100), 1.0e-6);
		// The late region is now a continuous tail, not a single tap.
		assertTrue(Math.abs(composed.sample(0, 0, 1_000)) > 1.0e-6);
		double late = 0.0;
		for (int i = 500; i < FRAMES; i++) {
			late += composed.sample(0, 0, i) * composed.sample(0, 0, i);
		}
		assertTrue(late > 0.0, "tail should be present");
	}

	@Test
	void earlyTapsStillProduceATailAfterOnset() {
		float[][][] taps = new float[INPUTS][OUTPUTS][FRAMES];
		taps[0][0][10] = 0.5f;
		LegacyTapBaker.BakedMatrix baked = LegacyTapBaker.BakedMatrix.of(
			SAMPLE_RATE, taps);
		LateRirComposer.Parameters parameters = new LateRirComposer.Parameters(
			SAMPLE_RATE, FRAMES, 0.05, 0.01, 3_000.0, 11L);
		LegacyTapBaker.BakedMatrix composed =
			LateRirComposer.compose(baked, parameters);
		double tail = 0.0;
		for (int i = 500; i < FRAMES; i++) {
			double value = composed.sample(0, 0, i);
			tail += value * value;
		}
		assertTrue(tail > 1.0e-9,
			"early taps must still seed a continuous tail after onset");
	}

	@Test
	void preservesLateEnergyPerPair() {
		float[][][] taps = new float[INPUTS][OUTPUTS][FRAMES];
		for (int i = 300; i < 1_000; i += 37) {
			taps[2][1][i] = (float) (Math.sin(i * 0.1) * 0.1);
		}
		LegacyTapBaker.BakedMatrix baked = LegacyTapBaker.BakedMatrix.of(
			SAMPLE_RATE, taps);
		LateRirComposer.Parameters parameters = new LateRirComposer.Parameters(
			SAMPLE_RATE, FRAMES, 0.04, 0.02, 3_000.0, 7L);
		LegacyTapBaker.BakedMatrix composed =
			LateRirComposer.compose(baked, parameters);

		double before = 0.0;
		double after = 0.0;
		for (int i = 0; i < FRAMES; i++) {
			double value = composed.sample(2, 1, i);
			after += value * value;
			if (i < parameters.onsetSeconds() * SAMPLE_RATE) {
				before += value * value;
			}
		}
		double original = 0.0;
		for (int i = 0; i < FRAMES; i++) {
			double value = baked.sample(2, 1, i);
			original += value * value;
		}
		assertTrue(before <= original + 1.0e-9);
		assertTrue(after / Math.max(original, 1.0e-12) > 0.5,
			"composed energy should stay in the same range");
		assertTrue(after / Math.max(original, 1.0e-12) < 2.0);
	}

	@Test
	void sameSeedIsDeterministicAndDifferentSeedChangesTail() {
		float[][][] taps = new float[INPUTS][OUTPUTS][FRAMES];
		taps[3][0][400] = 0.2f;
		LegacyTapBaker.BakedMatrix baked = LegacyTapBaker.BakedMatrix.of(
			SAMPLE_RATE, taps);
		LateRirComposer.Parameters first = new LateRirComposer.Parameters(
			SAMPLE_RATE, FRAMES, 0.03, 0.01, 3_000.0, 99L);
		LateRirComposer.Parameters second = new LateRirComposer.Parameters(
			SAMPLE_RATE, FRAMES, 0.03, 0.01, 3_000.0, 100L);
		LegacyTapBaker.BakedMatrix a = LateRirComposer.compose(baked, first);
		LegacyTapBaker.BakedMatrix b = LateRirComposer.compose(baked, first);
		LegacyTapBaker.BakedMatrix c = LateRirComposer.compose(baked, second);
		boolean differs = false;
		for (int i = 500; i < FRAMES; i++) {
			assertEquals(a.sample(3, 0, i), b.sample(3, 0, i), 1.0e-9);
			if (Math.abs(a.sample(3, 0, i) - c.sample(3, 0, i)) > 1.0e-6) {
				differs = true;
			}
		}
		assertTrue(differs, "different seed should change the tail");
	}

	@Test
	void tailBandsShapeTheContinuousTail() {
		int rate = 48_000;
		int frames = 4_096;
		float[][][] taps = new float[INPUTS][OUTPUTS][frames];
		// A single late tap feeds the pair energy; it is past the short fade,
		// so the measured output is the synthetic continuous tail.
		taps[0][0][200] = 0.5f;
		LegacyTapBaker.BakedMatrix baked = LegacyTapBaker.BakedMatrix.of(
			rate, taps);
		float[][] flatBands = new float[INPUTS][];
		flatBands[0] = new float[]{1.0f, 1.0f, 1.0f, 1.0f, 1.0f, 1.0f, 1.0f,
			1.0f};
		float[][] darkBands = new float[INPUTS][];
		darkBands[0] = new float[]{1.0f, 1.0f, 1.0f, 0.5f, 0.25f, 0.125f,
			0.0625f, 0.0625f};
		LateRirComposer.Parameters flat = new LateRirComposer.Parameters(
			rate, frames, 0.0, 0.002, 7_000.0, 5L, flatBands);
		LateRirComposer.Parameters dark = new LateRirComposer.Parameters(
			rate, frames, 0.0, 0.002, 7_000.0, 5L, darkBands);
		LegacyTapBaker.BakedMatrix flatTail = LateRirComposer.compose(baked,
			flat);
		LegacyTapBaker.BakedMatrix darkTail = LateRirComposer.compose(baked,
			dark);

		double flatHigh = magnitude(flatTail, 8_000.0, rate, frames);
		double darkHigh = magnitude(darkTail, 8_000.0, rate, frames);
		double flatMid = magnitude(flatTail, 1_000.0, rate, frames);
		System.out.printf(java.util.Locale.ROOT,
			"[tail-bands] flat1k=%.5f flat8k=%.5f dark8k=%.5f%n",
			flatMid, flatHigh, darkHigh);
		assertTrue(flatHigh > 0.0 && flatMid > 0.0);
		assertTrue(darkHigh < flatHigh * 0.6,
			"dark tail bands must cut 8 kHz: flat=" + flatHigh + " dark="
				+ darkHigh);
	}

	@Test
	void edrProfileGivesBandsTheirOwnDecay() {
		int rate = 48_000;
		int frames = rate;
		float[][][] taps = new float[INPUTS][OUTPUTS][frames];
		taps[0][0][100] = 0.5f;
		LegacyTapBaker.BakedMatrix baked = LegacyTapBaker.BakedMatrix.of(
			rate, taps);
		// Band 2 (1 kHz) decays slowly, band 5 (8 kHz) decays fast, then swap.
		LateTailProfile slowLow = profile(0.98, 0.45);
		LateTailProfile slowHigh = profile(0.45, 0.98);
		LateRirComposer.Parameters lowParameters =
			new LateRirComposer.Parameters(rate, frames, 0.02, 0.005,
				7_000.0, 17L, slowLow);
		LateRirComposer.Parameters highParameters =
			new LateRirComposer.Parameters(rate, frames, 0.02, 0.005,
				7_000.0, 17L, slowHigh);
		LegacyTapBaker.BakedMatrix low = LateRirComposer.compose(baked,
			lowParameters);
		LegacyTapBaker.BakedMatrix high = LateRirComposer.compose(baked,
			highParameters);

		double low1k = bandDecay(low, 1_000.0, rate, frames);
		double high1k = bandDecay(high, 1_000.0, rate, frames);
		double low8k = bandDecay(low, 8_000.0, rate, frames);
		double high8k = bandDecay(high, 8_000.0, rate, frames);
		System.out.printf(java.util.Locale.ROOT,
			"[edr-profile] 1k slow/fast=%.1f/%.1f dB/s 8k slow/fast=%.1f/%.1f"
				+ " dB/s%n", low1k, high1k, low8k, high8k);
		assertTrue(Math.abs(low1k) < Math.abs(high1k) * 0.5,
			"1 kHz must decay slowly when its EDR band decays slowly");
		assertTrue(Math.abs(high8k) < Math.abs(low8k) * 0.5,
			"8 kHz must decay slowly when its EDR band decays slowly");
	}

	private static LateTailProfile profile(double lowRatio, double highRatio) {
		int bins = 32;
		int bands = LateTailProfile.BANDS;
		float[] edr = new float[INPUTS * bins * bands];
		for (int bin = 0; bin < bins; bin++) {
			for (int band = 0; band < bands; band++) {
				double ratio = band == 2 ? lowRatio
					: band == 5 ? highRatio : 0.10;
				edr[bin * bands + band] = (float) Math.pow(ratio, bin);
			}
		}
		return LateTailProfile.fromEdr(edr, bins,
			CudaRayTracer.EDR_BIN_SECONDS, INPUTS, bands);
	}

	/** Energy decay slope of one band in the late window, in dB/s. */
	private static double bandDecay(LegacyTapBaker.BakedMatrix baked,
									double centreHz, int sampleRate,
									int frames) {
		Biquad section = Biquad.bandPass(centreHz, 1.2, sampleRate);
		double z1 = 0.0;
		double z2 = 0.0;
		int window = Math.max(1, (int) Math.round(0.02 * sampleRate));
		int first = (int) Math.round(0.25 * sampleRate);
		double sx = 0.0;
		double sy = 0.0;
		double sxx = 0.0;
		double sxy = 0.0;
		int points = 0;
		double energy = 0.0;
		for (int i = 0; i < frames; i++) {
			double x = baked.sample(0, 0, i);
			double y = section.b0() * x + z1;
			z1 = section.b1() * x - section.a1() * y + z2;
			z2 = section.b2() * x - section.a2() * y;
			if (i < first) {
				continue;
			}
			energy += y * y;
			if ((i - first + 1) % window == 0) {
				double time = (i - first) / (double) sampleRate;
				double level = 10.0 * Math.log10(
					Math.max(1.0e-20, energy / window));
				sx += time;
				sy += level;
				sxx += time * time;
				sxy += time * level;
				points++;
				energy = 0.0;
			}
		}
		double denominator = points * sxx - sx * sx;
		return Math.abs(denominator) < 1.0e-12 ? 0.0
			: (points * sxy - sx * sy) / denominator;
	}

	@Test
	void zeroMatrixStaysSilent() {
		float[][][] taps = new float[INPUTS][OUTPUTS][FRAMES];
		LegacyTapBaker.BakedMatrix baked = LegacyTapBaker.BakedMatrix.of(
			SAMPLE_RATE, taps);
		LegacyTapBaker.BakedMatrix composed = LateRirComposer.compose(baked,
			LateRirComposer.Parameters.defaults(SAMPLE_RATE, FRAMES, 1L));
		for (int input = 0; input < INPUTS; input++) {
			for (int output = 0; output < OUTPUTS; output++) {
				for (int i = 0; i < FRAMES; i++) {
					assertEquals(0.0f, composed.sample(input, output, i));
				}
			}
		}
	}

	@Test
	void rejectsMismatchedParameters() {
		float[][][] taps = new float[INPUTS][OUTPUTS][FRAMES];
		LegacyTapBaker.BakedMatrix baked = LegacyTapBaker.BakedMatrix.of(
			SAMPLE_RATE, taps);
		org.junit.jupiter.api.Assertions.assertThrows(
			IllegalArgumentException.class, () -> LateRirComposer.compose(
				baked, new LateRirComposer.Parameters(SAMPLE_RATE, FRAMES + 1,
					0.1, 0.05, 3_000.0, 1L)));
	}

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
