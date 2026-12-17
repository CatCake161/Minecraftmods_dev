package com.example.cinema.client.media.audio.playback;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpenAlDevicePlanTest {
	@Test
	void nonePlanAlwaysRequestsInitialization() {
		assertTrue(OpenAlDevicePlan.NONE.requiresRebuild(
			OpenAlDeviceSnapshot.UNAVAILABLE));
		assertTrue(OpenAlDevicePlan.NONE.requiresRebuild(
			new OpenAlDeviceSnapshot(0x10L, 3L)));
		assertEquals(OpenAlDevicePlan.Source.NONE,
			OpenAlDevicePlan.NONE.source());
	}

	@Test
	void desiredSourceUsesFallbackOnlyWhenUnavailable() {
		assertEquals(OpenAlDevicePlan.Source.FALLBACK,
			OpenAlDevicePlan.desiredSource(OpenAlDeviceSnapshot.UNAVAILABLE));
		assertEquals(OpenAlDevicePlan.Source.MINECRAFT,
			OpenAlDevicePlan.desiredSource(
				new OpenAlDeviceSnapshot(0x10L, 1L)));
	}

	@Test
	void borrowedPlanRebuildsOnHandleGenerationOrDisappearance() {
		OpenAlDeviceSnapshot snapshot = new OpenAlDeviceSnapshot(0xABC0L, 7L);
		OpenAlDevicePlan plan = OpenAlDevicePlan.borrowed(snapshot);
		assertFalse(plan.requiresRebuild(snapshot));
		assertFalse(plan.requiresRebuild(new OpenAlDeviceSnapshot(0xABC0L, 7L)));

		// Same handle, new library/generation.
		assertTrue(plan.requiresRebuild(new OpenAlDeviceSnapshot(0xABC0L, 8L)));
		// New handle.
		assertTrue(plan.requiresRebuild(new OpenAlDeviceSnapshot(0xDEF0L, 7L)));
		// Device disappeared.
		assertTrue(plan.requiresRebuild(OpenAlDeviceSnapshot.UNAVAILABLE));

		assertThrows(IllegalArgumentException.class,
			() -> OpenAlDevicePlan.borrowed(OpenAlDeviceSnapshot.UNAVAILABLE));
	}

	@Test
	void fallbackPlanStaysUntilMinecraftDeviceAppears() {
		OpenAlDevicePlan plan = OpenAlDevicePlan.fallback(0xF00DL, 0L);
		assertEquals(OpenAlDevicePlan.Source.FALLBACK, plan.source());
		assertFalse(plan.requiresRebuild(OpenAlDeviceSnapshot.UNAVAILABLE));
		assertFalse(plan.requiresRebuild(new OpenAlDeviceSnapshot(0L, 4L)));
		assertTrue(plan.requiresRebuild(new OpenAlDeviceSnapshot(0x101L, 5L)));

		assertThrows(IllegalArgumentException.class,
			() -> OpenAlDevicePlan.fallback(0L, 0L));
		assertThrows(IllegalArgumentException.class,
			() -> OpenAlDevicePlan.fallback(0x10L, -1L));
	}
}
