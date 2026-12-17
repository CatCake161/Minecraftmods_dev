package com.example.cinema.client.media.video;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parses frame/PTS pairs from FFmpeg's {@code showinfo} filter output.
 * Non-frame log lines and showinfo header/config lines are ignored.
 */
final class ShowInfoTimestampParser {
	private static final Pattern FRAME_NUMBER =
		Pattern.compile("(?:^|\\s)n:\\s*(\\d+)");
	private static final Pattern PTS_TIME =
		Pattern.compile("(?:^|\\s)pts_time:\\s*([-+0-9.eE]+)");

	private ShowInfoTimestampParser() {
	}

	static FrameTimestamp parse(String line) {
		if (line == null || !line.contains("Parsed_showinfo")) {
			return null;
		}
		Matcher frameMatcher = FRAME_NUMBER.matcher(line);
		Matcher ptsMatcher = PTS_TIME.matcher(line);
		if (!frameMatcher.find() || !ptsMatcher.find()) {
			return null;
		}
		try {
			long frameIndex = Long.parseLong(frameMatcher.group(1));
			double rawSeconds = Double.parseDouble(ptsMatcher.group(1));
			if (!Double.isFinite(rawSeconds)) {
				return null;
			}
			return new FrameTimestamp(frameIndex, rawSeconds);
		} catch (NumberFormatException e) {
			return null;
		}
	}
}
