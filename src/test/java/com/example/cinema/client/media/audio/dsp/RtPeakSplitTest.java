package com.example.cinema.client.media.audio.dsp;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RtPeakSplitTest {
	@Test
	void strongEarlyTapBecomesPeakAndRestStaysDiffuse() {
		List<RtLateFieldBins.BinTap> taps = List.of(
			tap(0.05, 1.0),
			tap(0.10, 0.02),
			tap(0.30, 0.01),
			tap(0.40, 0.005));
		RtPeakSplit.Result result = RtPeakSplit.split(taps,
			new RtPeakSplit.Params(64, 12.0, 0.25));
		assertEquals(1, result.peaks().size());
		assertEquals(0.05, result.peaks().get(0).delaySeconds(), 1.0e-9);
		assertEquals(3, result.diffuse().size());
	}

	@Test
	void capsPeaksAndKeepsEveryTap() {
		List<RtLateFieldBins.BinTap> taps = List.of(
			tap(0.02, 1.0), tap(0.03, 0.9), tap(0.04, 0.8),
			tap(0.30, 0.0001));
		RtPeakSplit.Result result = RtPeakSplit.split(taps,
			new RtPeakSplit.Params(1, 0.0, 0.25));
		assertEquals(1, result.peaks().size());
		assertEquals(1.0, result.peaks().get(0).gain(), 1.0e-6);
		assertEquals(3, result.diffuse().size());
		assertEquals(4, result.peaks().size() + result.diffuse().size());
	}

	@Test
	void lowScatterLateTapIsKeptAsSpecularPeak() {
		RtLateFieldBins.BinTap specular = new RtLateFieldBins.BinTap(0, 0.40,
			1.0, new float[]{0.0f, 0.0f, -1.0f}, 0.5, 0, 0.1, 3);
		RtLateFieldBins.BinTap diffuse = new RtLateFieldBins.BinTap(0, 0.0,
			0.01, new float[]{0.0f, 0.0f, -1.0f}, 0.5, 0, 0.9, 3);
		RtPeakSplit.Result result = RtPeakSplit.split(
			List.of(specular, diffuse),
			new RtPeakSplit.Params(64, 0.0, 0.25, 0.35));
		assertEquals(1, result.peaks().size());
		assertEquals(0.40, result.peaks().get(0).delaySeconds(), 1.0e-9);
	}

	@Test
	void emptyInputStaysEmpty() {
		RtPeakSplit.Result result = RtPeakSplit.split(List.of(),
			RtPeakSplit.Params.defaults());
		assertTrue(result.peaks().isEmpty());
		assertTrue(result.diffuse().isEmpty());
	}

	private static RtLateFieldBins.BinTap tap(double delay, double gain) {
		return new RtLateFieldBins.BinTap(0, delay, gain,
			new float[]{0.0f, 0.0f, -1.0f}, 0.5, 0, 3);
	}
}
