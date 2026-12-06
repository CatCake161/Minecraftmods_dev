package com.example.cinema.client.media.audio.speaker;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Guards the offline directivity-IIR fitter. The real-profile study lives in
 * {@link DirectivityIirReport} and only runs on demand.
 */
class DirectivityIirFitTest {
	private static final double[] FREQUENCIES =
		DirectivityIirFit.decimate(
			DirectivityIirFit.logGrid(20.0, 20_000.0, 24),
			DirectivityIirFit.FIT_STRIDE);

	@Test
	void peakingFilterHasUnitGainFarFromCenter() {		DirectivityIirFit.Section section = new DirectivityIirFit.Section();
		section.f0 = 1_000.0;
		section.shape = 2.0;
		section.gainDb = 6.0;
		double[] coefficients = section.coefficients();

		assertEquals(0.0, DirectivityIirFit.sectionMagnitudeDb(section, coefficients,
			20.0), 0.2);
		assertEquals(0.0, DirectivityIirFit.sectionMagnitudeDb(section, coefficients,
			19_000.0), 0.5);
		assertEquals(6.0, DirectivityIirFit.sectionMagnitudeDb(section, coefficients,
			1_000.0), 1.0e-6);
	}

	@Test
	void shelfFiltersHitTheirNominalGain() {
		DirectivityIirFit.Section low = new DirectivityIirFit.Section();
		low.type = DirectivityIirFit.SectionType.LOW_SHELF;
		low.f0 = 200.0;
		low.shape = 1.0;
		low.gainDb = 6.0;
		assertEquals(6.0, DirectivityIirFit.sectionMagnitudeDb(low,
			low.coefficients(), 20.0), 0.6);

		DirectivityIirFit.Section high = new DirectivityIirFit.Section();
		high.type = DirectivityIirFit.SectionType.HIGH_SHELF;
		high.f0 = 4_000.0;
		high.shape = 1.0;
		high.gainDb = -6.0;
		assertEquals(-6.0, DirectivityIirFit.sectionMagnitudeDb(high,
			high.coefficients(), 19_000.0), 0.6);
	}

	@Test
	void cascadeRecoversSyntheticTarget() {
		DirectivityIirFit.Section first = new DirectivityIirFit.Section();
		first.f0 = 2_500.0;
		first.shape = 1.4;
		first.gainDb = -9.0;
		DirectivityIirFit.Section second = new DirectivityIirFit.Section();
		second.type = DirectivityIirFit.SectionType.HIGH_SHELF;
		second.f0 = 8_000.0;
		second.shape = 1.0;
		second.gainDb = -6.0;

		double[] target = new double[FREQUENCIES.length];
		for (int i = 0; i < FREQUENCIES.length; i++) {
			target[i] = DirectivityIirFit.sectionMagnitudeDb(first,
				first.coefficients(), FREQUENCIES[i])
				+ DirectivityIirFit.sectionMagnitudeDb(second,
				second.coefficients(), FREQUENCIES[i]);
		}

		DirectivityIirFit.Fit fit = DirectivityIirFit.fitCurve(target, FREQUENCIES, 4);
		double rms = DirectivityIirFit.rms(fit.errorsByCount[3]);

		System.out.printf("synthetic 4-section RMS %.4f dB%n", rms);
		assertTrue(rms < 0.1, "4 sections should recover a 2-section target: " + rms);
	}

	@Test
	void twoSectionTargetNeedsAtMostTwoSections() {
		DirectivityIirFit.Section first = new DirectivityIirFit.Section();
		first.f0 = 120.0;
		first.shape = 0.8;
		first.gainDb = 4.0;
		DirectivityIirFit.Section second = new DirectivityIirFit.Section();
		second.type = DirectivityIirFit.SectionType.HIGH_SHELF;
		second.f0 = 9_000.0;
		second.shape = 1.0;
		second.gainDb = -5.0;
		double[] target = new double[FREQUENCIES.length];
		for (int i = 0; i < FREQUENCIES.length; i++) {
			target[i] = DirectivityIirFit.sectionMagnitudeDb(first,
				first.coefficients(), FREQUENCIES[i])
				+ DirectivityIirFit.sectionMagnitudeDb(second,
				second.coefficients(), FREQUENCIES[i]);
		}
		DirectivityIirFit.Fit fit = DirectivityIirFit.fitCurve(target, FREQUENCIES, 4);
		double rms1 = DirectivityIirFit.rms(fit.errorsByCount[0]);
		double rms2 = DirectivityIirFit.rms(fit.errorsByCount[1]);
		System.out.printf("two-section target: 1 section %.4f dB, 2 sections %.4f dB%n",
			rms1, rms2);
		assertTrue(rms2 < 0.15, "2 sections should recover the target: " + rms2);
	}
}
