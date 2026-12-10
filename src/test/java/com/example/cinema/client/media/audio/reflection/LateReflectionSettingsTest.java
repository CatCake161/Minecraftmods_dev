package com.example.cinema.client.media.audio.reflection;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LateReflectionSettingsTest {
	@Test
	void matrixTrimIsIndependentOfLegacyWetTrim() {
		LateReflectionSettings settings = new LateReflectionSettings(
			true, -12.0, 0.0);
		assertEquals(-12.0, settings.wetGainDb(), 1.0e-9);
		assertEquals(0.0, settings.lateMatrixGainDb(), 1.0e-9);

		LateReflectionSettings legacy = new LateReflectionSettings(true, 6.0);
		assertEquals(6.0, legacy.wetGainDb(), 1.0e-9);
		assertEquals(LateReflectionSettings.DEFAULT_LATE_MATRIX_GAIN_DB,
			legacy.lateMatrixGainDb(), 1.0e-9);
	}
}
