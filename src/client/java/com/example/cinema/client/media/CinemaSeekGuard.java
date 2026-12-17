package com.example.cinema.client.media;

/**
 * Pure lifecycle preconditions for in-place seeks.
 */
final class CinemaSeekGuard {
	private CinemaSeekGuard() {
	}

	/**
	 * A seek needs a started, running player and at least one live decoder
	 * path: a live audio thread, or unavailable audio covered by a live video
	 * thread. Audio-only players do not need a video thread. Threads that
	 * exited at EOF are not restarted.
	 */
	static boolean canSeek(boolean running, boolean startDone,
						   boolean audioThreadAlive, boolean videoThreadAlive,
						   boolean audioOnly, boolean audioUnavailable) {
		if (!running || !startDone) {
			return false;
		}
		boolean audioActive = audioThreadAlive && !audioUnavailable;
		boolean videoActive = !audioOnly && videoThreadAlive;
		return (audioActive || audioUnavailable) && (audioOnly || videoActive);
	}
}
