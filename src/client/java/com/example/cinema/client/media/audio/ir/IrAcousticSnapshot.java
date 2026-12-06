package com.example.cinema.client.media.audio.ir;

import com.example.cinema.client.media.audio.dsp.MinimumPhaseFir;
import com.example.cinema.client.media.audio.playback.ReflectionSource;
import com.example.cinema.client.media.audio.reflection.LateReflectionBus;
import com.example.cinema.client.media.audio.rir.LegacyTapBaker;
import com.example.cinema.client.media.audio.rir.SpatialRir;

import java.util.List;

/**
 * Immutable read-only copy of the acoustic state that
 * {@code AvReceiverPlayback} last pushed into {@code CinemaAudioEngine}.
 *
 * <p>The snapshot is taken on the client thread and handed to the background
 * measurement thread, so every array and list is copied. Positions are in
 * listener space and block units (x right, y up, z forward negative), exactly
 * like the engine's own layout; the measurement converts them to metres before
 * touching OpenAL. Gains already contain speaker trim/directivity/occlusion;
 * the direct path still needs the engine's {@code 1/max(r,1)} distance rule,
 * which the measurement applies per source.
 */
public record IrAcousticSnapshot(
	int[] sourceChannels,
	float[][] positions,
	float[] gains,
	MinimumPhaseFir[] filters,
	float[] occlusionGains,
	float[] lateSendGains,
	float[] delays,
	List<ReflectionSource> reflections,
	int wetPointCount,
	float[][] wetPositions,
	int[] wetLfeIndices,
	List<LateReflectionBus.Tap> lateTaps,
	double lateMaxDelaySeconds,
	float lateMinGain,
	double wetGainDb,
	double lateMatrixGainDb,
	boolean wetEnabled,
	boolean limiterEnabled,
	float limiterCeilingDb,
	double limiterReleaseSeconds,
	float masterGain,
	boolean masterMuted,
	SpatialRir directRir,
	LegacyTapBaker.BakedMatrix lateMatrix,
	SpatialRir lowRir,
	int lowGlobalShift,
	float lowGain,
	double r3CrossoverHz,
	boolean r3LowEnabled) {

	public IrAcousticSnapshot {
		sourceChannels = sourceChannels == null ? new int[0]
			: sourceChannels.clone();
		positions = copyPositions(positions);
		gains = gains == null ? new float[0] : gains.clone();
		filters = filters == null ? new MinimumPhaseFir[0] : filters.clone();
		occlusionGains = occlusionGains == null ? new float[0]
			: occlusionGains.clone();
		lateSendGains = lateSendGains == null ? new float[0]
			: lateSendGains.clone();
		delays = delays == null ? new float[0] : delays.clone();
		reflections = copyList(reflections);
		wetPositions = copyPositions(wetPositions);
		wetLfeIndices = wetLfeIndices == null ? new int[0]
			: wetLfeIndices.clone();
		lateTaps = copyList(lateTaps);
		wetPointCount = Math.max(0, Math.min(wetPointCount, wetPositions.length));
	}

	private static <T> List<T> copyList(List<T> source) {
		if (source == null || source.isEmpty()) {
			return List.of();
		}
		List<T> copy = new java.util.ArrayList<>(source.size());
		for (T value : source) {
			if (value != null) {
				copy.add(value);
			}
		}
		return List.copyOf(copy);
	}

	private static float[][] copyPositions(float[][] source) {
		if (source == null) {
			return new float[0][];
		}
		float[][] copy = new float[source.length][];
		for (int i = 0; i < source.length; i++) {
			if (source[i] == null) {
				copy[i] = new float[3];
			} else if (source[i].length >= 3) {
				copy[i] = new float[]{source[i][0], source[i][1], source[i][2]};
			} else {
				float[] padded = new float[3];
				System.arraycopy(source[i], 0, padded, 0, source[i].length);
				copy[i] = padded;
			}
		}
		return copy;
	}

	public int directSourceCount() {
		return Math.min(sourceChannels.length, positions.length);
	}

	/** Returns a copy with a rebuilt late matrix, keeping the full routing. */
	public IrAcousticSnapshot withLateMatrix(
		LegacyTapBaker.BakedMatrix matrix) {
		return new IrAcousticSnapshot(sourceChannels, positions, gains,
			filters, occlusionGains, lateSendGains, delays, reflections,
			wetPointCount, wetPositions, wetLfeIndices, lateTaps,
			lateMaxDelaySeconds, lateMinGain, wetGainDb, lateMatrixGainDb,
			wetEnabled, limiterEnabled, limiterCeilingDb,
			limiterReleaseSeconds, masterGain, masterMuted, directRir, matrix,
			lowRir, lowGlobalShift, lowGain, r3CrossoverHz, r3LowEnabled);
	}

	public boolean hasLateTaps() {
		return !lateTaps.isEmpty();
	}

	/** Copy with a replaced R3 low RIR, for offline polarity/delay probes. */
	public IrAcousticSnapshot withLowRir(SpatialRir rir) {
		return new IrAcousticSnapshot(sourceChannels, positions, gains,
			filters, occlusionGains, lateSendGains, delays, reflections,
			wetPointCount, wetPositions, wetLfeIndices, lateTaps,
			lateMaxDelaySeconds, lateMinGain, wetGainDb, lateMatrixGainDb,
			wetEnabled, limiterEnabled, limiterCeilingDb,
			limiterReleaseSeconds, masterGain, masterMuted, directRir,
			lateMatrix, rir, lowGlobalShift, lowGain, r3CrossoverHz,
			r3LowEnabled);
	}

	/** Copy with the R3 low path toggled, for offline A/B captures. */
	public IrAcousticSnapshot withLowEnabled(boolean enabled) {
		return new IrAcousticSnapshot(sourceChannels, positions, gains,
			filters, occlusionGains, lateSendGains, delays, reflections,
			wetPointCount, wetPositions, wetLfeIndices, lateTaps,
			lateMaxDelaySeconds, lateMinGain, wetGainDb, lateMatrixGainDb,
			wetEnabled, limiterEnabled, limiterCeilingDb,
			limiterReleaseSeconds, masterGain, masterMuted, directRir,
			lateMatrix, lowRir, lowGlobalShift, lowGain, r3CrossoverHz,
			enabled);
	}
}
