package com.example.cinema.client.media.audio.reflection;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LateReflectionAudibilityTest {
	@Test
	void directPowerSumsSquaresAndIgnoresInvalidAmplitudes() {
		assertEquals(0.09 + 0.16 + 0.25,
			LateReflectionAudibility.directPower(
				new double[]{0.3, 0.4, 0.5, -1.0, Double.NaN}),
			1.0e-12);
		assertEquals(0.0, LateReflectionAudibility.directPower(null));
	}

	@Test
	void amplitudeDbHandlesSilenceAndInfinity() {
		assertEquals(-6.020599913279624,
			LateReflectionAudibility.amplitudeDb(0.5), 1.0e-9);
		assertEquals(Double.NEGATIVE_INFINITY,
			LateReflectionAudibility.amplitudeDb(0.0));
		assertEquals(Double.POSITIVE_INFINITY,
			LateReflectionAudibility.amplitudeDb(Double.POSITIVE_INFINITY));
	}
}
