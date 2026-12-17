package com.example.cinema.client.media.video;

/** One frame timestamp emitted by FFmpeg's showinfo filter. */
record FrameTimestamp(long frameIndex, double rawSeconds) {
	FrameTimestamp {
		if (frameIndex < 0L) {
			throw new IllegalArgumentException("frameIndex must be non-negative");
		}
		if (!Double.isFinite(rawSeconds)) {
			throw new IllegalArgumentException("rawSeconds must be finite");
		}
	}
}
