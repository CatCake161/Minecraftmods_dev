package com.example.cinema.client.media.video;

/**
 * Turns raw showinfo timestamps into player-local, non-decreasing frame times.
 * The first finite raw PTS anchors the decoder at {@code startSeconds}; when a
 * frame has no timestamp the fixed frame-rate estimate is used as a fallback.
 */
final class FrameTimeline {
	private final double startSeconds;
	private final double frameRate;
	private double firstRawPts = Double.NaN;
	private double lastPtsSeconds;
	private long frameIndex;

	FrameTimeline(double startSeconds, double frameRate) {
		this.startSeconds = Math.max(0.0, startSeconds);
		this.frameRate = frameRate > 1.0 ? frameRate : 30.0;
	}

	double next(double rawPts) {
		double pts;
		if (Double.isFinite(rawPts)) {
			if (Double.isNaN(firstRawPts)) {
				firstRawPts = rawPts;
			}
			pts = startSeconds + Math.max(0.0, rawPts - firstRawPts);
		} else {
			pts = startSeconds + frameIndex / frameRate;
		}
		if (frameIndex > 0L && pts < lastPtsSeconds) {
			pts = lastPtsSeconds;
		}
		lastPtsSeconds = pts;
		frameIndex++;
		return pts;
	}
}
