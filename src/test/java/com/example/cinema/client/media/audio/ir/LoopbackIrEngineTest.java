package com.example.cinema.client.media.audio.ir;

import com.example.cinema.client.media.audio.dsp.MinimumPhaseFir;
import com.example.cinema.client.media.audio.rir.SpatialRir;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class LoopbackIrEngineTest {
	private static final double EPS = 1.0e-12;

	@Test
	void bandLevelsIgnoreReceiverVolumeMuteAndLimiter() {
		LoopbackIrEngine.Levels full = LoopbackIrEngine.bandLevels(
			snapshot(1.0f, false, false), 80.0, 521.0);
		LoopbackIrEngine.Levels quiet = LoopbackIrEngine.bandLevels(
			snapshot(0.05f, false, true), 80.0, 521.0);
		LoopbackIrEngine.Levels muted = LoopbackIrEngine.bandLevels(
			snapshot(0.0f, true, false), 80.0, 521.0);

		assertEquals(full.noLowRms(), quiet.noLowRms(), EPS);
		assertEquals(full.lowRms(), quiet.lowRms(), EPS);
		assertEquals(full.noLowRms(), muted.noLowRms(), EPS);
		assertEquals(full.lowRms(), muted.lowRms(), EPS);
	}

	@Test
	void offlineDelayAndCaptureIncludeEventsBeyondLiveHistory() throws Exception {
		int eightSeconds = 8 * LoopbackIrEngine.SAMPLE_RATE;
		IrAcousticSnapshot snapshot = snapshot(1.0f, false, false,
			eightSeconds);
		assertEquals(8.0, LoopbackIrEngine.maxDelaySeconds(snapshot),
			1.0e-12);
		int sweepFrames = LoopbackIrEngine.SAMPLE_RATE;
		int expected = sweepFrames + eightSeconds
			+ (int) Math.ceil(LoopbackIrEngine.TAIL_SECONDS
				* LoopbackIrEngine.SAMPLE_RATE)
			+ LoopbackIrEngine.BLOCK_FRAMES;
		assertEquals(expected,
			LoopbackIrEngine.captureFramesFor(sweepFrames, 8.0));
		assertThrows(LoopbackIrEngine.UnavailableException.class,
			() -> LoopbackIrEngine.captureFramesFor(sweepFrames,
				Double.MAX_VALUE));
		assertThrows(LoopbackIrEngine.UnavailableException.class,
			() -> LoopbackIrEngine.captureFramesFor(sweepFrames,
				Double.NaN));
		assertThrows(LoopbackIrEngine.UnavailableException.class,
			() -> LoopbackIrEngine.captureFramesFor(sweepFrames, -1.0));
	}

	private static IrAcousticSnapshot snapshot(float masterGain, boolean muted,
											   boolean limiter) {
		return snapshot(masterGain, muted, limiter, 48_000);
	}

	private static IrAcousticSnapshot snapshot(float masterGain, boolean muted,
											   boolean limiter,
											   int lowFrames) {
		float[] low = new float[lowFrames];
		low[0] = 1.0f;
		SpatialRir lowRir = new SpatialRir(LoopbackIrEngine.SAMPLE_RATE, 1,
			new float[][]{low}, 0.0, lowFrames
				/ (double) LoopbackIrEngine.SAMPLE_RATE,
			0L, 0L, "test-low");
		return new IrAcousticSnapshot(
			new int[]{0},
			new float[][]{{0.0f, 0.0f, -1.0f}},
			new float[]{1.0f},
			new MinimumPhaseFir[]{MinimumPhaseFir.FLAT},
			new float[]{1.0f},
			new float[]{1.0f},
			new float[]{0.0f},
			List.of(),
			0, new float[0][], new int[0],
			List.of(), 0.0, 0.0f, 0.0, 0.0, false,
			limiter, -20.0f, 0.25,
			masterGain, muted,
			null, null, lowRir,
			0, 1.0f, 521.0, true);
	}
}
