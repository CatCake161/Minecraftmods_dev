package com.example.cinema.client.media.audio.rir;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HybridRirComposerTest {
	private static final int SAMPLE_RATE = 48_000;

	@Test
	void keepsLowAndHighBands() {
		int frames = SAMPLE_RATE / 2;
		SpatialRir low = rir(frames, 100.0, "low");
		SpatialRir high = rir(frames, 5_000.0, "high");
		SpatialRir hybrid = HybridRirComposer.compose(low, high, 800.0);

		assertEquals(frames, hybrid.frames());
		assertEquals(1, hybrid.channels());
		assertTrue(hybrid.solverId().contains("low"));
		assertTrue(hybrid.solverId().contains("high"));

		double lowRms = rms(hybrid.samples()[0], frames / 2, frames);
		double highRms = bandRms(hybrid.samples()[0], frames / 2, frames,
			5_000.0);
		assertTrue(lowRms > 0.3, "100 Hz should survive: " + lowRms);
		assertTrue(highRms > 0.05, "5 kHz should survive: " + highRms);
	}

	@Test
	void zeroPadsDifferentLengths() {
		SpatialRir low = rir(1_000, 100.0, "low");
		SpatialRir high = rir(2_000, 5_000.0, "high");
		SpatialRir hybrid = HybridRirComposer.compose(low, high, 800.0);
		assertEquals(2_000, hybrid.frames());
	}

	@Test
	void rejectsMismatchedInputs() {
		SpatialRir low = rir(100, 100.0, "low");
		SpatialRir wrongRate = new SpatialRir(8_000, 1,
			new float[][]{new float[100]}, 0.0, 0.0, 0L, 0L, "high");
		assertThrows(IllegalArgumentException.class,
			() -> HybridRirComposer.compose(low, wrongRate, 800.0));

		SpatialRir wrongChannels = new SpatialRir(SAMPLE_RATE, 2,
			new float[][]{new float[100], new float[100]}, 0.0, 0.0,
			0L, 0L, "high");
		assertThrows(IllegalArgumentException.class,
			() -> HybridRirComposer.compose(low, wrongChannels, 800.0));
	}

	private static SpatialRir rir(int frames, double frequency, String id) {
		float[] samples = new float[frames];
		for (int i = 0; i < frames; i++) {
			samples[i] = (float) Math.sin(
				2.0 * Math.PI * frequency * i / SAMPLE_RATE);
		}
		return new SpatialRir(SAMPLE_RATE, 1, new float[][]{samples},
			0.0, 0.0, 3L, 4L, id);
	}

	private static double rms(float[] samples, int from, int to) {
		double sum = 0.0;
		for (int i = from; i < to; i++) {
			sum += samples[i] * samples[i];
		}
		return Math.sqrt(sum / (to - from));
	}

	private static double bandRms(float[] samples, int from, int to,
								  double frequency) {
		double re = 0.0;
		double im = 0.0;
		for (int i = from; i < to; i++) {
			double phase = 2.0 * Math.PI * frequency * i / SAMPLE_RATE;
			re += samples[i] * Math.cos(phase);
			im += samples[i] * Math.sin(phase);
		}
		return 2.0 * Math.sqrt(re * re + im * im) / (to - from);
	}
}
