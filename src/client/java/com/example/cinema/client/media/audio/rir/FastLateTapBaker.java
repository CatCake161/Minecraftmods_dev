package com.example.cinema.client.media.audio.rir;

import com.example.cinema.client.media.audio.acousticfir.MaterialReflectionFilter;
import com.example.cinema.client.media.audio.dsp.Biquad;
import com.example.cinema.client.media.audio.dsp.HighFrequencyBandEq;
import com.example.cinema.client.media.audio.reflection.LateReflectionBus;

import java.util.List;

/**
 * Fast tap-to-matrix baker for the R2 late field.
 *
 * <p>Instead of running the real 6-input {@link LateReflectionBus} for every
 * sample, each tap's one-pole damping and material biquads are rendered as a
 * short unit-impulse response and added at the tap's fractional delay. When a
 * tap carries the ray-traced six-band tilt, five high-shelf transitions replace
 * the heuristic damping and the material peak/high sections instead of stacking
 * on top of them. The result is the same 6 x N matrix as {@link LegacyTapBaker},
 * but at a fraction of the cost, so it can run on a background thread.
 */
public final class FastLateTapBaker {
	private static final double MIN_DAMPING_HZ = 200.0;
	private static final double MAX_DAMPING_FRACTION = 0.49;
	private static final int MAX_RESPONSE_FRAMES = 8_000_000;
	private static final long MAX_TOTAL_SAMPLES = 32_000_000L;

	private FastLateTapBaker() {
	}

	public static LegacyTapBaker.BakedMatrix bake(
		List<LateReflectionBus.Tap> taps, int sampleRate, int frames,
		int outputChannels, double responseSeconds) {
		if (taps == null) {
			throw new IllegalArgumentException("taps must not be null");
		}
		if (sampleRate <= 0 || frames <= 0 || outputChannels <= 0) {
			throw new IllegalArgumentException("invalid bake dimensions");
		}
		if (!Double.isFinite(responseSeconds) || !(responseSeconds > 0.0)) {
			throw new IllegalArgumentException(
				"response seconds must be positive and finite");
		}
		if (outputChannels > LateReflectionBus.MAX_OUTPUT_CHANNELS) {
			throw new IllegalArgumentException("too many output channels");
		}
		if ((long) LateReflectionBus.CHANNELS * outputChannels * frames
			> MAX_TOTAL_SAMPLES) {
			throw new IllegalArgumentException("bake output is too large");
		}
		double requestedFrames = responseSeconds * sampleRate;
		if (!Double.isFinite(requestedFrames) || requestedFrames <= 0.0
			|| requestedFrames > MAX_RESPONSE_FRAMES) {
			throw new IllegalArgumentException(
				"response is too long for the sample rate");
		}
		int responseFrames = Math.max(1,
			(int) Math.ceil(requestedFrames));
		float[][][] samples = new float[LateReflectionBus.CHANNELS]
			[outputChannels][frames];
		for (LateReflectionBus.Tap tap : taps) {
			if (tap == null || tap.gain() <= 0.0) {
				continue;
			}
			bakeTap(samples, tap, sampleRate, responseFrames);
		}
		return LegacyTapBaker.BakedMatrix.of(sampleRate, samples);
	}

	private static void bakeTap(float[][][] samples,
								LateReflectionBus.Tap tap, int sampleRate,
								int responseFrames) {
		int input = tap.channel();
		int frames = samples[input][0].length;
		double delayFrames = tap.delaySeconds() * sampleRate;
		if (!Double.isFinite(delayFrames) || delayFrames < 0.0
			|| delayFrames >= frames) {
			return;
		}
		int delay = (int) Math.floor(delayFrames);
		double fraction = delayFrames - delay;
		int length = Math.min(responseFrames, frames - delay);
		if (length <= 0) {
			return;
		}
		float[] response = impulseResponse(tap, sampleRate, length);
		int[] outputs = tap.outputChannels();
		float[] weights = tap.outputWeights();
		int count = Math.min(outputs.length, weights.length);
		for (int i = 0; i < count; i++) {
			int output = outputs[i];
			if (output < 0 || output >= samples[input].length) {
				continue;
			}
			float weight = weights[i];
			if (!Float.isFinite(weight) || weight == 0.0f) {
				continue;
			}
			float[] target = samples[input][output];
			for (int n = 0; n < length; n++) {
				float value = response[n] * weight;
				int first = delay + n;
				if (first >= 0 && first < frames) {
					target[first] += value * (float) (1.0 - fraction);
				}
				int second = first + 1;
				if (fraction > 0.0 && second >= 0 && second < frames) {
					target[second] += value * (float) fraction;
				}
			}
		}
	}

	private static float[] impulseResponse(LateReflectionBus.Tap tap,
										   int sampleRate, int length) {
		float[] response = new float[length];
		float[] bands = tap.bands();
		boolean bandMode = bands != null;
		// With measured bands the six-band curve owns the whole high-frequency
		// shape: it replaces both the heuristic one-pole damping and the
		// three-band material peak/high sections. The low shelf stays, because
		// the bands start at 1 kHz and say nothing about the low octaves.
		double alpha = bandMode ? 1.0
			: dampingAlpha(tap.dampingHz(), sampleRate);
		MaterialReflectionFilter material = tap.materialFilter();
		Biquad low = material == null ? null : material.low();
		Biquad peak = bandMode || material == null ? null : material.peak();
		Biquad high = bandMode || material == null ? null : material.high();
		Biquad[] bandSections = bandMode
			? HighFrequencyBandEq.sections(bands, sampleRate) : null;
		int bandCount = bandSections == null ? 0 : bandSections.length;
		double[] band1 = new double[bandCount];
		double[] band2 = new double[bandCount];
		double state = 0.0;
		double low1 = 0.0;
		double low2 = 0.0;
		double peak1 = 0.0;
		double peak2 = 0.0;
		double high1 = 0.0;
		double high2 = 0.0;
		double gain = tap.gain();
		for (int n = 0; n < length; n++) {
			double input = n == 0 ? 1.0 : 0.0;
			state += alpha * (input - state);
			double value = state;
			if (low != null) {
				double y = low.b0() * value + low1;
				low1 = low.b1() * value - low.a1() * y + low2;
				low2 = low.b2() * value - low.a2() * y;
				value = y;
			}
			if (peak != null) {
				double y = peak.b0() * value + peak1;
				peak1 = peak.b1() * value - peak.a1() * y + peak2;
				peak2 = peak.b2() * value - peak.a2() * y;
				value = y;
			}
			if (high != null) {
				double y = high.b0() * value + high1;
				high1 = high.b1() * value - high.a1() * y + high2;
				high2 = high.b2() * value - high.a2() * y;
				value = y;
			}
			for (int i = 0; i < bandCount; i++) {
				Biquad section = bandSections[i];
				if (section == null) {
					continue;
				}
				double y = section.b0() * value + band1[i];
				band1[i] = section.b1() * value - section.a1() * y + band2[i];
				band2[i] = section.b2() * value - section.a2() * y;
				value = y;
			}
			response[n] = (float) (value * gain);
		}
		return response;
	}

	private static double dampingAlpha(double dampingHz, int sampleRate) {
		double maxHz = sampleRate * MAX_DAMPING_FRACTION;
		double cutoff = Math.max(MIN_DAMPING_HZ,
			Math.min(maxHz, dampingHz));
		if (cutoff >= maxHz) {
			return 1.0;
		}
		return 1.0 - Math.exp(-2.0 * Math.PI * cutoff / sampleRate);
	}
}
