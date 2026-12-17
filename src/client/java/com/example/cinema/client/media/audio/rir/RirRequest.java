package com.example.cinema.client.media.audio.rir;

import com.example.cinema.client.media.audio.acoustics.geometry.AcousticVoxelGrid;
import com.example.cinema.client.media.audio.acoustics.scene.AcousticListener;
import com.example.cinema.client.media.audio.acoustics.scene.AcousticSpeaker;
import com.example.cinema.client.media.audio.acoustics.truth.AcousticSceneAnalysis;
import com.example.cinema.client.media.audio.acoustics.truth.AcousticSceneTruth;

import java.util.List;

/** Immutable request for one RIR bake. */
public final class RirRequest {
	private final AcousticVoxelGrid grid;
	private final AcousticSceneTruth scene;
	private final AcousticSceneAnalysis analysis;
	private final AcousticListener listener;
	private final List<AcousticSpeaker> speakers;
	private final double fcHz;
	private final double lengthSeconds;
	private final int sampleRate;
	private final long roomVersion;
	private final long speakerVersion;
	private final RirOptions options;

	public RirRequest(AcousticVoxelGrid grid, AcousticSceneTruth scene,
					  double fcHz, double lengthSeconds, int sampleRate,
					  long roomVersion, long speakerVersion,
					  RirOptions options) {
		if (scene == null) {
			throw new IllegalArgumentException("scene must not be null");
		}
		this.grid = grid;
		this.scene = scene;
		this.analysis = scene.analysis();
		this.listener = scene.listener();
		this.speakers = scene.speakers();
		validate(fcHz, lengthSeconds, sampleRate);
		this.fcHz = fcHz;
		this.lengthSeconds = lengthSeconds;
		this.sampleRate = sampleRate;
		this.roomVersion = roomVersion;
		this.speakerVersion = speakerVersion;
		this.options = options == null ? RirOptions.FDTD : options;
	}

	private static void validate(double fcHz, double lengthSeconds,
								 int sampleRate) {
		if (!(fcHz > 0.0) || !Double.isFinite(fcHz)) {
			throw new IllegalArgumentException("fcHz must be positive and finite");
		}
		if (!(lengthSeconds > 0.0) || !Double.isFinite(lengthSeconds)) {
			throw new IllegalArgumentException(
				"lengthSeconds must be positive and finite");
		}
		if (sampleRate <= 0) {
			throw new IllegalArgumentException("sampleRate must be positive");
		}
	}

	public AcousticVoxelGrid grid() {
		return grid;
	}

	public AcousticSceneTruth scene() {
		return scene;
	}

	public AcousticSceneAnalysis analysis() {
		return analysis;
	}

	public AcousticListener listener() {
		return listener;
	}

	public List<AcousticSpeaker> speakers() {
		return speakers;
	}

	public double fcHz() {
		return fcHz;
	}

	public double lengthSeconds() {
		return lengthSeconds;
	}

	public int sampleRate() {
		return sampleRate;
	}

	public long roomVersion() {
		return roomVersion;
	}

	public long speakerVersion() {
		return speakerVersion;
	}

	public RirOptions options() {
		return options;
	}
}
