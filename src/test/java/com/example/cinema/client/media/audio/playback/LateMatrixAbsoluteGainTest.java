package com.example.cinema.client.media.audio.playback;

import com.example.cinema.client.media.audio.acousticfir.MaterialReflectionFilter;
import com.example.cinema.client.media.audio.reflection.LateReflectionBus;
import com.example.cinema.client.media.audio.rir.FastLateTapBaker;
import com.example.cinema.client.media.audio.rir.LegacyTapBaker;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LateMatrixAbsoluteGainTest {
	private static final int RATE = 48_000;

	@Test
	void matrixAbsoluteGainDoesNotFollowTheDirectTarget() {
		float absolute = CinemaAudioEngine.lateMatrixAbsoluteGain(
			CinemaAudioEngine.lateMatrixTrim(0.0));
		assertEquals(CinemaAudioEngine.OUTPUT_BASE_GAIN, absolute, 1.0e-6f,
			"0 dB matrix trim must equal the engine base gain");

		for (float directTarget : new float[]{0.02f, 0.5f, 20.0f}) {
			float scale = CinemaAudioEngine.lateMatrixMixScale(directTarget,
				absolute);
			assertTrue(scale > 0.0f);
			assertEquals(absolute, scale * directTarget, 1.0e-6f,
				"direct AL_GAIN must cancel out of the matrix level");
		}
	}

	@Test
	void matrixTrimIsIndependentOfLegacyWetTrim() {
		float unity = CinemaAudioEngine.lateMatrixAbsoluteGain(
			CinemaAudioEngine.lateMatrixTrim(0.0));
		float minusTwelve = CinemaAudioEngine.lateMatrixAbsoluteGain(
			CinemaAudioEngine.lateMatrixTrim(-12.0));
		assertEquals(Math.pow(10.0, -12.0 / 20.0), minusTwelve / unity,
			1.0e-6, "matrix trim must be its own dB scale");
	}

	@Test
	void bakedTapReachesTheMixAtItsAbsoluteGain() {
		float tapGain = 0.25f;
		LateReflectionBus.Tap tap = new LateReflectionBus.Tap(0, 0.0, tapGain,
			7_000.0, new float[]{0.0f, 0.0f, -1.0f}, new int[]{0},
			new float[]{1.0f}, "matrix-absolute",
			MaterialReflectionFilter.FLAT, 0);
		LegacyTapBaker.BakedMatrix baked = FastLateTapBaker.bake(List.of(tap),
			RATE, 512, 1, 0.01);
		double bakedSum = 0.0;
		for (int frame = 0; frame < 512; frame++) {
			bakedSum += baked.sample(0, 0, frame);
		}
		assertEquals(tapGain, bakedSum, 1.0e-3,
			"the baked impulse response must carry the tap gain");

		float absolute = CinemaAudioEngine.lateMatrixAbsoluteGain(
			CinemaAudioEngine.lateMatrixTrim(0.0));
		for (float directTarget : new float[]{0.02f, 0.5f, 20.0f}) {
			float scale = CinemaAudioEngine.lateMatrixMixScale(directTarget,
				absolute);
			float mixed = (float) bakedSum * scale * directTarget;
			assertEquals(tapGain * absolute, mixed, 1.0e-3f,
				"tap must reach the mix at tapGain * OUTPUT_BASE_GAIN");
		}
	}
}
