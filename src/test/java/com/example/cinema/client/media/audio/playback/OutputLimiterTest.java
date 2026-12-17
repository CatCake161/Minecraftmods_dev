package com.example.cinema.client.media.audio.playback;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OutputLimiterTest {
	private static final float EPS = 1.0e-6f;

	@Test
	void ceilingIsMinus03Dbfs() {
		assertEquals(Math.pow(10.0, -0.3 / 20.0),
			OutputLimiter.CEILING_LINEAR, 1.0e-6);
	}

	@Test
	void quietMixPassesThrough() {
		assertEquals(1.0f, OutputLimiter.gainFor(0.0f), EPS);
		assertEquals(1.0f, OutputLimiter.gainFor(0.5f), EPS);
		assertEquals(1.0f,
			OutputLimiter.gainFor(OutputLimiter.CEILING_LINEAR), EPS);
	}

	@Test
	void loudMixIsScaledToTheCeiling() {
		float predicted = 2.0f;
		float gain = OutputLimiter.gainFor(predicted);
		assertEquals(OutputLimiter.CEILING_LINEAR, predicted * gain, 1.0e-6f);
	}

	@Test
	void customCeilingScalesTheMixToThatCeiling() {
		float predicted = 2.0f;
		float ceilingDb = -6.0f;
		float ceilingLinear = (float) Math.pow(10.0, ceilingDb / 20.0);
		float gain = OutputLimiter.gainFor(predicted, ceilingDb);
		assertEquals(ceilingLinear, predicted * gain, 1.0e-6f);
		assertEquals(1.0f, OutputLimiter.gainFor(ceilingLinear * 0.5f, ceilingDb),
			EPS);
	}

	@Test
	void invalidCeilingFallsBackToTheDefault() {
		assertEquals(OutputLimiter.gainFor(2.0f),
			OutputLimiter.gainFor(2.0f, Float.NaN), EPS);
		assertEquals(OutputLimiter.gainFor(2.0f),
			OutputLimiter.gainFor(2.0f, 3.0f), EPS);
	}

	@Test
	void bypassTargetsUnityGain() {
		assertEquals(1.0f, OutputLimiter.targetGain(10.0f, -6.0f, false), EPS);
		assertEquals(OutputLimiter.gainFor(10.0f, -6.0f),
			OutputLimiter.targetGain(10.0f, -6.0f, true), EPS);
	}

	@Test
	void releaseTimeChangesTheRecoveryRate() {
		float fast = OutputLimiter.advance(0.5f, 1.0f, 0.005, 0.1);
		float slow = OutputLimiter.advance(0.5f, 1.0f, 0.005, 0.8);
		assertTrue(fast > slow);
		assertTrue(slow > 0.5f);
		assertEquals(OutputLimiter.advance(0.5f, 1.0f, 0.005),
			OutputLimiter.advance(0.5f, 1.0f, 0.005, Double.NaN), EPS);
		assertEquals(OutputLimiter.advance(1.0f, 0.5f, 0.005, 0.1),
			OutputLimiter.advance(1.0f, 0.5f, 0.005, 0.8), EPS);
	}

	@Test
	void attackUsesThreeMillisecondTimeConstant() {
		float attacked = OutputLimiter.advance(1.0f, 0.5f, 0.003);
		assertEquals(1.0f - 0.5 * (1.0 - Math.exp(-1.0)), attacked, 1.0e-4f);
		assertTrue(attacked > 0.5f && attacked < 1.0f);
		assertEquals(0.5f, OutputLimiter.advance(1.0f, 0.5f, 0.015), 0.005f);
	}

	@Test
	void attackIsFastAndReleaseIsSmooth() {
		float attacked = OutputLimiter.advance(1.0f, 0.5f, 0.005);
		assertTrue(attacked > 0.5f && attacked < 1.0f);
		float released = OutputLimiter.advance(0.5f, 1.0f, 0.005);
		assertTrue(released > 0.5f);
		assertTrue(released < 1.0f);
		assertEquals(1.0f, OutputLimiter.advance(0.5f, 1.0f, 10.0),
			1.0e-4f);
	}

	@Test
	void reductionDbIsPositive() {
		assertEquals(0.0f, OutputLimiter.reductionDb(1.0f), EPS);
		assertEquals(6.0206f, OutputLimiter.reductionDb(0.5f), 1.0e-3f);
		assertEquals(0.0f, OutputLimiter.reductionDb(0.0f), EPS);
	}

	@Test
	void blockPeakHonoursTheUploadFormat() {
		float[] samples = {0.2f, -1.5f, 0.7f};
		assertEquals(1.5f, OutputLimiter.blockPeak(samples, 3, false), EPS);
		assertEquals(1.0f, OutputLimiter.blockPeak(samples, 3, true), EPS);
	}

	@Test
	void blockPeakTreatsNonFiniteSamplesAsClipping() {
		assertEquals(Float.MAX_VALUE,
			OutputLimiter.blockPeak(new float[]{Float.NaN}, 1, false), 0.0f);
		assertEquals(Float.MAX_VALUE,
			OutputLimiter.blockPeak(new float[]{Float.POSITIVE_INFINITY},
				1, false), 0.0f);
		assertEquals(Float.MAX_VALUE,
			OutputLimiter.blockPeak(new float[]{Float.NEGATIVE_INFINITY},
				1, false), 0.0f);
		assertEquals(1.0f,
			OutputLimiter.blockPeak(new float[]{Float.NaN}, 1, true), 0.0f);
		assertEquals(1.0f,
			OutputLimiter.blockPeak(new float[]{Float.POSITIVE_INFINITY},
				1, true), 0.0f);
	}
}
