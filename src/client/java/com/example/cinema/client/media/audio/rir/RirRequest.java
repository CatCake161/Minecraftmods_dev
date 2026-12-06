package com.example.cinema.client.media.audio.rir;

import com.example.cinema.client.media.audio.acoustics.geometry.AcousticVoxelGrid;
import com.example.cinema.client.media.audio.acoustics.scene.RoomAcousticSnapshot;

/**
 * Immutable background-solve request. It deliberately contains no live
 * {@code ClientLevel}; the grid and scene are snapshots taken on the client
 * thread.
 */
public record RirRequest(
	AcousticVoxelGrid grid,
	RoomAcousticSnapshot scene,
	double fcHz,
	double lengthSeconds,
	int sampleRate,
	long roomVersion,
	long speakerVersion,
	RirOptions options
) {
	public RirRequest {
		if (scene == null) {
			throw new IllegalArgumentException("scene must not be null");
		}
		if (!(fcHz > 0.0)) {
			throw new IllegalArgumentException("fc must be positive");
		}
		if (!(lengthSeconds > 0.0)) {
			throw new IllegalArgumentException("length must be positive");
		}
		if (sampleRate <= 0) {
			throw new IllegalArgumentException("sample rate must be positive");
		}
		options = options == null ? RirOptions.FDTD : options;
	}
}
