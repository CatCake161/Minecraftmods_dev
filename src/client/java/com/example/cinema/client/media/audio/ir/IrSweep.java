package com.example.cinema.client.media.audio.ir;

/**
 * Offline impulse-response measurement DSP: exponential sine sweep generation,
 * frequency-domain inverse filtering, IR windowing and the stereo-to-mono
 * downmix used by {@link LoopbackIrEngine}.
 *
 * <p>Everything here is plain Java so the measurement maths can be unit tested
 * without an OpenAL device. The sweep is the standard Farina exponential sine
 * sweep; deconvolution is a regularized spectral division, which is numerically
 * stable for the 16-bit loopback capture.
 */
public final class IrSweep {
	public static final double DEFAULT_START_HZ = 10.0;
	public static final double DEFAULT_END_HZ = 22_000.0;
	public static final double DEFAULT_LEVEL_DBFS = -20.0;
	/** Fade-in/out of the generated sweep, so the buffer never starts with a click. */
	public static final double DEFAULT_FADE_SECONDS = 0.02;
	public static final int DEFAULT_SAMPLE_RATE = 48_000;
	/** Relative regularization added to |X|^2 before the spectral division. */
	private static final double REGULARIZATION = 1.0e-9;

	private IrSweep() {
	}

	/**
	 * Exponential sweep from {@code startHz} to {@code endHz} over
	 * {@code seconds}, at {@code levelDbfs} peak amplitude.
	 *
	 * <pre>
	 * x(t) = A * sin( 2*pi*f1*T/ln(f2/f1) * (exp(t/T*ln(f2/f1)) - 1) )
	 * </pre>
	 */
	public static float[] exponentialSweep(double seconds, int sampleRate,
										   double startHz, double endHz,
										   double levelDbfs, double fadeSeconds) {
		if (!(seconds > 0.0) || sampleRate < 8_000) {
			throw new IllegalArgumentException("invalid sweep duration/sample rate");
		}
		if (!(startHz > 0.0) || !(endHz > startHz)) {
			throw new IllegalArgumentException("invalid sweep band");
		}
		int frames = (int) Math.round(seconds * sampleRate);
		float[] sweep = new float[frames];
		double ratio = Math.log(endHz / startHz);
		double k = 2.0 * Math.PI * startHz * seconds / ratio;
		double amplitude = Math.pow(10.0, levelDbfs / 20.0);
		for (int i = 0; i < frames; i++) {
			double t = i / (double) sampleRate;
			double phase = k * (Math.exp(t / seconds * ratio) - 1.0);
			sweep[i] = (float) (amplitude * Math.sin(phase));
		}
		applyFades(sweep, sampleRate, fadeSeconds);
		return sweep;
	}

	public static float[] exponentialSweep(double seconds, int sampleRate) {
		return exponentialSweep(seconds, sampleRate, DEFAULT_START_HZ,
			DEFAULT_END_HZ, DEFAULT_LEVEL_DBFS, DEFAULT_FADE_SECONDS);
	}

	private static void applyFades(float[] samples, int sampleRate,
								   double fadeSeconds) {
		int fade = (int) Math.round(fadeSeconds * sampleRate);
		if (fade <= 0) {
			return;
		}
		int length = Math.min(fade, samples.length / 2);
		for (int i = 0; i < length; i++) {
			double w = 0.5 - 0.5 * Math.cos(Math.PI * i / length);
			samples[i] *= (float) w;
			samples[samples.length - 1 - i] *= (float) w;
		}
	}

	/**
	 * Least-squares deconvolution {@code h = IFFT(Y * conj(X) / (|X|^2 + eps))}
	 * of a recorded loopback capture against the played sweep.
	 *
	 * <p>The returned array starts at sample 0 of the capture, so the direct
	 * arrival keeps its real latency instead of being shifted to t=0.
	 */
	public static float[] deconvolve(float[] recorded, float[] sweep) {
		if (recorded == null || sweep == null || recorded.length == 0
			|| sweep.length == 0) {
			throw new IllegalArgumentException("empty capture or sweep");
		}
		long needed = (long) recorded.length + sweep.length;
		if (needed > (1 << 30)) {
			throw new IllegalArgumentException(
				"capture and sweep exceed the maximum FFT size");
		}
		int size = IrFft.nextPowerOfTwo((int) needed);
		double[] xr = new double[size];
		double[] xi = new double[size];
		double[] yr = new double[size];
		double[] yi = new double[size];
		for (int i = 0; i < sweep.length; i++) {
			xr[i] = sweep[i];
		}
		for (int i = 0; i < recorded.length; i++) {
			yr[i] = recorded[i];
		}
		IrFft.transform(xr, xi, false);
		IrFft.transform(yr, yi, false);
		double peakPower = 0.0;
		for (int i = 0; i < size; i++) {
			double power = xr[i] * xr[i] + xi[i] * xi[i];
			if (power > peakPower) {
				peakPower = power;
			}
		}
		double epsilon = Math.max(1.0e-30, peakPower * REGULARIZATION);
		for (int i = 0; i < size; i++) {
			double power = xr[i] * xr[i] + xi[i] * xi[i] + epsilon;
			double re = (yr[i] * xr[i] + yi[i] * xi[i]) / power;
			double im = (yi[i] * xr[i] - yr[i] * xi[i]) / power;
			xr[i] = re;
			xi[i] = im;
		}
		IrFft.transform(xr, xi, true);
		float[] ir = new float[recorded.length];
		for (int i = 0; i < ir.length; i++) {
			ir[i] = (float) xr[i];
		}
		return ir;
	}

	/** Index of the largest absolute sample, or {@code -1} for empty input. */
	public static int peakIndex(float[] samples) {
		int index = -1;
		double peak = 0.0;
		for (int i = 0; i < samples.length; i++) {
			double value = Math.abs(samples[i]);
			if (value > peak) {
				peak = value;
				index = i;
			}
		}
		return index;
	}

	public static float peakAmplitude(float[] samples) {
		float peak = 0.0f;
		for (float sample : samples) {
			float value = Math.abs(sample);
			if (value > peak) {
				peak = value;
			}
		}
		return peak;
	}

	/**
	 * Applies the measurement window: a half-cosine over {@code preSeconds}
	 * before the peak (5 ms by default) and an exponential tail that reaches
	 * -60 dB after {@code tailSeconds}. {@link LoopbackIrEngine} passes its
	 * configured {@code TAIL_SECONDS} (5 s). Samples before the pre-window are
	 * dropped.
	 */
	public static float[] windowResponse(float[] ir, int sampleRate,
										 double preSeconds,
										 double tailSeconds) {
		int peak = peakIndex(ir);
		if (peak < 0) {
			return new float[0];
		}
		int preFrames = Math.max(1,
			(int) Math.round(Math.max(0.0, preSeconds) * sampleRate));
		int tailFrames = Math.max(1,
			(int) Math.round(Math.max(0.0, tailSeconds) * sampleRate));
		int start = Math.max(0, peak - preFrames);
		int end = Math.min(ir.length, peak + tailFrames);
		float[] out = new float[Math.max(0, end - start)];
		int fadeLength = peak - start;
		double decay = 6.907755278982137 / tailFrames;
		for (int i = 0; i < out.length; i++) {
			int index = start + i;
			double weight;
			if (index < peak && fadeLength > 0) {
				weight = 0.5 - 0.5 * Math.cos(Math.PI * (index - start)
					/ fadeLength);
			} else {
				weight = Math.exp(-decay * (index - peak));
			}
			out[i] = (float) (ir[index] * weight);
		}
		return out;
	}

	/** Scales {@code samples} so the absolute peak sits at {@code peakDbfs}. */
	public static float[] normalizePeak(float[] samples, double peakDbfs) {
		float peak = peakAmplitude(samples);
		if (!(peak > 0.0f)) {
			return samples.clone();
		}
		double target = Math.pow(10.0, peakDbfs / 20.0);
		float scale = (float) (target / peak);
		float[] out = new float[samples.length];
		for (int i = 0; i < samples.length; i++) {
			out[i] = samples[i] * scale;
		}
		return out;
	}

	/**
	 * Time from {@code peakIndex} until the envelope falls {@code db} below the
	 * peak. Returns 0 when the response never reaches the threshold again (for
	 * example a pure single-tap IR shorter than the window).
	 */
	public static double decaySeconds(float[] samples, int sampleRate,
									  int peakIndex, double db) {
		if (peakIndex < 0 || peakIndex >= samples.length || sampleRate <= 0) {
			return 0.0;
		}
		float peak = Math.abs(samples[peakIndex]);
		if (!(peak > 0.0f)) {
			return 0.0;
		}
		double threshold = peak * Math.pow(10.0, -Math.abs(db) / 20.0);
		for (int i = samples.length - 1; i > peakIndex; i--) {
			if (Math.abs(samples[i]) >= threshold) {
				return (i - peakIndex) / (double) sampleRate;
			}
		}
		return 0.0;
	}

	/**
	 * Java-side downmix of interleaved 16-bit stereo loopback output:
	 * {@code mono[n] = (L[n] + R[n]) / 2} in the -1..1 float domain.
	 */
	public static float[] downmixStereo(short[] interleaved, int frames) {
		int count = Math.min(Math.max(0, frames), interleaved.length / 2);
		float[] mono = new float[count];
		for (int i = 0; i < count; i++) {
			int left = interleaved[i * 2];
			int right = interleaved[i * 2 + 1];
			mono[i] = (left + right) * 0.5f / 32768.0f;
		}
		return mono;
	}

	/** Float loopback downmix; values are already normalized. */
	public static float[] downmixStereo(float[] interleaved, int frames) {
		int count = Math.min(Math.max(0, frames), interleaved.length / 2);
		float[] mono = new float[count];
		for (int i = 0; i < count; i++) {
			mono[i] = (interleaved[i * 2] + interleaved[i * 2 + 1]) * 0.5f;
		}
		return mono;
	}
}
