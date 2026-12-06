package com.example.cinema.client.media.audio.speaker;

import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SpeakerDirectivityServiceTest {
	@Test
	void positiveHorizontalIsListenerRight() {
		Vec3 forward = new Vec3(0.0, 0.0, -1.0);
		SpeakerDirectivityService.Angles right =
			SpeakerDirectivityService.angles(Vec3.ZERO, forward,
				new Vec3(1.0, 0.0, 0.0));
		SpeakerDirectivityService.Angles left =
			SpeakerDirectivityService.angles(Vec3.ZERO, forward,
				new Vec3(-1.0, 0.0, 0.0));

		assertEquals(90.0, right.horizontal(), 1.0e-9);
		assertEquals(-90.0, left.horizontal(), 1.0e-9);
	}

	@Test
	void verticalUsesFrontHalfPlane() {
		Vec3 forward = new Vec3(1.0, 0.0, 0.0);
		SpeakerDirectivityService.Angles up =
			SpeakerDirectivityService.angles(Vec3.ZERO, forward,
				new Vec3(1.0, 1.0, 0.0));
		assertTrue(up.vertical() > 0.0);
	}
}
