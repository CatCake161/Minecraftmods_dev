package com.example.cinema.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CinemaValidationTest {
	@Test
	void finiteAndRangeChecksRejectNonFiniteAndInvertedBounds() {
		assertTrue(CinemaValidation.isFinite(1.5));
		assertFalse(CinemaValidation.isFinite(Double.NaN));
		assertFalse(CinemaValidation.isFinite(Double.POSITIVE_INFINITY));
		assertFalse(CinemaValidation.isFinite(Double.NEGATIVE_INFINITY));

		assertTrue(CinemaValidation.isNonNegativeFinite(0.0));
		assertTrue(CinemaValidation.isNonNegativeFinite(1e300));
		assertFalse(CinemaValidation.isNonNegativeFinite(-0.001));
		assertFalse(CinemaValidation.isNonNegativeFinite(Double.NaN));
		assertFalse(CinemaValidation.isNonNegativeFinite(Double.POSITIVE_INFINITY));

		assertTrue(CinemaValidation.inRange(0.0, 0.0, 1.0));
		assertTrue(CinemaValidation.inRange(1.0, 0.0, 1.0));
		assertTrue(CinemaValidation.inRange(0.5, 0.0, 1.0));
		assertFalse(CinemaValidation.inRange(-0.1, 0.0, 1.0));
		assertFalse(CinemaValidation.inRange(1.1, 0.0, 1.0));
		assertFalse(CinemaValidation.inRange(Double.NaN, 0.0, 1.0));
		assertFalse(CinemaValidation.inRange(Double.POSITIVE_INFINITY, 0.0, 1.0));
		assertFalse(CinemaValidation.inRange(0.5, 1.0, 0.0));
		assertFalse(CinemaValidation.inRange(0.5, Double.NaN, 1.0));
		assertFalse(CinemaValidation.inRange(0.5, 0.0, Double.POSITIVE_INFINITY));
	}

	@Test
	void boundedCountRejectsNegativeAndCapsAtLimit() {
		assertEquals(5, CinemaValidation.boundedCount(5, 128));
		assertEquals(128, CinemaValidation.boundedCount(129, 128));
		assertEquals(0, CinemaValidation.boundedCount(0, 128));
		assertThrows(IllegalArgumentException.class,
			() -> CinemaValidation.boundedCount(-1, 128));
		assertThrows(IllegalArgumentException.class,
			() -> CinemaValidation.boundedCount(1, -1));
	}

	@Test
	void clampToRangeAlwaysProducesFiniteBoundedValue() {
		assertEquals(5.0, CinemaValidation.clampToRange(5.0, 0.0, 10.0));
		assertEquals(10.0, CinemaValidation.clampToRange(15.0, 0.0, 10.0));
		assertEquals(0.0, CinemaValidation.clampToRange(-5.0, 0.0, 10.0));
		assertEquals(0.0, CinemaValidation.clampToRange(Double.NaN, 0.0, 10.0));
		assertEquals(10.0, CinemaValidation.clampToRange(Double.POSITIVE_INFINITY, 0.0, 10.0));
		assertEquals(0.0, CinemaValidation.clampToRange(Double.NEGATIVE_INFINITY, 0.0, 10.0));
		assertThrows(IllegalArgumentException.class,
			() -> CinemaValidation.clampToRange(0.5, 1.0, 0.0));
		assertThrows(IllegalArgumentException.class,
			() -> CinemaValidation.clampToRange(0.5, 0.0, Double.NaN));
	}
}
