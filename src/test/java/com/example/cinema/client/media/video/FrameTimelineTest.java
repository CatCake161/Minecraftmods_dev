package com.example.cinema.client.media.video;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class FrameTimelineTest {
	@Test
	void anchorsFirstRawPtsAtStartAndPreservesVfrSpacing() {
		FrameTimeline timeline = new FrameTimeline(12.0, 30.0);

		assertEquals(12.0, timeline.next(100.0), 1e-9);
		assertEquals(12.04, timeline.next(100.04), 1e-9);
		assertEquals(12.5, timeline.next(100.5), 1e-9);
	}

	@Test
	void clampsRegressingTimestampsToLastDeliveredTime() {
		FrameTimeline timeline = new FrameTimeline(0.0, 30.0);

		assertEquals(0.0, timeline.next(10.0), 1e-9);
		assertEquals(0.5, timeline.next(10.5), 1e-9);
		assertEquals(0.5, timeline.next(10.4), 1e-9);
		assertEquals(1.0, timeline.next(11.0), 1e-9);
	}

	@Test
	void usesFixedFrameRateEstimateOnlyWhenTimestampIsMissing() {
		FrameTimeline timeline = new FrameTimeline(2.0, 25.0);

		assertEquals(2.0, timeline.next(Double.NaN), 1e-9);
		assertEquals(2.04, timeline.next(Double.POSITIVE_INFINITY), 1e-9);
		assertEquals(2.08, timeline.next(Double.NEGATIVE_INFINITY), 1e-9);
	}

	@Test
	void guardsInvalidFrameRate() {
		FrameTimeline timeline = new FrameTimeline(-3.0, 0.0);

		assertEquals(0.0, timeline.next(Double.NaN), 1e-9);
		assertEquals(1.0 / 30.0, timeline.next(Double.NaN), 1e-9);
	}
}
