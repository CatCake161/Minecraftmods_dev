package com.example.cinema.client.media.audio.rir;

import com.example.cinema.client.media.audio.dsp.HighFrequencyBands;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LateTailProfileTest {
	private static final int BINS = 8;
	private static final int BANDS = HighFrequencyBands.COUNT;
	private static final int INPUTS = 6;
	private static final double BIN_SECONDS = 0.08;

	@Test
	void keepsTheEdrChannelBinBandLayout() {
		float[] edr = new float[INPUTS * BINS * BANDS];
		int input = 2;
		int band = 4;
		for (int bin = 0; bin < BINS; bin++) {
			edr[(input * BINS + bin) * BANDS + band] = 1.0f;
		}
		LateTailProfile profile = LateTailProfile.fromEdr(edr, BINS,
			BIN_SECONDS, INPUTS, BANDS);
		assertNotNull(profile);
		assertEquals(INPUTS, profile.inputs());
		assertEquals(BANDS, profile.bands());
		assertEquals(BINS, profile.bins());
		assertTrue(profile.hasInput(input));
		assertFalse(profile.hasInput(0), "only the written channel has data");
		assertTrue(profile.energyAt(input, band, 0.04) > 0.0);
		assertEquals(0.0, profile.energyAt(0, band, 0.04));
	}

	@Test
	void decaysAndExtrapolatesPastTheLastBin() {
		float[] edr = new float[INPUTS * BINS * BANDS];
		edr[0] = 1.0f;
		edr[BANDS] = 0.5f;
		LateTailProfile profile = LateTailProfile.fromEdr(edr, BINS,
			BIN_SECONDS, INPUTS, BANDS);
		assertNotNull(profile);
		double early = profile.energyAt(0, 0, 0.0);
		double later = profile.energyAt(0, 0, BIN_SECONDS * 1.5);
		double extrapolated = profile.energyAt(0, 0, BIN_SECONDS * 20.0);
		assertTrue(early > later, "energy must fall over time");
		assertTrue(later > 0.0);
		assertTrue(extrapolated >= 0.0);
		assertTrue(extrapolated <= later, "extrapolation must keep decaying");
	}

	@Test
	void rejectsEmptyOrShortGrids() {
		assertNull(LateTailProfile.fromEdr(null, BINS, BIN_SECONDS, INPUTS,
			BANDS));
		assertNull(LateTailProfile.fromEdr(new float[4], BINS, BIN_SECONDS,
			INPUTS, BANDS));
		assertNull(LateTailProfile.fromEdr(new float[INPUTS * BINS * BANDS],
			BINS, BIN_SECONDS, INPUTS, BANDS));
	}

	@Test
	void tiltIsDerivedFromTheBandSums() {
		float[] edr = new float[INPUTS * BINS * BANDS];
		for (int band = 0; band < BANDS; band++) {
			edr[band] = band == 0 ? 1.0f : 0.25f;
		}
		LateTailProfile profile = LateTailProfile.fromEdr(edr, BINS,
			BIN_SECONDS, INPUTS, BANDS);
		assertNotNull(profile);
		float[] tilt = profile.tilt(0);
		assertNotNull(tilt);
		assertEquals(1.0f, tilt[0], 1.0e-6);
		assertEquals(0.5f, tilt[3], 1.0e-3);
	}
}
