package com.example.cinema.client.media.video;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ShowInfoTimestampQueueTest {
	@Test
	void appliesBackpressureInsteadOfDroppingWhenFull() throws Exception {
		ShowInfoTimestampQueue queue = new ShowInfoTimestampQueue(2);
		assertEquals(ShowInfoTimestampQueue.PutResult.QUEUED, queue.put(0L, 1.0));
		assertEquals(ShowInfoTimestampQueue.PutResult.QUEUED, queue.put(1L, 2.0));

		CountDownLatch started = new CountDownLatch(1);
		AtomicReference<ShowInfoTimestampQueue.PutResult> thirdResult =
			new AtomicReference<>();
		Thread producer = new Thread(() -> {
			started.countDown();
			try {
				thirdResult.set(queue.put(2L, 3.0));
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}, "timestamp-producer");
		producer.setDaemon(true);
		producer.start();
		assertTrue(started.await(1, TimeUnit.SECONDS));
		Thread.sleep(100L);
		assertNull(thirdResult.get(), "put should block while queue is full");

		assertEquals(1.0, queue.take(0L).rawSeconds());
		assertEquals(2.0, queue.take(1L).rawSeconds());
		producer.join(1_000L);
		assertFalse(producer.isAlive());
		assertEquals(ShowInfoTimestampQueue.PutResult.QUEUED, thirdResult.get());
		assertEquals(3.0, queue.take(2L).rawSeconds());
	}

	@Test
	void matchesFramesByIndexAndKeepsLaterTimestampsForGaps() throws Exception {
		ShowInfoTimestampQueue queue = new ShowInfoTimestampQueue(4);
		assertEquals(ShowInfoTimestampQueue.PutResult.QUEUED, queue.put(0L, 10.0));
		assertEquals(ShowInfoTimestampQueue.PutResult.QUEUED, queue.put(2L, 30.0));
		queue.finish();

		assertEquals(0L, queue.take(0L).frameIndex());
		assertNull(queue.take(1L));
		assertEquals(2L, queue.take(2L).frameIndex());
		assertNull(queue.take(3L));
	}

	@Test
	void ignoresInvalidDuplicateAndOutOfOrderEntries() throws Exception {
		ShowInfoTimestampQueue queue = new ShowInfoTimestampQueue(4);
		assertEquals(ShowInfoTimestampQueue.PutResult.IGNORED, queue.put(-1L, 1.0));
		assertEquals(ShowInfoTimestampQueue.PutResult.IGNORED,
			queue.put(0L, Double.NaN));
		assertEquals(ShowInfoTimestampQueue.PutResult.QUEUED, queue.put(0L, 1.0));
		assertEquals(ShowInfoTimestampQueue.PutResult.IGNORED, queue.put(0L, 1.5));
		assertEquals(ShowInfoTimestampQueue.PutResult.QUEUED, queue.put(2L, 3.0));
		queue.finish();

		assertEquals(1.0, queue.take(0L).rawSeconds());
		assertNull(queue.take(1L));
		assertEquals(3.0, queue.take(2L).rawSeconds());
		assertNull(queue.take(3L));
		assertEquals(ShowInfoTimestampQueue.PutResult.ENDED, queue.put(4L, 5.0));
	}

	@Test
	void closeUnblocksBlockedProducerAndWaitingConsumer() throws Exception {
		ShowInfoTimestampQueue queue = new ShowInfoTimestampQueue(1);
		assertEquals(ShowInfoTimestampQueue.PutResult.QUEUED, queue.put(0L, 1.0));

		CountDownLatch producerDone = new CountDownLatch(1);
		AtomicReference<ShowInfoTimestampQueue.PutResult> producerResult =
			new AtomicReference<>();
		Thread producer = new Thread(() -> {
			try {
				producerResult.set(queue.put(1L, 2.0));
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			} finally {
				producerDone.countDown();
			}
		});
		producer.setDaemon(true);
		producer.start();
		Thread.sleep(50L);
		queue.close();
		assertTrue(producerDone.await(1, TimeUnit.SECONDS));
		assertEquals(ShowInfoTimestampQueue.PutResult.ENDED, producerResult.get());
		assertNull(queue.take(0L));

		ShowInfoTimestampQueue consumerQueue = new ShowInfoTimestampQueue(1);
		AtomicReference<FrameTimestamp> taken = new AtomicReference<>();
		CountDownLatch consumerDone = new CountDownLatch(1);
		Thread consumer = new Thread(() -> {
			try {
				taken.set(consumerQueue.take(5L));
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			} finally {
				consumerDone.countDown();
			}
		});
		consumer.setDaemon(true);
		consumer.start();
		Thread.sleep(50L);
		consumerQueue.close();
		assertTrue(consumerDone.await(1, TimeUnit.SECONDS));
		assertNull(taken.get());
	}

	@Test
	void rejectsNonPositiveCapacity() {
		assertThrows(IllegalArgumentException.class,
			() -> new ShowInfoTimestampQueue(0));
	}
}
