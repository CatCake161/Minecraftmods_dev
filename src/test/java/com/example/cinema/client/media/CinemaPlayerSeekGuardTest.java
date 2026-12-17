package com.example.cinema.client.media;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CinemaPlayerSeekGuardTest {
	@Test
	void matchesLegacySeekPreconditionForEveryStateCombination() {
		for (int mask = 0; mask < 64; mask++) {
			boolean running = (mask & 1) != 0;
			boolean startDone = (mask & 2) != 0;
			boolean audioAlive = (mask & 4) != 0;
			boolean videoAlive = (mask & 8) != 0;
			boolean audioOnly = (mask & 16) != 0;
			boolean audioUnavailable = (mask & 32) != 0;
			boolean audioActive = audioAlive && !audioUnavailable;
			boolean videoActive = !audioOnly && videoAlive;
			boolean expected = running && startDone
				&& (audioActive || audioUnavailable)
				&& (audioOnly || videoActive);
			assertEquals(expected, CinemaSeekGuard.canSeek(running, startDone,
				audioAlive, videoAlive, audioOnly, audioUnavailable),
				"mask=" + mask);
		}
	}

	@Test
	void rejectsSeekAfterEofOrBeforeStartup() {
		assertEquals(false, CinemaSeekGuard.canSeek(true, true, false, false,
			false, false));
		assertEquals(false, CinemaSeekGuard.canSeek(true, true, true, false,
			false, false));
		assertEquals(false, CinemaSeekGuard.canSeek(true, true, false, true,
			false, false));
		assertEquals(false, CinemaSeekGuard.canSeek(true, false, true, true,
			false, false));
		assertEquals(false, CinemaSeekGuard.canSeek(false, true, true, true,
			false, false));
	}

	@Test
	void allowsActiveSeekPathsAndAudioUnavailableFallback() {
		assertEquals(true, CinemaSeekGuard.canSeek(true, true, true, true,
			false, false));
		assertEquals(true, CinemaSeekGuard.canSeek(true, true, true, false,
			true, false));
		assertEquals(true, CinemaSeekGuard.canSeek(true, true, false, true,
			false, true));
		assertEquals(true, CinemaSeekGuard.canSeek(true, true, false, false,
			true, true));
		assertEquals(false, CinemaSeekGuard.canSeek(true, true, true, false,
			false, true));
		assertEquals(false, CinemaSeekGuard.canSeek(true, true, false, false,
			true, false));
	}
}
