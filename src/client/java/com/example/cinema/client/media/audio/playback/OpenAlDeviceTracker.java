package com.example.cinema.client.media.audio.playback;

import java.lang.ref.WeakReference;

/**
 * Publishes the OpenAL device handle captured on the client thread. The
 * source identity is weakly referenced so a reloaded Minecraft sound library
 * that happens to reuse the same native handle still advances the generation.
 */
final class OpenAlDeviceTracker {
	private volatile OpenAlDeviceSnapshot snapshot = OpenAlDeviceSnapshot.UNAVAILABLE;
	private WeakReference<Object> sourceIdentity;

	synchronized OpenAlDeviceSnapshot update(long rawDevice, Object sourceIdentity) {
		long device = sourceIdentity == null ? 0L : rawDevice;
		Object previousReferent = sourceIdentity == null
			? null : referent();
		boolean sourceChanged = device != 0L
			&& previousReferent != sourceIdentity;
		if (sourceIdentity == null) {
			this.sourceIdentity = null;
		} else if (sourceChanged) {
			this.sourceIdentity = new WeakReference<>(sourceIdentity);
		}
		OpenAlDeviceSnapshot current = snapshot;
		if (device == current.device() && !sourceChanged) {
			return current;
		}
		OpenAlDeviceSnapshot published =
			new OpenAlDeviceSnapshot(device, current.generation() + 1L);
		snapshot = published;
		return published;
	}

	private Object referent() {
		return sourceIdentity == null ? null : sourceIdentity.get();
	}

	OpenAlDeviceSnapshot snapshot() {
		return snapshot;
	}
}
