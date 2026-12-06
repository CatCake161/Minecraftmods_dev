package com.example.cinema.client.media.audio.acoustics.room;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class AcousticMaterialsTest {
	@Test
	void concreteHasItsOwnProfile() {
		AcousticMaterial concrete = AcousticMaterials.defaultsSnapshot()
			.get("concrete");
		assertNotNull(concrete, "concrete must not fall back to stone");
		assertEquals(0.01, concrete.low(), 1.0e-9);
		assertEquals(0.02, concrete.mid(), 1.0e-9);
		assertEquals(0.03, concrete.high(), 1.0e-9);
	}
}
