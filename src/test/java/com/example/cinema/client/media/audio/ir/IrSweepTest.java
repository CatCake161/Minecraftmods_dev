package com.example.cinema.client.media.audio.ir;

import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * OpenAL-free checks of the sweep, the inverse-filter deconvolution, the
 * window/normalization and the stereo-to-mono downmix.
 */
class IrSweepTest {
	private static final int RATE = 48_000;

	/** Linear convolution through the same FFT the measurement uses. */
	private static float[] convolve(float[] a, float[] b) {
		int size = IrFft.nextPowerOfTwo(a.length + b.length);
		double[] ar = new double[size];
		double[] ai = new double[size];
		double[] br = new double[size];
		double[] bi = new double[size];
		for (int i = 0; i < a.length; i++) {
			ar[i] = a[i];
		}
		for (int i = 0; i < b.length; i++) {
			br[i] = b[i];
		}
		IrFft.transform(ar, ai, false);
		IrFft.transform(br, bi, false);
		for (int i = 0; i < size; i++) {
			double re = ar[i] * br[i] - ai[i] * bi[i];
			double im = ar[i] * bi[i] + ai[i] * br[i];
			ar[i] = re;
			ai[i] = im;
		}
		IrFft.transform(ar, ai, true);
		float[] out = new float[a.length + b.length - 1];
		for (int i = 0; i < out.length; i++) {
			out[i] = (float) ar[i];
		}
		return out;
	}

	@Test
	void sweepHasRequestedLengthAndLevel() {
		float[] sweep = IrSweep.exponentialSweep(5.0, RATE);
		assertEquals(5 * RATE, sweep.length);
		float peak = IrSweep.peakAmplitude(sweep);
		assertEquals(0.1f, peak, 2.0e-3f, "-20 dBFS peak");
		assertEquals(0.0f, sweep[0], 1.0e-6f, "fade-in starts at silence");
		assertEquals(0.0f, sweep[sweep.length - 1], 1.0e-6f,
			"fade-out ends at silence");
	}

	@Test
	void fftRoundTripPreservesSignal() {
		Random random = new Random(7L);
		double[] re = new double[256];
		double[] im = new double[256];
		double[] original = new double[256];
		for (int i = 0; i < re.length; i++) {
			re[i] = random.nextDouble() - 0.5;
			original[i] = re[i];
		}
		IrFft.transform(re, im, false);
		IrFft.transform(re, im, true);
		for (int i = 0; i < re.length; i++) {
			assertEquals(original[i], re[i], 1.0e-9);
			assertEquals(0.0, im[i], 1.0e-9);
		}
	}

	@Test
	void deconvolutionRecoversKnownImpulseResponse() {
		float[] sweep = IrSweep.exponentialSweep(0.5, RATE);
		int direct = 137;
		int echo = 401;
		float directGain = 0.5f;
		float echoGain = 0.25f;
		float[] truth = new float[600];
		truth[direct] = directGain;
		truth[echo] = echoGain;
		float[] recorded = convolve(sweep, truth);

		float[] ir = IrSweep.deconvolve(recorded, sweep);

		assertEquals(direct, IrSweep.peakIndex(ir), "direct arrival position");
		// The sweep only carries 10 Hz..22 kHz, so a full-band delta cannot be
		// restored exactly: the unplayed bands are missing by design. Absolute
		// gain is normalized later; the tap *ratio* must be exact.
		assertEquals(directGain, ir[direct], 0.06,
			"inverse filter restores the in-band amplitude");
		assertEquals(echoGain / directGain, ir[echo] / ir[direct], 0.01,
			"echo-to-direct ratio survives deconvolution");
		double residual = 0.0;
		for (int i = 0; i < ir.length; i++) {
			if (i < direct - 8 || (i > direct + 8 && i < echo - 8)
				|| i > echo + 8) {
				residual = Math.max(residual, Math.abs(ir[i]));
			}
		}
		assertTrue(residual < 0.03,
			"off-peak residual stays low (band-edge ringing): " + residual);
	}

	@Test
	void windowKeepsFiveMillisecondsBeforePeakAndExponentialTail() {
		float[] ir = new float[2 * RATE];
		java.util.Arrays.fill(ir, 0.5f);
		ir[2_400] = 1.0f;
		float[] windowed = IrSweep.windowResponse(ir, RATE, 0.005, 1.5);

		int pre = (int) Math.round(0.005 * RATE);
		assertEquals(pre + (int) Math.round(1.5 * RATE), windowed.length);
		assertEquals(1.0f, windowed[pre], 1.0e-6f, "peak stays at unity");
		assertEquals(0.0f, windowed[0], 1.0e-6f, "pre-window fades from silence");
		// -60 dB at the end of the 1.5 s tail window.
		assertTrue(windowed[windowed.length - 1] < 1.0e-3f);
	}

	@Test
	void normalizationPlacesPeakAtMinusOneDbfs() {
		float[] ir = {0.0f, -0.25f, 0.5f, 0.0f};
		float[] normalized = IrSweep.normalizePeak(ir, -1.0);
		double target = Math.pow(10.0, -1.0 / 20.0);
		assertEquals(target, IrSweep.peakAmplitude(normalized), 1.0e-6);
		assertEquals(target, normalized[2], 1.0e-6f, "positive peak is scaled");
	}

	@Test
	void decayTimeMeasuresSixtyDbFall() {
		float[] ir = new float[RATE + 1];
		ir[0] = 1.0f;
		for (int i = 1; i < ir.length; i++) {
			ir[i] = (float) Math.pow(10.0, -3.0 * i / (double) RATE);
		}
		double decay = IrSweep.decaySeconds(ir, RATE, 0, 60.0);
		assertEquals(1.0, decay, 0.01);
	}

	@Test
	void downmixAveragesLeftAndRight() {
		short[] interleaved = {16_384, 16_384, 1_000, -1_000, -32_768, 0};
		float[] mono = IrSweep.downmixStereo(interleaved, 3);
		assertEquals(3, mono.length);
		assertEquals(0.5f, mono[0], 1.0e-6f);
		assertEquals(0.0f, mono[1], 1.0e-6f);
		assertEquals(-0.5f, mono[2], 1.0e-6f);
	}

	@Test
	void floatDownmixKeepsFullScale() {
		float[] interleaved = {0.25f, 0.75f, -0.5f, 0.5f};
		float[] mono = IrSweep.downmixStereo(interleaved, 2);
		assertEquals(2, mono.length);
		assertEquals(0.5f, mono[0], 1.0e-7f);
		assertEquals(0.0f, mono[1], 1.0e-7f);
	}
}
