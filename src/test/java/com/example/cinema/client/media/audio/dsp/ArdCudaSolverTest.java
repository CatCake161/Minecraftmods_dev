package com.example.cinema.client.media.audio.dsp;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Correctness check for the time-chunked ARD kernel. The GPU must reproduce
 * the same per-step recurrence as a plain float CPU loop, including the
 * multi-chunk host loop and the force/no-force split.
 */
class ArdCudaSolverTest {
	@Test
	void chunkedKernelMatchesCpuRecurrence() {
		Assumptions.assumeTrue(ArdCudaSolver.available(),
			"CUDA ARD unavailable");
		int n = 64;
		int steps = 20_000;
		int forceSteps = 512;
		float dt = 1.0f / 48_000.0f;
		float tau = (float) (1.0 / (2.0 * Math.PI * 500.0));
		float t0 = 4.0f * tau;
		float[] a = new float[n];
		float[] b = new float[n];
		float[] d = new float[n];
		float[] e = new float[n];
		float[] forceP = new float[n];
		float[] forceV = new float[n];
		float[] psi = new float[n];
		for (int i = 0; i < n; i++) {
			float k = (i + 1) / (float) n;
			a[i] = 0.99f - 0.001f * k;
			b[i] = 0.001f + 0.0001f * k;
			d[i] = -0.01f + 0.0001f * k;
			e[i] = 0.99f - 0.0005f * k;
			forceP[i] = 0.1f * (float) Math.sin(0.37 * i);
			forceV[i] = 0.05f * (float) Math.cos(0.53 * i);
			psi[i] = 0.02f * (float) Math.sin(0.11 * i + 0.3);
		}
		float[] expected = cpu(a, b, d, e, forceP, forceV, psi,
			steps, forceSteps, dt, tau, t0);
		float[] actual = ArdCudaSolver.render(new ArdCudaSolver.Input(
			a, b, d, e, forceP, forceV, psi, steps, forceSteps,
			dt, tau, t0));
		assertEquals(steps, actual.length);
		for (int step = 0; step < steps; step++) {
			float tolerance = 1.0e-4f + 1.0e-4f * Math.abs(expected[step]);
			assertEquals(expected[step], actual[step], tolerance,
				"sample " + step);
		}
	}

	private static float[] cpu(float[] a, float[] b, float[] d, float[] e,
							   float[] forceP, float[] forceV, float[] psi,
							   int steps, int forceSteps, float dt,
							   float tau, float t0) {
		int n = a.length;
		float[] p = new float[n];
		float[] v = new float[n];
		float[] out = new float[steps];
		for (int step = 0; step < steps; step++) {
			float time = (float) step * dt;
			float x = (time - t0) / tau;
			float s = (float) Math.exp(-0.5 * x * x);
			boolean force = step < forceSteps;
			float acc = 0.0f;
			for (int i = 0; i < n; i++) {
				float pn;
				float vn;
				if (force) {
					pn = Math.fma(a[i], p[i],
						Math.fma(b[i], v[i], s * forceP[i]));
					vn = Math.fma(d[i], p[i],
						Math.fma(e[i], v[i], s * forceV[i]));
				} else {
					pn = Math.fma(a[i], p[i], b[i] * v[i]);
					vn = Math.fma(d[i], p[i], e[i] * v[i]);
				}
				p[i] = pn;
				v[i] = vn;
				acc = Math.fma(pn, psi[i], acc);
			}
			out[step] = acc;
		}
		return out;
	}
}
