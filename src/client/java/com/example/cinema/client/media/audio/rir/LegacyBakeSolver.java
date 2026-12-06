package com.example.cinema.client.media.audio.rir;

import java.util.List;

/**
 * Bakes the legacy per-speaker direct path into continuous RIRs.
 *
 * <p>The current engine renders each physical speaker as
 * {@code rawChannel -> fractional delay -> MinimumPhaseFir -> OpenAL gain}.
 * This solver folds the fractional delay, FIR and gain into one mono RIR per
 * speaker, so the new {@link PartitionedConvolver} can replace the delay line
 * plus overlap-add FIR without changing the transfer function.
 *
 * <p>Reflections and the late bus are not part of this direct bake; they keep
 * using the legacy path until R2. The output is diagonal: channel {@code i} of
 * the {@link SpatialRir} belongs to speaker {@code i}, and the playback side
 * must feed that speaker's decoded channel into the same convolution channel.
 */
public final class LegacyBakeSolver {
	public static final String SOLVER_ID = "legacy-bake";

	private LegacyBakeSolver() {
	}

	/**
	 * One physical speaker's direct path. {@code sourceChannel} is the 5.1
	 * input channel it reads; it is metadata for the playback side and does not
	 * change the baked samples.
	 */
	public record DirectSpeaker(int sourceChannel, float[] taps,
								double delaySeconds, double gain) {
		public DirectSpeaker {
			if (sourceChannel < 0) {
				throw new IllegalArgumentException(
					"source channel must not be negative");
			}
			taps = taps == null || taps.length == 0
				? new float[]{1.0f} : taps.clone();
			delaySeconds = Double.isFinite(delaySeconds)
				? Math.max(0.0, delaySeconds) : 0.0;
			gain = Double.isFinite(gain) && gain >= 0.0 ? gain : 0.0;
		}
	}

	/** Bakes every speaker into one diagonal multi-channel RIR. */
	public static SpatialRir bakeDirect(int sampleRate, int frames,
										List<DirectSpeaker> speakers,
										long roomVersion,
										long speakerVersion) {
		if (!(sampleRate > 0)) {
			throw new IllegalArgumentException("sample rate must be positive");
		}
		if (frames <= 0) {
			throw new IllegalArgumentException("frames must be positive");
		}
		if (speakers == null || speakers.isEmpty()) {
			throw new IllegalArgumentException("speakers must not be empty");
		}
		float[][] samples = new float[speakers.size()][frames];
		for (int speaker = 0; speaker < speakers.size(); speaker++) {
			bakeSpeaker(samples[speaker], sampleRate, speakers.get(speaker));
		}
		return new SpatialRir(sampleRate, speakers.size(), samples, 0.0, 0.0,
			roomVersion, speakerVersion, SOLVER_ID);
	}

	/** Bakes one speaker into a mono RIR. */
	public static SpatialRir bakeDirect(int sampleRate, int frames,
										DirectSpeaker speaker,
										long roomVersion,
										long speakerVersion) {
		return bakeDirect(sampleRate, frames, List.of(speaker), roomVersion,
			speakerVersion);
	}

	private static void bakeSpeaker(float[] target, int sampleRate,
									DirectSpeaker speaker) {
		double delayFrames = speaker.delaySeconds() * sampleRate;
		float[] taps = speaker.taps();
		double gain = speaker.gain();
		for (int tap = 0; tap < taps.length; tap++) {
			double position = delayFrames + tap;
			int first = (int) Math.floor(position);
			double fraction = position - first;
			if (first >= 0 && first < target.length) {
				target[first] += (float) (taps[tap] * gain
					* (1.0 - fraction));
			}
			int second = first + 1;
			if (fraction > 0.0 && second >= 0 && second < target.length) {
				target[second] += (float) (taps[tap] * gain * fraction);
			}
		}
	}
}
