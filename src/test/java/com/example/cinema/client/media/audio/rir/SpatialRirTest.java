package com.example.cinema.client.media.audio.rir;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SpatialRirTest {
	@Test
	void copiesSamplesSoPublishingIsImmutable() {
		float[][] source = {new float[]{1.0f, 2.0f}, new float[]{3.0f, 4.0f}};
		SpatialRir rir = new SpatialRir(48_000, 2, source, 0.0, 0.0,
			7L, 9L, "legacy-bake");
		source[0][0] = 99.0f;

		assertEquals(1.0f, rir.samples()[0][0]);
		assertEquals(2, rir.frames());
		assertEquals(2.0 / 48_000.0, rir.lengthSeconds(), 1.0e-12);
		assertEquals(7L, rir.roomVersion());
		assertEquals(9L, rir.speakerVersion());
		assertEquals("legacy-bake", rir.solverId());
	}

	@Test
	void rejectsMismatchedChannelLengths() {
		float[][] source = {new float[]{1.0f, 2.0f}, new float[]{3.0f}};
		assertThrows(IllegalArgumentException.class,
			() -> new SpatialRir(48_000, 2, source, 0.0, 0.0, 0L, 0L, ""));
	}

	@Test
	void silentHasRequestedShape() {
		SpatialRir rir = SpatialRir.silent(48_000, 6, 480, 1L, 2L);
		assertEquals(6, rir.channels());
		assertEquals(480, rir.frames());
		assertEquals("silent", rir.solverId());
		for (float[] channel : rir.samples()) {
			for (float sample : channel) {
				assertEquals(0.0f, sample);
			}
		}
	}
}
