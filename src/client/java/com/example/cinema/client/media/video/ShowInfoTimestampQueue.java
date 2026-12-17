package com.example.cinema.client.media.video;

import java.util.ArrayDeque;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Bounded, lossless hand-off from the FFmpeg stderr reader to the frame
 * consumer. When full, the stderr reader blocks instead of discarding PTS
 * values, exerting backpressure on FFmpeg through its stderr pipe.
 *
 * <p>Timestamps are matched by the showinfo frame number rather than by
 * arrival timing, so a slow stderr reader never causes a fixed-fps fallback.
 */
final class ShowInfoTimestampQueue {
	enum PutResult {
		QUEUED,
		IGNORED,
		ENDED
	}

	private final int capacity;
	private final ReentrantLock lock = new ReentrantLock();
	private final Condition notEmpty = lock.newCondition();
	private final Condition notFull = lock.newCondition();
	private final ArrayDeque<FrameTimestamp> entries = new ArrayDeque<>();
	private long lastEnqueuedFrame = -1L;
	private boolean finished;
	private boolean closed;

	ShowInfoTimestampQueue(int capacity) {
		if (capacity <= 0) {
			throw new IllegalArgumentException("capacity must be positive");
		}
		this.capacity = capacity;
	}

	/**
	 * Queues a timestamp in frame order, blocking while the queue is full.
	 * Duplicate, out-of-order or invalid entries are ignored.
	 */
	PutResult put(long frameIndex, double rawSeconds) throws InterruptedException {
		if (frameIndex < 0L || !Double.isFinite(rawSeconds)) {
			return PutResult.IGNORED;
		}
		lock.lockInterruptibly();
		try {
			while (entries.size() >= capacity && !closed && !finished) {
				notFull.await();
			}
			if (closed || finished) {
				return PutResult.ENDED;
			}
			if (frameIndex <= lastEnqueuedFrame) {
				return PutResult.IGNORED;
			}
			entries.addLast(new FrameTimestamp(frameIndex, rawSeconds));
			lastEnqueuedFrame = frameIndex;
			notEmpty.signalAll();
			return PutResult.QUEUED;
		} finally {
			lock.unlock();
		}
	}

	/**
	 * Waits for the timestamp belonging to {@code expectedFrameIndex}.
	 * Returns null when that frame has no timestamp, or the channel ended or
	 * was closed. Later timestamps are left queued for their own frames.
	 */
	FrameTimestamp take(long expectedFrameIndex) throws InterruptedException {
		lock.lockInterruptibly();
		try {
			while (true) {
				if (closed) {
					return null;
				}
				FrameTimestamp head = entries.peekFirst();
				if (head == null) {
					if (finished) {
						return null;
					}
					notEmpty.await();
					continue;
				}
				if (head.frameIndex() < expectedFrameIndex) {
					entries.removeFirst();
					notFull.signalAll();
					continue;
				}
				if (head.frameIndex() > expectedFrameIndex) {
					return null;
				}
				entries.removeFirst();
				notFull.signalAll();
				return head;
			}
		} finally {
			lock.unlock();
		}
	}

	/** Marks the stderr stream as exhausted after all queued items drain. */
	void finish() {
		lock.lock();
		try {
			finished = true;
			notEmpty.signalAll();
			notFull.signalAll();
		} finally {
			lock.unlock();
		}
	}

	/** Closes the channel and unblocks both producer and consumer. */
	void close() {
		lock.lock();
		try {
			closed = true;
			entries.clear();
			notEmpty.signalAll();
			notFull.signalAll();
		} finally {
			lock.unlock();
		}
	}
}
