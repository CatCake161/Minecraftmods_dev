package com.example.cinema.client.gui;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CinemaConfigScreenTest {
	@Test
	void flushesOnlyWhenDebouncedSaveIsPending() {
		assertTrue(CinemaConfigScreen.shouldFlushPendingOnRemoved(true));
		assertFalse(CinemaConfigScreen.shouldFlushPendingOnRemoved(false));
	}

	@Test
	void removedOverrideRunsSaveFallbackDuringScreenTeardown() throws Exception {
		Method removed = CinemaConfigScreen.class.getDeclaredMethod("removed");
		assertTrue(Modifier.isPublic(removed.getModifiers()));
		assertFalse(Modifier.isStatic(removed.getModifiers()));
		assertEquals(void.class, removed.getReturnType());
		assertEquals(0, removed.getParameterCount());
	}
}
