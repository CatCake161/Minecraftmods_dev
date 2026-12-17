package com.example.cinema.client.media.audio.playback;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpenAlDeviceTrackerTest {
	@Test
	void stableDeviceKeepsSameSnapshot() {
		OpenAlDeviceTracker tracker = new OpenAlDeviceTracker();
		Object library = new Object();

		OpenAlDeviceSnapshot first = tracker.update(0x1234L, library);
		assertTrue(first.available());
		assertEquals(0x1234L, first.device());
		assertEquals(1L, first.generation());
		assertSame(first, tracker.update(0x1234L, library));
		assertSame(first, tracker.snapshot());
	}

	@Test
	void handleOrSourceChangeAdvancesGeneration() {
		OpenAlDeviceTracker tracker = new OpenAlDeviceTracker();
		Object firstLibrary = new Object();
		Object secondLibrary = new Object();

		OpenAlDeviceSnapshot first = tracker.update(0x1111L, firstLibrary);
		OpenAlDeviceSnapshot newHandle = tracker.update(0x2222L, firstLibrary);
		assertNotSame(first, newHandle);
		assertEquals(0x2222L, newHandle.device());
		assertEquals(first.generation() + 1L, newHandle.generation());

		// A reloaded sound library may hand back the same numeric device
		// handle; it is still a new native object and must rebuild.
		OpenAlDeviceSnapshot reusedHandle =
			tracker.update(0x2222L, secondLibrary);
		assertNotSame(newHandle, reusedHandle);
		assertEquals(0x2222L, reusedHandle.device());
		assertEquals(newHandle.generation() + 1L, reusedHandle.generation());
	}

	@Test
	void unavailablePublicationIsStableAndSwitchesBackOnReappearance() {
		OpenAlDeviceTracker tracker = new OpenAlDeviceTracker();
		assertSame(OpenAlDeviceSnapshot.UNAVAILABLE, tracker.update(0L, null));
		assertSame(OpenAlDeviceSnapshot.UNAVAILABLE, tracker.update(0L, null));

		Object library = new Object();
		OpenAlDeviceSnapshot available = tracker.update(0x3333L, library);
		OpenAlDeviceSnapshot gone = tracker.update(0L, null);
		assertFalse(gone.available());
		assertNotSame(available, gone);
		assertEquals(available.generation() + 1L, gone.generation());
		assertSame(gone, tracker.update(0L, null));

		OpenAlDeviceSnapshot back = tracker.update(0x3333L, new Object());
		assertTrue(back.available());
		assertEquals(gone.generation() + 1L, back.generation());
	}
}
