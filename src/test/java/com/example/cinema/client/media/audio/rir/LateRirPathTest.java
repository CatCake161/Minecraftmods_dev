package com.example.cinema.client.media.audio.rir;

import com.example.cinema.client.media.audio.dsp.CudaRayTracer;
import com.example.cinema.client.media.audio.dsp.RtLateFieldBins;
import com.example.cinema.client.media.audio.reflection.LateReflectionBus;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LateRirPathTest {
	private static final int SAMPLE_RATE = 8_000;
	private static final int BLOCK = 128;

	@Test
	void buildsAndProcessesARequestedMatrix() throws Exception {
		LateRirPath path = new LateRirPath(SAMPLE_RATE, BLOCK, 2, 0.5);
		try {
			LateReflectionBus.Tap tap = new LateReflectionBus.Tap(0, 0.002,
				0.5, 7_000.0, new float[]{0.0f, 0.0f, -1.0f},
				new int[]{0, 1}, new float[]{0.8f, 0.6f});
			path.request(List.of(tap));
			long deadline = System.currentTimeMillis() + 2_000L;
			while (!path.ready() && System.currentTimeMillis() < deadline) {
				Thread.sleep(10L);
			}
			assertTrue(path.ready(), "late RIR should be prepared");

			float[][] input = new float[6][BLOCK];
			input[0][0] = 1.0f;
			float[][] output = new float[2][BLOCK];
			assertTrue(path.processBlock(input, BLOCK, output));
			assertTrue(path.processedBlocks() > 0);
			boolean nonzero = false;
			for (float value : output[0]) {
				nonzero |= Math.abs(value) > 1.0e-6;
			}
			assertTrue(nonzero, "late output should contain energy");
			assertTrue(path.averageBlockMillis() >= 0.0);
		} finally {
			path.close();
		}
	}

	@Test
	void resetStateClearsHistoryButKeepsTheBakedMatrix() throws Exception {
		LateRirPath path = new LateRirPath(SAMPLE_RATE, BLOCK, 2, 0.5);
		try {
			LateReflectionBus.Tap tap = new LateReflectionBus.Tap(0, 0.002,
				0.5, 7_000.0, new float[]{0.0f, 0.0f, -1.0f},
				new int[]{0, 1}, new float[]{0.8f, 0.6f});
			path.request(List.of(tap));
			long deadline = System.currentTimeMillis() + 2_000L;
			while (!path.ready() && System.currentTimeMillis() < deadline) {
				Thread.sleep(10L);
			}
			assertTrue(path.ready(), "late RIR should be prepared");
			float[][] input = new float[6][BLOCK];
			float[][] output = new float[2][BLOCK];
			input[0][0] = 1.0f;
			boolean nonzero = false;
			for (int block = 0; block < 32 && !nonzero; block++) {
				path.processBlock(input, BLOCK, output);
				nonzero = hasEnergy(output);
				java.util.Arrays.fill(input[0], 0.0f);
			}
			assertTrue(nonzero, "impulse should produce late energy");

			path.resetState();
			assertTrue(path.ready(), "resetState must keep the loaded matrix/taps");
			assertNotNull(path.lastMatrix());
			float[][] zero = new float[6][BLOCK];
			assertTrue(path.processBlock(zero, BLOCK, output));
			assertTrue(!hasEnergy(output), "convolution history must be cleared");

			input[0][0] = 1.0f;
			nonzero = false;
			for (int block = 0; block < 32 && !nonzero; block++) {
				path.processBlock(input, BLOCK, output);
				nonzero = hasEnergy(output);
				java.util.Arrays.fill(input[0], 0.0f);
			}
			assertTrue(nonzero, "the retained matrix should still convolve");
		} finally {
			path.close();
		}
	}

	@Test
	void preparedRequestPublishesToWorker() throws Exception {
		LateRirPath path = new LateRirPath(SAMPLE_RATE, BLOCK, 2, 0.5);
		try {
			LateReflectionBus.Tap tap = new LateReflectionBus.Tap(0, 0.002,
				0.5, 7_000.0, new float[]{0.0f, 0.0f, -1.0f},
				new int[]{0, 1}, new float[]{0.8f, 0.6f});
			LateRirPath.PreparedRequest prepared =
				LateRirPath.prepareRequest(List.of(tap), null);
			path.requestPrepared(prepared);
			assertTrue(path.requestCount() >= 1L);
			long deadline = System.currentTimeMillis() + 2_000L;
			while (!path.ready() && System.currentTimeMillis() < deadline) {
				Thread.sleep(10L);
			}
			assertTrue(path.ready(), "prepared late RIR should bake");
			assertTrue(path.bakeCount() >= 1L);
			assertTrue(path.lastMatrix() != null);
		} finally {
			path.close();
		}
	}

	private static boolean hasEnergy(float[][] output) {
		for (float[] channel : output) {
			for (float value : channel) {
				if (Math.abs(value) > 1.0e-6f) {
					return true;
				}
			}
		}
		return false;
	}

	@Test
	void buildsARequestedMatrixWithAnEdrProfile() throws Exception {
		LateRirPath path = new LateRirPath(SAMPLE_RATE, BLOCK, 2, 0.5);
		try {
			LateReflectionBus.Tap tap = new LateReflectionBus.Tap(0, 0.002,
				0.5, 7_000.0, new float[]{0.0f, 0.0f, -1.0f},
				new int[]{0, 1}, new float[]{0.8f, 0.6f});
			int bins = CudaRayTracer.EDR_TIME_BINS;
			int bands = LateTailProfile.BANDS;
			float[] edr = new float[RtLateFieldBins.CHANNELS * bins * bands];
			for (int bin = 0; bin < bins; bin++) {
				for (int band = 0; band < bands; band++) {
					double ratio = band >= 3 ? 0.35 : 0.9;
					edr[bin * bands + band] = (float) Math.pow(ratio, bin);
				}
			}
			LateTailProfile profile = LateTailProfile.fromEdr(edr, bins,
				CudaRayTracer.EDR_BIN_SECONDS, RtLateFieldBins.CHANNELS,
				bands);
			assertTrue(profile != null, "profile should be built");
			path.request(List.of(tap), profile);
			long deadline = System.currentTimeMillis() + 2_000L;
			while (!path.ready() && System.currentTimeMillis() < deadline) {
				Thread.sleep(10L);
			}
			assertTrue(path.ready(), "late RIR should be prepared");
			assertTrue(path.lastTailProfile() != null,
				"the baked matrix should keep its EDR profile");
			assertTrue(path.lastMatrix() != null);
		} finally {
			path.close();
		}
	}
}
