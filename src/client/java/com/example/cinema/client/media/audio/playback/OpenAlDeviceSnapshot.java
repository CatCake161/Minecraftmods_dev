package com.example.cinema.client.media.audio.playback;

/**
 * Immutable OpenAL device publication from the client thread. The audio
 * thread only reads this snapshot and never touches Minecraft's SoundEngine.
 *
 * @param device     native OpenAL device handle, or {@code 0} when unavailable
 * @param generation monotonically increasing publication generation
 */
public record OpenAlDeviceSnapshot(long device, long generation) {
	public static final OpenAlDeviceSnapshot UNAVAILABLE =
		new OpenAlDeviceSnapshot(0L, 0L);

	public OpenAlDeviceSnapshot {
		if (generation < 0L) {
			throw new IllegalArgumentException("generation must be non-negative");
		}
	}

	public boolean available() {
		return device != 0L;
	}
}
