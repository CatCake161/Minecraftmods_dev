package com.example.cinema.client.media.video;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class FrameBufferPoolTest {
	@Test
	void evictsOldestReleasedBufferAtCountLimit() {
		FrameBufferPool pool = new FrameBufferPool(1024L, 2);
		FrameBufferPool.Lease first = pool.acquireBuffer(64);
		first.buffer();
		FrameBufferPool.Lease second = pool.acquireBuffer(64);
		ByteBuffer secondBuffer = second.buffer();
		FrameBufferPool.Lease third = pool.acquireBuffer(64);
		third.buffer();

		first.release();
		second.release();
		third.release();

		assertEquals(2, pool.cachedBuffers());
		assertEquals(128L, pool.cachedBytes());

		FrameBufferPool.Lease reused = pool.acquireBuffer(64);
		assertSame(secondBuffer, reused.buffer());
		reused.release();
		assertEquals(2, pool.cachedBuffers());
		assertEquals(128L, pool.cachedBytes());
		first.release();
	}

	@Test
	void evictsOldestReleasedBufferAtByteLimit() {
		FrameBufferPool pool = new FrameBufferPool(100L, 8);
		FrameBufferPool.Lease first = pool.acquireBuffer(64);
		FrameBufferPool.Lease second = pool.acquireBuffer(64);
		FrameBufferPool.Lease third = pool.acquireBuffer(64);
		ByteBuffer thirdBuffer = third.buffer();

		first.release();
		second.release();
		third.release();

		assertEquals(1, pool.cachedBuffers());
		assertEquals(64L, pool.cachedBytes());
		FrameBufferPool.Lease reused = pool.acquireBuffer(64);
		assertSame(thirdBuffer, reused.buffer());
		reused.release();
	}

	@Test
	void oversizedBufferIsDroppedInsteadOfCached() {
		FrameBufferPool pool = new FrameBufferPool(32L, 4);
		FrameBufferPool.Lease lease = pool.acquireBuffer(64);
		lease.release();

		assertEquals(0, pool.cachedBuffers());
		assertEquals(0L, pool.cachedBytes());
	}

	@Test
	void reusesSmallestCachedBufferThatFits() {
		FrameBufferPool pool = new FrameBufferPool(1024L, 4);
		FrameBufferPool.Lease small = pool.acquireBuffer(64);
		ByteBuffer smallBuffer = small.buffer();
		FrameBufferPool.Lease large = pool.acquireBuffer(128);
		ByteBuffer largeBuffer = large.buffer();
		small.release();
		large.release();

		FrameBufferPool.Lease forNinetySix = pool.acquireBuffer(96);
		assertSame(largeBuffer, forNinetySix.buffer());
		assertEquals(96, forNinetySix.buffer().limit());
		assertEquals(0, forNinetySix.buffer().position());
		forNinetySix.release();

		FrameBufferPool.Lease forThirtyTwo = pool.acquireBuffer(32);
		assertSame(smallBuffer, forThirtyTwo.buffer());
		assertEquals(32, forThirtyTwo.buffer().limit());
		assertEquals(0, forThirtyTwo.buffer().position());
		forThirtyTwo.release();
	}

	@Test
	void refCountKeepsBufferAliveUntilLastLeaseReleases() {
		FrameBufferPool pool = new FrameBufferPool(1024L, 8);
		FrameBufferPool.Lease first = pool.acquireBuffer(64);
		ByteBuffer buffer = first.buffer();
		FrameBufferPool.Lease second = first.retain();
		assertSame(buffer, second.buffer());

		first.release();
		assertEquals(0, pool.cachedBuffers());
		assertEquals(0L, pool.cachedBytes());
		assertThrows(IllegalStateException.class, first::buffer);
		assertThrows(IllegalStateException.class, first::retain);

		second.release();
		assertEquals(1, pool.cachedBuffers());
		assertEquals(64L, pool.cachedBytes());
		second.release();
		assertEquals(1, pool.cachedBuffers());
		assertEquals(64L, pool.cachedBytes());
		assertThrows(IllegalStateException.class, second::buffer);
		assertThrows(IllegalStateException.class, second::retain);

		FrameBufferPool.Lease reused = pool.acquireBuffer(64);
		assertSame(buffer, reused.buffer());
		reused.release();
	}

	@Test
	void trimDropsOnlyIdleBuffersAndPreservesActiveLeases() {
		FrameBufferPool pool = new FrameBufferPool(1024L, 8);
		FrameBufferPool.Lease idle = pool.acquireBuffer(64);
		idle.release();
		assertEquals(1, pool.cachedBuffers());

		FrameBufferPool.Lease active = pool.acquireBuffer(64);
		assertEquals(0, pool.cachedBuffers());
		pool.trimCache();
		assertEquals(0, pool.cachedBuffers());
		assertEquals(0L, pool.cachedBytes());
		assertEquals(64, active.buffer().capacity());

		active.release();
		assertEquals(1, pool.cachedBuffers());
		assertEquals(64L, pool.cachedBytes());
		pool.trimCache();
		assertEquals(0, pool.cachedBuffers());
		assertEquals(0L, pool.cachedBytes());
	}

	@Test
	void rejectsInvalidArgumentsAndDisablesCachingWhenCapsAreZero() {
		assertThrows(IllegalArgumentException.class,
			() -> new FrameBufferPool(-1L, 1));
		assertThrows(IllegalArgumentException.class,
			() -> new FrameBufferPool(1L, -1));

		FrameBufferPool zeroBytes = new FrameBufferPool(0L, 4);
		FrameBufferPool.Lease first = zeroBytes.acquireBuffer(32);
		first.release();
		assertEquals(0, zeroBytes.cachedBuffers());

		FrameBufferPool zeroCount = new FrameBufferPool(1024L, 0);
		FrameBufferPool.Lease second = zeroCount.acquireBuffer(32);
		second.release();
		assertEquals(0, zeroCount.cachedBuffers());

		assertThrows(IllegalArgumentException.class,
			() -> zeroBytes.acquireBuffer(-1));
	}
}
