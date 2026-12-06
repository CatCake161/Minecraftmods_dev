package com.example.cinema.client.media.audio.rir;

/**
 * In-memory low-RIR set selected by the debug commands. The ARD solver stores
 * its per-source result here so {@code /cinema_rir low on|off} keeps toggling
 * the same set.
 */
public final class LowRirDebugStore {
	private static volatile LowRirSet set;

	private LowRirDebugStore() {
	}

	public static void setSet(LowRirSet value) {
		set = value;
	}

	public static LowRirSet getSet() {
		return set;
	}

	public static void clear() {
		set = null;
	}

	public static String status() {
		LowRirSet value = set;
		if (value == null) {
			return "none";
		}
		Object label = value.bundle() == null ? "ard" : value.bundle();
		return String.format(java.util.Locale.ROOT,
			"%s | %d sources, %d frames, %d Hz, first %d",
			label, value.entries().size(), value.frames(),
			value.sampleRate(), value.firstArrivalFrame());
	}
}
