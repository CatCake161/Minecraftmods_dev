package com.example.cinema.client.media.audio.rir;

import com.example.cinema.client.media.audio.dsp.MinimumPhaseFir;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RirDirectPathTest {
	private static final int SAMPLE_RATE = 8_000;
	private static final int BLOCK = 128;

	@Test
	void appliesFiltersWithoutExtraDelay() {
		MinimumPhaseFir left = fir(new float[]{1.0f, -0.5f, 0.25f});
		MinimumPhaseFir right = fir(new float[]{0.5f, 0.1f});
		RirDirectPath path = new RirDirectPath(SAMPLE_RATE, BLOCK, 0.1);
		path.update(List.of(left, right));
		assertEquals(2, path.channels());
		assertEquals(0, path.latencyFrames());
		RirDirectPath.PreparedInfo info = path.preparedInfo();
		assertEquals(2, info.channels());
		assertEquals(3, info.frames());
		assertEquals(1, info.partitions());
		assertEquals("legacy-bake", info.solverId());

		int frames = 300;
		float[][] input = new float[2][frames];
		Random random = new Random(55L);
		for (int channel = 0; channel < 2; channel++) {
			for (int i = 0; i < frames; i++) {
				input[channel][i] = (float) (random.nextGaussian() * 0.2);
			}
		}
		float[][] output = new float[2][frames];
		int offset = 0;
		while (offset < frames) {
			int count = Math.min(BLOCK, frames - offset);
			float[][] in = new float[2][count];
			float[][] out = new float[2][count];
			for (int channel = 0; channel < 2; channel++) {
				System.arraycopy(input[channel], offset, in[channel], 0, count);
			}
			path.process(in, count, out);
			for (int channel = 0; channel < 2; channel++) {
				System.arraycopy(out[channel], 0, output[channel], offset,
					count);
			}
			offset += count;
		}

		double peak = 0.0;
		double error = 0.0;
		for (int channel = 0; channel < 2; channel++) {
			float[] taps = channel == 0 ? left.taps() : right.taps();
			for (int n = 0; n < frames; n++) {
				double expected = 0.0;
				for (int k = 0; k < taps.length && k <= n; k++) {
					expected += input[channel][n - k] * (double) taps[k];
				}
				peak = Math.max(peak, Math.abs(expected));
				error = Math.max(error,
					Math.abs(output[channel][n] - expected));
			}
		}
		assertTrue(error / Math.max(peak, 1.0e-12) < 1.0e-6,
			"direct path error " + error + " peak " + peak);
		assertEquals(3, path.processedBlocks());
		assertTrue(path.averageBlockMillis() >= 0.0);
		assertTrue(path.corePercent(SAMPLE_RATE) >= 0.0);
		path.reset();
		assertEquals(0, path.processedBlocks());
		assertEquals(0.0, path.averageBlockMillis());
	}

	@Test
	void unchangedFilterListReusesConvolver() {
		RirDirectPath path = new RirDirectPath(SAMPLE_RATE, BLOCK, 0.1);
		List<MinimumPhaseFir> filters = List.of(fir(new float[]{1.0f}));
		path.update(filters);
		PartitionedConvolver first = path.currentConvolver();
		path.update(filters);
		assertSame(first, path.currentConvolver());
	}

	@Test
	void changedFilterListPublishesNewKernel() {
		RirDirectPath path = new RirDirectPath(SAMPLE_RATE, BLOCK, 0.1);
		path.update(List.of(fir(new float[]{1.0f})));
		PartitionedConvolver convolver = path.currentConvolver();
		PartitionedConvolver.PreparedKernel first = convolver.currentKernel();
		path.update(List.of(fir(new float[]{0.5f})));
		assertSame(convolver, path.currentConvolver());
		float[][] input = new float[1][BLOCK];
		float[][] output = new float[1][BLOCK];
		path.process(input, BLOCK, output);
		assertNotSame(first, convolver.currentKernel());
	}

	@Test
	void rejectsFilterLongerThanCapacity() {
		RirDirectPath path = new RirDirectPath(SAMPLE_RATE, BLOCK, 0.01);
		assertThrows(IllegalArgumentException.class,
			() -> path.update(List.of(fir(new float[200]))));
	}

	@Test
	void publishPreparesKernelBeforeAudioThreadProcesses() {
		RirDirectPath path = new RirDirectPath(SAMPLE_RATE, BLOCK, 0.1);
		MinimumPhaseFir first = fir(new float[]{1.0f, -0.5f});
		assertTrue(path.publish(List.of(first)));
		assertFalse(path.publish(List.of(first)));
		assertEquals(1, path.channels());
		assertEquals(2, path.preparedInfo().frames());
		assertEquals(1, path.preparedInfo().partitions());
		PartitionedConvolver convolver = path.currentConvolver();
		assertNotSame(null, convolver);
		assertSame(null, convolver.currentKernel());
		float[][] input = new float[1][BLOCK];
		float[][] output = new float[1][BLOCK];
		input[0][0] = 1.0f;
		path.process(input, BLOCK, output);
		assertSame(convolver, path.currentConvolver());
		assertEquals(1.0f, output[0][0], 1.0e-5f);
		assertEquals(-0.5f, output[0][1], 1.0e-5f);
	}

	@Test
	void emptyFiltersProduceSilence() {
		RirDirectPath path = new RirDirectPath(SAMPLE_RATE, BLOCK, 0.1);
		path.update(List.of());
		assertEquals(0, path.channels());
		float[][] input = new float[1][BLOCK];
		input[0][0] = 1.0f;
		float[][] output = new float[1][BLOCK];
		output[0][0] = 1.0f;
		path.process(input, BLOCK, output);
		assertEquals(0.0f, output[0][0]);
	}

	private static MinimumPhaseFir fir(float[] taps) {
		return new MinimumPhaseFir(taps, 1.0, 0.0, 0.0, "test", 0.0, 0.0);
	}
}
