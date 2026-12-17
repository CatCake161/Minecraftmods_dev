package com.example.cinema.client.media.audio.playback;

/**
 * Pure decision record describing which OpenAL backend the audio thread is
 * currently using and whether a published device snapshot requires a rebuild.
 */
record OpenAlDevicePlan(Source source, long device, long generation) {
	enum Source {
		NONE,
		MINECRAFT,
		FALLBACK
	}

	static final OpenAlDevicePlan NONE =
		new OpenAlDevicePlan(Source.NONE, 0L, -1L);

	OpenAlDevicePlan {
		if (source == null) {
			throw new IllegalArgumentException("source must not be null");
		}
	}

	static OpenAlDevicePlan borrowed(OpenAlDeviceSnapshot snapshot) {
		if (snapshot == null || !snapshot.available()) {
			throw new IllegalArgumentException("snapshot must carry a device");
		}
		return new OpenAlDevicePlan(Source.MINECRAFT, snapshot.device(),
			snapshot.generation());
	}

	static OpenAlDevicePlan fallback(long device, long generation) {
		if (device == 0L) {
			throw new IllegalArgumentException("fallback device must be non-zero");
		}
		if (generation < 0L) {
			throw new IllegalArgumentException("generation must be non-negative");
		}
		return new OpenAlDevicePlan(Source.FALLBACK, device, generation);
	}

	static Source desiredSource(OpenAlDeviceSnapshot snapshot) {
		return snapshot != null && snapshot.available()
			? Source.MINECRAFT : Source.FALLBACK;
	}

	boolean requiresRebuild(OpenAlDeviceSnapshot snapshot) {
		return switch (source) {
			case NONE -> true;
			case MINECRAFT -> snapshot == null || !snapshot.available()
				|| snapshot.device() != device
				|| snapshot.generation() != generation;
			case FALLBACK -> snapshot != null && snapshot.available();
		};
	}
}
