package com.example.cinema.media;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MediaKeyTest {
	@Test
	void normalizesRelativePathsAndTrimsOuterWhitespace() {
		assertEquals("folder/sub/file name.mp4",
			MediaKey.normalize("  folder\\sub/file name.mp4  "));
		assertTrue(MediaKey.isValid("movies/clip.mkv"));
		assertEquals("a/b.mp3", MediaKey.normalize("a\\b.mp3"));
	}

	@Test
	void rejectsControlCharactersAndWindowsTrailingDotOrSpaceSegments() {
		assertNull(MediaKey.normalize("clip\u0000.mp4"));
		assertNull(MediaKey.normalize("\u0000clip.mp4"));
		assertNull(MediaKey.normalize("clip\nname.mp4"));
		assertNull(MediaKey.normalize("clip\tname.mp4"));
		assertNull(MediaKey.normalize("folder/\u0001/file.mp4"));
		assertNull(MediaKey.normalize("folder./file.mp4"));
		assertNull(MediaKey.normalize("folder /file.mp4"));
		assertNull(MediaKey.normalize("folder/file."));
	}

	@Test
	void rejectsAbsoluteTraversalAndMalformedPaths() {
		assertNull(MediaKey.normalize(null));
		assertNull(MediaKey.normalize(""));
		assertNull(MediaKey.normalize("   "));
		assertNull(MediaKey.normalize("/absolute.mp4"));
		assertNull(MediaKey.normalize("C:/absolute.mp4"));
		assertNull(MediaKey.normalize("folder/../escape.mp4"));
		assertNull(MediaKey.normalize("./file.mp4"));
		assertNull(MediaKey.normalize("folder//file.mp4"));
		assertNull(MediaKey.normalize("folder\\..\\file.mp4"));
		assertFalse(MediaKey.isValid("file.mp4:stream"));
	}

	@Test
	void enforcesLengthAndAudioExtensionContract() {
		assertTrue(MediaKey.isValid("a".repeat(MediaKey.MAX_LENGTH)));
		assertNull(MediaKey.normalize("a".repeat(MediaKey.MAX_LENGTH + 1)));
		assertTrue(MediaKey.isAudioKey("sub/TRACK.FLAC"));
		assertTrue(MediaKey.isAudioKey("track.m4a"));
		assertFalse(MediaKey.isAudioKey("movie.mp4"));
		assertFalse(MediaKey.isAudioKey("no-extension"));
		assertFalse(MediaKey.isAudioKey(null));
	}
}
