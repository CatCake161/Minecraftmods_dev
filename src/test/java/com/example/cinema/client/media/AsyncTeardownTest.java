package com.example.cinema.client.media;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AsyncTeardownTest {
	@Test
	void startReturnsBeforeTaskFinishesAndOnlyRunsOnce() throws Exception {
		AsyncTeardown teardown = new AsyncTeardown("test-teardown");
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		AtomicInteger runs = new AtomicInteger();
		long start = System.nanoTime();
		assertTrue(teardown.start(() -> {
			runs.incrementAndGet();
			entered.countDown();
			try {
				release.await(5, TimeUnit.SECONDS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}));
		long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(
			System.nanoTime() - start);
		assertTrue(elapsedMillis < 500L, "start must not block caller");
		assertTrue(entered.await(2, TimeUnit.SECONDS));
		assertEquals(AsyncTeardown.State.STOPPING, teardown.state());
		assertTrue(teardown.isStopping());
		assertFalse(teardown.isStopped());
		assertFalse(teardown.completion().isDone());
		assertFalse(teardown.start(() -> runs.incrementAndGet()));
		assertEquals(1, runs.get());
		release.countDown();
		teardown.completion().get(2, TimeUnit.SECONDS);
		assertEquals(1, runs.get());
		assertEquals(AsyncTeardown.State.STOPPED, teardown.state());
		assertTrue(teardown.isStopped());
		assertTrue(teardown.completion().isDone());
	}

	@Test
	void failureStillCompletesAndMarksStopped() throws Exception {
		AsyncTeardown teardown = new AsyncTeardown("test-failure");
		assertTrue(teardown.start(() -> {
			throw new IllegalStateException("boom");
		}));
		teardown.completion().get(2, TimeUnit.SECONDS);
		assertTrue(teardown.isStopped());
		assertNotNull(teardown.failure());
		assertTrue(teardown.failure() instanceof IllegalStateException);
	}

	@Test
	void concurrentStartRunsTaskExactlyOnce() throws Exception {
		AsyncTeardown teardown = new AsyncTeardown("test-race");
		AtomicInteger runs = new AtomicInteger();
		AtomicInteger accepted = new AtomicInteger();
		CountDownLatch go = new CountDownLatch(1);
		Thread[] callers = new Thread[8];
		for (int i = 0; i < callers.length; i++) {
			callers[i] = new Thread(() -> {
				try {
					go.await();
					if (teardown.start(runs::incrementAndGet)) {
						accepted.incrementAndGet();
					}
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			});
			callers[i].start();
		}
		go.countDown();
		for (Thread caller : callers) {
			caller.join(2_000L);
		}
		teardown.completion().get(2, TimeUnit.SECONDS);
		assertEquals(1, accepted.get());
		assertEquals(1, runs.get());
	}
}
