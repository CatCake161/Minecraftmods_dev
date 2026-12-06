package com.example.cinema.client.media.audio.ir;

import com.example.cinema.client.media.audio.dsp.MinimumPhaseFir;
import com.example.cinema.client.media.audio.rir.SpatialRir;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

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

	private static IrAcousticSnapshot snapshot(float masterGain, boolean muted,
											   boolean limiter) {
		float[] low = new float[48_000];
		low[0] = 1.0f;
		SpatialRir lowRir = new SpatialRir(48_000, 1,
			new float[][]{low}, 0.0, 1.0, 0L, 0L, "test-low");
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
