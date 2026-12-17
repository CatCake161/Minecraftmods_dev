package com.example.cinema.client.media.video;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One decoded video frame in packed RGBA.
 *
 * <p>The buffer is borrowed from {@link FrameBufferPool}; call {@link #release()}
 * exactly once after it has been uploaded or dropped.
 */
public final class VideoFrame {
	private final FrameBufferPool.Lease lease;
	private final int width;
	private final int height;
	private final double ptsSeconds;
	private final AtomicBoolean released = new AtomicBoolean();

	VideoFrame(FrameBufferPool.Lease lease, int width, int height,
			   double ptsSeconds) {
		if (lease == null) {
			throw new IllegalArgumentException("lease must not be null");
		}
		this.lease = lease;
		this.width = width;
		this.height = height;
		this.ptsSeconds = ptsSeconds;
	}

	public ByteBuffer rgba() {
		return lease.buffer();
	}

	public int width() {
		return width;
	}

	public int height() {
		return height;
	}

	public double ptsSeconds() {
		return ptsSeconds;
	}

	public void release() {
		if (released.compareAndSet(false, true)) {
			lease.release();
		}
	}
}
