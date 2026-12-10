package com.example.cinema.client.media.audio.rir;

import com.example.cinema.client.media.audio.dsp.Biquad;
import com.example.cinema.client.media.audio.dsp.HighFrequencyBandEq;
import com.example.cinema.client.media.audio.dsp.HighFrequencyBands;

import java.util.Random;

/**
 * Composes a late-field RIR from discrete taps plus a continuous diffuse tail.
 *
 * <p>The early part keeps the baked tap matrix (direction, fractional delay,
 * damping, material EQ). From {@code onsetSeconds} the taps are faded out and
 * replaced by a decorrelated noise tail shaped by the tap-energy envelope, so
 * the late field keeps its level and decay but loses the discrete-tap
 * graininess.
 *
 * <p>Every input/output pair gets independent noise and is normalized to the
 * tap energy in that pair. The result is an ordinary
 * {@link LegacyTapBaker.BakedMatrix} and can be fed to
 * {@link MatrixPartitionedConvolver}.
 *
 * <p>When a {@link LateTailProfile} is supplied, the tail is built from one
 * band-limited noise stream per EDR band. Each band keeps its own measured
 * decay, so the 1/2/4/8/16 kHz tails no longer share a single global envelope.
 *
 * <p>Offline/background only; allocates and runs once per composition.
 */
public final class LateRirComposer {
	private static final double MIN_ENERGY = 1.0e-12;
	private static final double ENVELOPE_SMOOTHING_SECONDS = 0.04;

	private LateRirComposer() {
	}

	public record Parameters(int sampleRate, int frames, double onsetSeconds,
							 double fadeSeconds, double tailLowPassHz,
							 long seed, LateTailProfile tailProfile,
							 float[][] tailBands) {
		private static final double BAND_TAIL_LOWPASS_HZ = 18_000.0;

		public Parameters {
			if (sampleRate <= 0) {
				throw new IllegalArgumentException("sample rate must be positive");
			}
			if (frames <= 0) {
				throw new IllegalArgumentException("frames must be positive");
			}
			onsetSeconds = Double.isFinite(onsetSeconds)
				? Math.max(0.0, onsetSeconds) : 0.12;
			fadeSeconds = Double.isFinite(fadeSeconds)
				? Math.max(0.001, fadeSeconds) : 0.05;
			tailLowPassHz = Double.isFinite(tailLowPassHz)
				? Math.max(200.0, Math.min(sampleRate * 0.45, tailLowPassHz))
				: 7_000.0;
			tailBands = normalizeBands(tailBands);
		}

		public Parameters(int sampleRate, int frames, double onsetSeconds,
						  double fadeSeconds, double tailLowPassHz,
						  long seed) {
			this(sampleRate, frames, onsetSeconds, fadeSeconds, tailLowPassHz,
				seed, null, null);
		}

		/** Legacy static-tilt constructor; keeps a single broadband envelope. */
		public Parameters(int sampleRate, int frames, double onsetSeconds,
						  double fadeSeconds, double tailLowPassHz,
						  long seed, float[][] tailBands) {
			this(sampleRate, frames, onsetSeconds, fadeSeconds, tailLowPassHz,
				seed, null, tailBands);
		}

		/** Per-band EDR constructor; tilt is derived for diagnostics. */
		public Parameters(int sampleRate, int frames, double onsetSeconds,
						  double fadeSeconds, double tailLowPassHz,
						  long seed, LateTailProfile tailProfile) {
			this(sampleRate, frames, onsetSeconds, fadeSeconds, tailLowPassHz,
				seed, tailProfile,
				tailProfile == null ? null : tailProfile.toTilt());
		}

		public static Parameters defaults(int sampleRate, int frames, long seed) {
			return new Parameters(sampleRate, frames, 0.12, 0.05, 7_000.0,
				seed);
		}

		/** Per-input tilt for one channel; null keeps the legacy low-pass. */
		public float[] bands(int input) {
			if (tailBands == null || input < 0 || input >= tailBands.length) {
				return null;
			}
			return tailBands[input];
		}

		/** Per-band decay data for one channel, or null when unmeasured. */
		public LateTailProfile profile(int input) {
			if (tailProfile == null || !tailProfile.hasInput(input)) {
				return null;
			}
			return tailProfile;
		}

		public double bandTailLowPassHz() {
			return Math.min(sampleRate * 0.45, BAND_TAIL_LOWPASS_HZ);
		}

		private static float[][] normalizeBands(float[][] bands) {
			if (bands == null) {
				return null;
			}
			float[][] copy = new float[bands.length][];
			boolean any = false;
			for (int i = 0; i < bands.length; i++) {
				float[] source = bands[i];
				if (source == null
					|| source.length < HighFrequencyBands.COUNT) {
					continue;
				}
				float[] target = new float[HighFrequencyBands.COUNT];
				for (int band = 0; band < target.length; band++) {
					double value = source[band];
					target[band] = (float) (Double.isFinite(value)
						? Math.max(1.0e-3, Math.min(8.0, value)) : 1.0);
				}
				copy[i] = target;
				any = true;
			}
			return any ? copy : null;
		}
	}

	public static LegacyTapBaker.BakedMatrix compose(
		LegacyTapBaker.BakedMatrix taps, Parameters parameters) {
		if (taps == null) {
			throw new IllegalArgumentException("taps must not be null");
		}
		if (taps.sampleRate() != parameters.sampleRate()) {
			throw new IllegalArgumentException("sample rate mismatch");
		}
		if (taps.frames() != parameters.frames()) {
			throw new IllegalArgumentException("frame count mismatch");
		}
		int inputs = taps.inputChannels();
		int outputs = taps.outputChannels();
		int frames = taps.frames();
		int start = Math.min(frames,
			(int) Math.round(parameters.onsetSeconds() * parameters.sampleRate()));
		int fadeFrames = Math.max(1,
			(int) Math.round(parameters.fadeSeconds() * parameters.sampleRate()));
		fadeFrames = Math.min(fadeFrames, frames - start);

		double[] envelope = new double[frames];
		double[][] pairEnergy = new double[inputs][outputs];
		for (int input = 0; input < inputs; input++) {
			for (int output = 0; output < outputs; output++) {
				for (int frame = 0; frame < frames; frame++) {
					double value = taps.sample(input, output, frame);
					double energy = value * value;
					envelope[frame] += energy;
					pairEnergy[input][output] += energy;
				}
			}
		}
		smoothEnvelope(envelope, parameters.sampleRate());
		extendEnvelope(envelope, start, parameters.sampleRate());

		float[][][] samples = new float[inputs][outputs][frames];
		for (int input = 0; input < inputs; input++) {
			for (int output = 0; output < outputs; output++) {
				fillPair(samples[input][output], taps, input, output, start,
					fadeFrames, pairEnergy[input][output], envelope,
					parameters);
			}
		}
		return LegacyTapBaker.BakedMatrix.of(parameters.sampleRate(), samples);
	}

	private static void smoothEnvelope(double[] envelope, int sampleRate) {
		double alpha = 1.0 - Math.exp(-1.0
			/ (ENVELOPE_SMOOTHING_SECONDS * sampleRate));
		double state = 0.0;
		for (int i = 0; i < envelope.length; i++) {
			state += alpha * (envelope[i] - state);
			envelope[i] = state;
		}
		state = 0.0;
		for (int i = envelope.length - 1; i >= 0; i--) {
			state += alpha * (envelope[i] - state);
			envelope[i] = state;
		}
	}

	/**
	 * Extends the tap-energy envelope through the tail when all taps sit before
	 * the composer onset. Small rooms can have their whole order>=3 field under
	 * 120 ms; without this the tail noise would be multiplied by a zero
	 * envelope and the RIR would be silent after the onset.
	 */
	private static void extendEnvelope(double[] envelope, int start,
									   int sampleRate) {
		if (start <= 0 || start >= envelope.length) {
			return;
		}
		int peakIndex = 0;
		double peak = 0.0;
		for (int i = 0; i < start; i++) {
			if (envelope[i] > peak) {
				peak = envelope[i];
				peakIndex = i;
			}
		}
		if (!(peak > MIN_ENERGY)) {
			return;
		}
		double startEnergy = Math.max(envelope[start], peak * 1.0e-3);
		double dbPerSecond;
		int span = start - peakIndex;
		if (span > 0 && startEnergy > 0.0) {
			dbPerSecond = 10.0 * Math.log10(startEnergy / peak)
				* sampleRate / span;
		} else {
			dbPerSecond = -60.0;
		}
		dbPerSecond = Math.max(-200.0, Math.min(-1.0, dbPerSecond));
		double decay = Math.pow(10.0,
			dbPerSecond / (10.0 * sampleRate));
		double energy = startEnergy;
		for (int frame = start; frame < envelope.length; frame++) {
			if (envelope[frame] > energy) {
				energy = envelope[frame];
			} else {
				envelope[frame] = energy;
				energy = Math.max(MIN_ENERGY, energy * decay);
			}
		}
	}

	private static void fillPair(float[] target,
								 LegacyTapBaker.BakedMatrix taps,
								 int input, int output, int start,
								 int fadeFrames, double energy,
								 double[] envelope,
								 Parameters parameters) {
		int frames = target.length;
		for (int frame = 0; frame < frames; frame++) {
			double tap = taps.sample(input, output, frame);
			double tapGain = 1.0;
			if (fadeFrames > 0 && frame >= start) {
				if (frame >= start + fadeFrames) {
					tapGain = 0.0;
				} else {
					double theta = 0.5 * Math.PI
						* (frame - start) / fadeFrames;
					tapGain = Math.cos(theta);
				}
			}
			target[frame] = (float) (tap * tapGain);
		}
		if (energy <= MIN_ENERGY) {
			return;
		}
		LateTailProfile profile = parameters.profile(input);
		if (profile != null) {
			fillBandedTail(target, input, output, start, fadeFrames, energy,
				profile, parameters);
			return;
		}
		fillLegacyTail(target, input, output, start, fadeFrames, energy,
			envelope, parameters);
	}

	/**
	 * Per-band tail: one band-limited noise stream per EDR band, each scaled by
	 * the square root of its own measured energy curve. The summed tail keeps
	 * the decay of every band instead of one global envelope.
	 */
	private static void fillBandedTail(float[] target,
									   int input, int output, int start,
									   int fadeFrames, double energy,
									   LateTailProfile profile,
									   Parameters parameters) {
		int frames = target.length;
		int rate = parameters.sampleRate();
		int bands = Math.min(LateTailProfile.BANDS, profile.bands());
		if (bands <= 0) {
			return;
		}
		double binFrames = Math.max(1.0,
			profile.binSeconds() * parameters.sampleRate());
		double[][] curve = new double[bands][frames];
		boolean any = false;
		for (int band = 0; band < bands; band++) {
			for (int frame = 0; frame < frames; frame++) {
				double value = profile.energyAt(input, band,
					frame / (double) rate) / binFrames;
				curve[band][frame] = Math.max(0.0, value);
				any |= value > MIN_ENERGY;
			}
		}
		if (!any) {
			return;
		}
		Biquad[] filters = new Biquad[bands];
		double[] bandNorm = new double[bands];
		for (int band = 0; band < bands; band++) {
			double center = Math.min(HighFrequencyBands.FREQUENCIES_HZ[band],
				rate * 0.45);
			double lower = center / Math.sqrt(2.0);
			double upper = Math.min(rate * 0.45, center * Math.sqrt(2.0));
			double bandwidth = Math.max(1.0, upper - lower);
			double q = center / bandwidth;
			filters[band] = Biquad.bandPass(center, q, rate);
			// Constant-peak band-pass noise power scales with its bandwidth.
			// Compensate so the curve alone sets the relative band level.
			double noiseGain = Math.sqrt(Math.PI * bandwidth / rate);
			bandNorm[band] = 1.0 / Math.max(1.0e-6, noiseGain);
		}
		double[] z1 = new double[bands];
		double[] z2 = new double[bands];
		double[] tail = new double[frames];
		double tailEnergy = 0.0;
		// A one-pole low-pass on the noise source keeps the synthetic tail from
		// extending flat to Nyquist. The per-band EDR profile still shapes the
		// decay below the cutoff, so this is a ceiling, not a replacement for
		// the band EQ.
		double lowPassHz = Math.max(200.0, Math.min(rate * 0.45,
			parameters.tailLowPassHz()));
		double lowPassAlpha = 1.0 - Math.exp(-2.0 * Math.PI * lowPassHz / rate);
		double lowPassState = 0.0;
		Random random = new Random(parameters.seed()
			^ ((long) input << 32) ^ (output * 0x9E3779B9L));
		for (int frame = 0; frame < frames; frame++) {
			double noise = random.nextDouble() * 2.0 - 1.0;
			lowPassState += lowPassAlpha * (noise - lowPassState);
			double gain = tailGain(frame, start, fadeFrames);
			double sum = 0.0;
			for (int band = 0; band < bands; band++) {
				Biquad section = filters[band];
				double y = section.b0() * lowPassState + z1[band];
				z1[band] = section.b1() * lowPassState - section.a1() * y
					+ z2[band];
				z2[band] = section.b2() * lowPassState - section.a2() * y;
				sum += y * bandNorm[band] * Math.sqrt(curve[band][frame]);
			}
			double value = sum * gain;
			tail[frame] = value;
			tailEnergy += value * value;
		}
		if (tailEnergy <= MIN_ENERGY) {
			return;
		}
		double scale = Math.sqrt(energy / tailEnergy);
		for (int frame = 0; frame < frames; frame++) {
			target[frame] += (float) (tail[frame] * scale);
		}
	}

	private static void fillLegacyTail(float[] target,
									   int input, int output, int start,
									   int fadeFrames, double energy,
									   double[] envelope,
									   Parameters parameters) {
		int frames = target.length;
		double[] tail = new double[frames];
		Random random = new Random(parameters.seed()
			^ ((long) input << 32) ^ (output * 0x9E3779B9L));
		float[] bands = parameters.bands(input);
		double lowPassHz = bands == null ? parameters.tailLowPassHz()
			: parameters.bandTailLowPassHz();
		Biquad filter = Biquad.lowPass(lowPassHz, Biquad.DEFAULT_Q,
			parameters.sampleRate());
		Biquad[] bandEq = bands == null ? null
			: HighFrequencyBandEq.sections(bands, parameters.sampleRate());
		int bandCount = bandEq == null ? 0 : bandEq.length;
		double[] bandZ1 = new double[bandCount];
		double[] bandZ2 = new double[bandCount];
		double z1 = 0.0;
		double z2 = 0.0;
		double tailEnergy = 0.0;
		for (int frame = 0; frame < frames; frame++) {
			double noise = random.nextDouble() * 2.0 - 1.0;
			double y = filter.b0() * noise + z1;
			z1 = filter.b1() * noise - filter.a1() * y + z2;
			z2 = filter.b2() * noise - filter.a2() * y;
			for (int band = 0; band < bandCount; band++) {
				Biquad section = bandEq[band];
				if (section == null) {
					continue;
				}
				double filtered = section.b0() * y + bandZ1[band];
				bandZ1[band] = section.b1() * y - section.a1() * filtered
					+ bandZ2[band];
				bandZ2[band] = section.b2() * y - section.a2() * filtered;
				y = filtered;
			}
			double gain = tailGain(frame, start, fadeFrames);
			double value = y * gain * Math.sqrt(envelope[frame]);
			tail[frame] = value;
			tailEnergy += value * value;
		}
		if (tailEnergy <= MIN_ENERGY) {
			return;
		}
		double scale = Math.sqrt(energy / tailEnergy);
		for (int frame = 0; frame < frames; frame++) {
			target[frame] += (float) (tail[frame] * scale);
		}
	}

	private static double tailGain(int frame, int start, int fadeFrames) {
		if (fadeFrames <= 0 || frame < start) {
			return 0.0;
		}
		if (frame >= start + fadeFrames) {
			return 1.0;
		}
		return Math.sin(0.5 * Math.PI * (frame - start) / fadeFrames);
	}
}
