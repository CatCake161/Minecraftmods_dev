package com.example.cinema.client.media.video;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class VideoFrameTest {
	@Test
	void owningLeaseBacksFrameAndReturnsBufferOnceReleased() {
		FrameBufferPool pool = new FrameBufferPool(1024L, 4);
		FrameBufferPool.Lease lease = pool.acquireBuffer(64);
		VideoFrame frame = new VideoFrame(lease, 4, 4, 1.25);

		assertEquals(4, frame.width());
		assertEquals(4, frame.height());
		assertEquals(1.25, frame.ptsSeconds(), 1e-9);
		ByteBuffer rgba = frame.rgba();
		assertEquals(64, rgba.capacity());

		frame.release();
		frame.release();
		assertThrows(IllegalStateException.class, frame::rgba);
		assertEquals(1, pool.cachedBuffers());
		assertEquals(64L, pool.cachedBytes());
	}

	@Test
	void rejectsNullLease() {
		assertThrows(IllegalArgumentException.class,
			() -> new VideoFrame(null, 1, 1, 0.0));
	}
}
