package com.example.cinema.client.media.audio.dsp;

import com.example.cinema.client.media.audio.acoustics.room.AcousticMaterial;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HighFrequencyBandsTest {
	@Test
	void airAbsorptionRisesWithFrequencyAndDistance() {
		float[] near = HighFrequencyBands.airGains(5.0, 20.0, 50.0, 101.325);
		float[] far = HighFrequencyBands.airGains(30.0, 20.0, 50.0, 101.325);
		assertTrue(near[0] > near[6], "250 Hz should survive better than 16 kHz");
		assertTrue(far[6] < near[6], "16 kHz should fall with distance");
		assertTrue(far[0] > far[6]);
		assertEquals(HighFrequencyBands.COUNT, near.length);
	}

	@Test
	void materialHighAbsorptionLowersHighBands() {
		AcousticMaterial material = new AcousticMaterial("test",
			0.1, 0.2, 0.8, 0.1, 0.1, 0.1);
		float[] gains = HighFrequencyBands.materialGains(material);
		assertEquals(Math.sqrt(0.9), gains[0], 1.0e-6);
		assertEquals(Math.sqrt(0.8), gains[2], 1.0e-6);
		assertEquals(Math.sqrt(0.2), gains[4], 1.0e-6);
		assertTrue(gains[0] > gains[4]);
	}

	@Test
	void combinedGainsIncludeBothTerms() {
		AcousticMaterial material = new AcousticMaterial("test",
			0.0, 0.0, 0.0, 0.0, 0.0, 0.0);
		float[] materialGains = HighFrequencyBands.materialGains(material);
		float[] airGains = HighFrequencyBands.airGains(20.0, 20.0, 50.0,
			101.325);
		float[] combined = HighFrequencyBands.combinedGains(material, 20.0,
			20.0, 50.0, 101.325);
		for (int band = 0; band < HighFrequencyBands.COUNT; band++) {
			assertEquals(materialGains[band] * airGains[band], combined[band],
				1.0e-6);
		}
	}

	@Test
	void airAttenuationMatchesTheGainCurve() {
		float[] alpha = HighFrequencyBands.airAttenuationNepersPerMeter(
			20.0, 50.0, 101.325);
		float[] gains = HighFrequencyBands.airGains(25.0, 20.0, 50.0, 101.325);
		for (int band = 0; band < HighFrequencyBands.COUNT; band++) {
			double expected = Math.exp(-alpha[band] * 25.0);
			assertEquals(expected, gains[band], 1.0e-6);
		}
		assertTrue(alpha[7] > alpha[0],
			"20 kHz must attenuate faster than 250 Hz");
	}

	@Test
	void relativeGainsAreFlatAtTheMidBand() {
		AcousticMaterial material = new AcousticMaterial("test",
			0.1, 0.2, 0.8, 0.1, 0.1, 0.1);
		float[] relative = HighFrequencyBands.relativeGains(material, 0.0,
			20.0, 50.0, 101.325);
		assertEquals(1.0, relative[2], 1.0e-6);
		assertEquals(Math.sqrt(0.2) / Math.sqrt(0.8), relative[4], 1.0e-6);
		assertTrue(relative[0] > relative[4],
			"a high-absorption material must tilt the high band down");
	}
}
