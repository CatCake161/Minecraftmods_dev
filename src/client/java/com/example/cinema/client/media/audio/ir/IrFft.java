package com.example.cinema.client.media.audio.ir;

/**
 * Minimal in-place radix-2 complex FFT for the offline IR measurement.
 *
 * <p>The production DSP {@code com.example.cinema.client.media.audio.dsp.Fft}
 * is package-private, so the measurement path keeps its own copy rather than
 * widening the visibility of a shared audio class. Forward uses
 * {@code e^(-i*2*pi*k*n/N)}; inverse applies the {@code 1/N} scale and
 * {@code e^(+i*2*pi*k*n/N)}.
 */
public final class IrFft {
	/** Largest supported power-of-two FFT size that fits a positive int. */
	private static final int MAX_POWER_OF_TWO = 1 << 30;

	private IrFft() {
	}

	/**
	 * Smallest power of two greater than or equal to {@code value}.
	 * Rejects values above {@code 2^30} instead of overflowing into a
	 * non-progressing shift loop.
	 */
	public static int nextPowerOfTwo(int value) {
		if (value <= 1) {
			return 1;
		}
		if (value > MAX_POWER_OF_TWO) {
			throw new IllegalArgumentException(
				"FFT size exceeds the supported power-of-two range");
		}
		int result = 1;
		while (result < value) {
			result <<= 1;
		}
		return result;
	}

	public static void transform(double[] re, double[] im, boolean inverse) {
		int n = re.length;
		if (n != im.length || n == 0 || (n & (n - 1)) != 0) {
			throw new IllegalArgumentException("FFT needs two power-of-two arrays");
		}
		for (int i = 1, j = 0; i < n; i++) {
			int bit = n >> 1;
			while ((j & bit) != 0) {
				j ^= bit;
				bit >>= 1;
			}
			j ^= bit;
			if (i < j) {
				double tr = re[i];
				re[i] = re[j];
				re[j] = tr;
				double ti = im[i];
				im[i] = im[j];
				im[j] = ti;
			}
		}
		for (int len = 2; len <= n; len <<= 1) {
			double angle = (inverse ? 2.0 : -2.0) * Math.PI / len;
			double stepRe = Math.cos(angle);
			double stepIm = Math.sin(angle);
			int half = len >> 1;
			for (int start = 0; start < n; start += len) {
				double wRe = 1.0;
				double wIm = 0.0;
				for (int j = 0; j < half; j++) {
					int even = start + j;
					int odd = even + half;
					double oddRe = re[odd] * wRe - im[odd] * wIm;
					double oddIm = re[odd] * wIm + im[odd] * wRe;
					re[odd] = re[even] - oddRe;
					im[odd] = im[even] - oddIm;
					re[even] += oddRe;
					im[even] += oddIm;
					double nextRe = wRe * stepRe - wIm * stepIm;
					wIm = wRe * stepIm + wIm * stepRe;
					wRe = nextRe;
				}
			}
		}
		if (inverse) {
			double scale = 1.0 / n;
			for (int i = 0; i < n; i++) {
				re[i] *= scale;
				im[i] *= scale;
			}
		}
	}
}
