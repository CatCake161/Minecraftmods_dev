package com.example.cinema.util;

/**
 * Shared validation rules for numeric control values and bounded packet lists.
 */
public final class CinemaValidation {
	private CinemaValidation() {
	}

	public static boolean isFinite(double value) {
		return Double.isFinite(value);
	}

	public static boolean isNonNegativeFinite(double value) {
		return Double.isFinite(value) && value >= 0.0;
	}

	/**
	 * Inclusive range check that also rejects non-finite values and bounds.
	 */
	public static boolean inRange(double value, double min, double max) {
		return Double.isFinite(value) && Double.isFinite(min) && Double.isFinite(max)
			&& min <= max && value >= min && value <= max;
	}

	/**
	 * Validates a decoded collection count and caps it at {@code max}.
	 *
	 * @throws IllegalArgumentException when the count or cap is negative
	 */
	public static int boundedCount(int count, int max) {
		if (count < 0) {
			throw new IllegalArgumentException("Negative count: " + count);
		}
		if (max < 0) {
			throw new IllegalArgumentException("Negative count limit: " + max);
		}
		return Math.min(count, max);
	}

	/**
	 * Clamps a value into a finite inclusive range; NaN falls back to {@code min}.
	 */
	public static double clampToRange(double value, double min, double max) {
		if (!Double.isFinite(min) || !Double.isFinite(max) || min > max) {
			throw new IllegalArgumentException("Invalid range: " + min + ".." + max);
		}
		if (Double.isNaN(value)) {
			return min;
		}
		return Math.max(min, Math.min(max, value));
	}
}
