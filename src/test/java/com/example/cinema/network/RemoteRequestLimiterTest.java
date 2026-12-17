package com.example.cinema.network;

import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RemoteRequestLimiterTest {
	private static final long REFILL_NANOS = 250_000_000L;

	@Test
	void allowsBurstThenRefillsOverTime() {
		AtomicLong now = new AtomicLong(1_000_000_000L);
		RemoteRequestLimiter limiter = new RemoteRequestLimiter(4, REFILL_NANOS, now::get);
		UUID player = UUID.randomUUID();

		for (int i = 0; i < 4; i++) {
			assertTrue(limiter.allow(player));
		}
		assertFalse(limiter.allow(player));

		now.addAndGet(REFILL_NANOS - 1L);
		assertFalse(limiter.allow(player));
		now.addAndGet(1L);
		assertTrue(limiter.allow(player));
		assertFalse(limiter.allow(player));

		now.addAndGet(REFILL_NANOS * 10L);
		for (int i = 0; i < 4; i++) {
			assertTrue(limiter.allow(player));
		}
		assertFalse(limiter.allow(player));
	}

	@Test
	void tracksPlayersIndependentlyAndClearsOnDisconnect() {
		AtomicLong now = new AtomicLong(5_000_000_000L);
		RemoteRequestLimiter limiter = new RemoteRequestLimiter(2, REFILL_NANOS, now::get);
		UUID first = UUID.randomUUID();
		UUID second = UUID.randomUUID();

		assertTrue(limiter.allow(first));
		assertTrue(limiter.allow(first));
		assertFalse(limiter.allow(first));
		assertTrue(limiter.allow(second));
		assertTrue(limiter.allow(second));
		assertFalse(limiter.allow(second));

		limiter.clear(first);
		assertTrue(limiter.allow(first));
		assertTrue(limiter.allow(first));
		assertFalse(limiter.allow(first));
		assertFalse(limiter.allow(second));
	}

	@Test
	void handlesClockMovingBackwardsWithoutExtraTokens() {
		AtomicLong now = new AtomicLong(10_000_000_000L);
		RemoteRequestLimiter limiter = new RemoteRequestLimiter(1, REFILL_NANOS, now::get);
		UUID player = UUID.randomUUID();

		assertTrue(limiter.allow(player));
		now.addAndGet(-5_000_000_000L);
		assertFalse(limiter.allow(player));
		now.addAndGet(REFILL_NANOS);
		assertTrue(limiter.allow(player));
	}

	@Test
	void rejectsInvalidConfigurationAndNullPlayer() {
		assertThrows(IllegalArgumentException.class,
			() -> new RemoteRequestLimiter(0, REFILL_NANOS, System::nanoTime));
		assertThrows(IllegalArgumentException.class,
			() -> new RemoteRequestLimiter(1, 0L, System::nanoTime));
		RemoteRequestLimiter limiter = new RemoteRequestLimiter(1, REFILL_NANOS, System::nanoTime);
		assertFalse(limiter.allow(null));
	}
}
