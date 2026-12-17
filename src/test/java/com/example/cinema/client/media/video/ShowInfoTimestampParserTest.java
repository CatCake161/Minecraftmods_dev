package com.example.cinema.client.media.video;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ShowInfoTimestampParserTest {
	@Test
	void parsesFrameNumberAndPtsFromShowInfoFrameLine() {
		String line = "[Parsed_showinfo_5 @ 0x7f1234] n:   42 pts:    4200 "
			+ "pts_time:42.5       duration: 512 dst:...";

		assertEquals(new FrameTimestamp(42L, 42.5),
			ShowInfoTimestampParser.parse(line));
	}

	@Test
	void acceptsScientificAndNegativeRawTimestamps() {
		assertEquals(new FrameTimestamp(3L, -0.00125),
			ShowInfoTimestampParser.parse("[Parsed_showinfo_0 @ 1] n: 3 pts: -5 pts_time:-1.25e-3"));
	}

	@Test
	void ignoresHeadersUnrelatedLogsAndMissingPts() {
		assertNull(ShowInfoTimestampParser.parse(
			"[Parsed_showinfo_5 @ 0x1] config in time_base: 1/1000, frame_rate: 30/1"));
		assertNull(ShowInfoTimestampParser.parse(
			"[Parsed_showinfo_5 @ 0x1] n:   5 pts: NOPTS pts_time:NOPTS duration: 1"));
		assertNull(ShowInfoTimestampParser.parse(
			"some other filter line pts_time:12.0 n: 4"));
		assertNull(ShowInfoTimestampParser.parse(
			"[Parsed_showinfo_5 @ 0x1] pts: 12 pts_time:12.0"));
		assertNull(ShowInfoTimestampParser.parse(
			"[Parsed_showinfo_5 @ 0x1] n: 5 pts: 12 duration: 1"));
		assertNull(ShowInfoTimestampParser.parse(null));
	}
}
