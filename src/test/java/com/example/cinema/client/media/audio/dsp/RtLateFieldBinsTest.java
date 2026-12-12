package com.example.cinema.client.media.audio.dsp;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Host-side binning contract for the order &gt;= 3 late field. No GPU is
 * involved: the bins consume {@link CudaRayTracer.Hit} records, so the merge
 * arithmetic can be checked directly.
 */
class RtLateFieldBinsTest {
	private static final int CHANNEL = 2;
	private static final int ORDER = 3;
	private static final float HIGH = 0.2f;
	private static final int MATERIAL = 5;

	@Test
	void directionBinsSpanTheSphere() {
		int rays = 2000;
		boolean[] used = new boolean[RtLateFieldBins.DIR_BINS];
		int distinct = 0;
		for (int i = 0; i < rays; i++) {
			float z = 1.0f - 2.0f * ((float) i + 0.5f) / rays;
			float r = (float) Math.sqrt(Math.max(0.0f, 1.0f - z * z));
			float phi = (float) i * 2.39996322972865332f;
			float x = (float) Math.cos(phi) * r;
			float y = (float) Math.sin(phi) * r;
			int bin = RtLateFieldBins.directionBin(x, y, z);
			assertTrue(bin >= 0 && bin < RtLateFieldBins.DIR_BINS,
				"bin out of range: " + bin);
			if (!used[bin]) {
				used[bin] = true;
				distinct++;
			}
		}
		assertTrue(distinct > RtLateFieldBins.DIR_BINS * 3 / 4,
			"a full-sphere ray set must fill the octahedral map, got "
				+ distinct);
		assertNotEquals(RtLateFieldBins.directionBin(0.0f, 0.0f, 1.0f),
			RtLateFieldBins.directionBin(0.0f, 0.0f, -1.0f),
			"the two poles must not share a bin");
		assertNotEquals(RtLateFieldBins.directionBin(1.0f, 0.0f, 0.0f),
			RtLateFieldBins.directionBin(-1.0f, 0.0f, 0.0f),
			"antipodal directions must not share a bin");

		// Grid-edge quantization: the six axis directions and both poles must
		// stay in range and land in distinct cells for the current grid edge.
		int[] axes = {
			RtLateFieldBins.directionBin(1.0f, 0.0f, 0.0f),
			RtLateFieldBins.directionBin(-1.0f, 0.0f, 0.0f),
			RtLateFieldBins.directionBin(0.0f, 1.0f, 0.0f),
			RtLateFieldBins.directionBin(0.0f, -1.0f, 0.0f),
			RtLateFieldBins.directionBin(0.0f, 0.0f, 1.0f),
			RtLateFieldBins.directionBin(0.0f, 0.0f, -1.0f),
		};
		for (int bin : axes) {
			assertTrue(bin >= 0 && bin < RtLateFieldBins.DIR_BINS,
				"axis bin out of range: " + bin);
		}
		assertEquals(axes.length,
			java.util.Arrays.stream(axes).distinct().count(),
			"every axis and pole must own a cell");
	}

	@Test
	void binIndexLayoutIsUnique() {
		int cells = RtLateFieldBins.CHANNELS * RtLateFieldBins.DELAY_BINS
			* RtLateFieldBins.DIR_BINS;
		assertEquals(cells, RtLateFieldBins.BIN_COUNT);
		assertEquals(0, RtLateFieldBins.index(0, 0, 0));
		assertEquals(cells - 1, RtLateFieldBins.index(
			RtLateFieldBins.CHANNELS - 1, RtLateFieldBins.DELAY_BINS - 1,
			RtLateFieldBins.DIR_BINS - 1));
	}

	/**
	 * The widened grid must stay inside the always-on memory budget: 6 x 256 x
	 * 576 bins at 72 bytes each is 60.8 MiB. The eight-band accumulator adds a
	 * lazily allocated ~30.3 MiB only when banded hits arrive. A 32-cell
	 * direction grid would need ~113 MiB before bands, which is why
	 * {@code DIR_GRID} is 24.
	 */
	@Test
	void tapsCarryEightBandGainsWhenMaterialsAreProvided() {
		RtLateFieldBins bins = new RtLateFieldBins();
		bins.add(0, 0.05, 0.0f, 0.0f, -1.0f, 0.2f, 0.8f, 3, 0);
		bins.finishPass();
		java.util.List<RtLateFieldBins.BinTap> taps = bins.taps(0.0,
			java.util.List.of(new com.example.cinema.client.media.audio
				.acoustics.room.AcousticMaterial("test", 0.1, 0.2, 0.8,
					0.1, 0.1, 0.1)), 20.0, 50.0, 101.325);
		assertEquals(1, taps.size());
		assertEquals(HighFrequencyBands.COUNT, taps.get(0).bands().length);
	}

	@Test
	void bandedHitsPublishPowerWeightedTilt() {
		RtLateFieldBins bins = new RtLateFieldBins();
		// Two hits in one bin: power 0.25 with flat bands and power 0.09 with
		// a strong high-band roll-off. The tilt must follow the power weights.
		float[] flat = {1.0f, 1.0f, 1.0f, 1.0f, 1.0f, 1.0f, 1.0f, 1.0f};
		float[] dark = {1.0f, 0.9f, 0.8f, 0.6f, 0.4f, 0.2f, 0.1f, 0.1f};
		assertTrue(bins.add(CHANNEL, 0.02, 1.0f, 0.0f, 0.0f, 0.5f, HIGH,
			ORDER, MATERIAL, 1.0, flat));
		assertTrue(bins.add(CHANNEL, 0.025, 1.0f, 0.0f, 0.0f, 0.3f, HIGH,
			ORDER, MATERIAL, 1.0, dark));
		bins.finishPass();
		List<RtLateFieldBins.BinTap> taps = bins.taps(0.0);
		assertEquals(1, taps.size());
		float weight = 0.25f + 0.09f;
		for (int band = 0; band < HighFrequencyBands.COUNT; band++) {
			double expected = (0.25 * flat[band] + 0.09 * dark[band]) / weight;
			assertEquals(expected, taps.get(0).bands()[band], 1.0e-6);
		}
		// Without per-hit bands the material/air fallback still fills them.
		RtLateFieldBins fallback = new RtLateFieldBins();
		fallback.add(CHANNEL, 0.02, 1.0f, 0.0f, 0.0f, 0.5f, HIGH, ORDER,
			0);
		fallback.finishPass();
		assertEquals(HighFrequencyBands.COUNT, fallback.taps(0.0,
			List.of(new com.example.cinema.client.media.audio.acoustics.room
				.AcousticMaterial("test", 0.1, 0.2, 0.8, 0.1, 0.1, 0.1)),
			20.0, 50.0, 101.325).get(0).bands().length);
	}

	@Test
	void equalEnergySpeakersInSameBinKeepTheirOwnDelays() {
		RtLateFieldBins bins = new RtLateFieldBins();
		// Same channel, same 10 ms delay bin, same direction bin: two physical
		// speakers with equal power must both survive the top-K vote.
		assertTrue(bins.add(CHANNEL, 0.020, 1.0f, 0.0f, 0.0f, 0.5f, HIGH,
			ORDER, MATERIAL, 1.0, null, 0, 0.020, 4.0));
		assertTrue(bins.add(CHANNEL, 0.029, 1.0f, 0.0f, 0.0f, 0.5f, HIGH,
			ORDER, MATERIAL, 1.0, null, 1, 0.029, 5.0));
		bins.finishPass();
		List<RtLateFieldBins.BinTap> taps = bins.taps(0.0);
		assertEquals(2, taps.size(),
			"both speakers must publish their own late tap");
		RtLateFieldBins.BinTap first = null;
		RtLateFieldBins.BinTap second = null;
		for (RtLateFieldBins.BinTap tap : taps) {
			if (tap.speaker() == 0) {
				first = tap;
			} else if (tap.speaker() == 1) {
				second = tap;
			}
		}
		assertTrue(first != null && second != null,
			"both physical speaker ids must be present");
		assertEquals(0.5, first.gain(), 1.0e-6);
		assertEquals(0.5, second.gain(), 1.0e-6);
		assertEquals(0.020, first.speakerDelaySeconds(), 1.0e-6);
		assertEquals(0.029, second.speakerDelaySeconds(), 1.0e-6);
	}

	@Test
	void binCapacityCoversTheLateBusWindow() {
		assertEquals(6, RtLateFieldBins.CHANNELS);
		assertEquals(256, RtLateFieldBins.DELAY_BINS);
		assertEquals(24, RtLateFieldBins.DIR_GRID);
		assertEquals(24 * 24, RtLateFieldBins.DIR_BINS);
		assertEquals(6 * 256 * 576, RtLateFieldBins.BIN_COUNT);
		assertEquals(2.56, RtLateFieldBins.MAX_DELAY_SECONDS, 1.0e-12);
		assertEquals(72, RtLateFieldBins.BIN_BYTES);
		assertEquals((long) RtLateFieldBins.BIN_COUNT
			* RtLateFieldBins.BIN_BYTES, RtLateFieldBins.BIN_MEMORY_BYTES);
		assertTrue(RtLateFieldBins.BIN_MEMORY_BYTES <= 64L * 1024 * 1024,
			"always-on bin arrays must stay under 64 MiB");
		assertTrue(RtLateFieldBins.BAND_MEMORY_BYTES <= 36L * 1024 * 1024,
			"the lazy eight-band accumulator must stay under 36 MiB");
		double grid32MiB = 6.0 * 256.0 * 1024.0 * RtLateFieldBins.BIN_BYTES
			/ (1024.0 * 1024.0);
		assertTrue(grid32MiB > 40.0,
			"the 32-cell grid must exceed the budget: " + grid32MiB);
		System.out.printf(Locale.ROOT,
			"[rt-bins] BIN_COUNT=%d (6 x %d x %d), BIN_BYTES=%d,"
				+ " memory=%.2f MiB, window=%.2f s; 32-grid=%.1f MiB%n",
			RtLateFieldBins.BIN_COUNT, RtLateFieldBins.DELAY_BINS,
			RtLateFieldBins.DIR_BINS, RtLateFieldBins.BIN_BYTES,
			RtLateFieldBins.BIN_MEMORY_BYTES / (1024.0 * 1024.0),
			RtLateFieldBins.MAX_DELAY_SECONDS, grid32MiB);

		// taps() must still publish the widened window, including a hit in the
		// last 10 ms bin, and must reject a delay well past it.
		RtLateFieldBins bins = new RtLateFieldBins();
		assertTrue(bins.accumulate(hit(2.55f, 0.0f, 0.0f, 1.0f, 0.5f), 2.55),
			"a 2.55 s tap must fit the widened window");
		bins.finishPass();
		List<RtLateFieldBins.BinTap> taps = bins.taps(0.0);
		assertEquals(1, taps.size());
		assertTrue(taps.get(0).gain() > 0.0);
		assertEquals(2.55, taps.get(0).delaySeconds(), 1.0e-6);
		assertFalse(new RtLateFieldBins().accumulate(
			hit(2.58f, 0.0f, 0.0f, 1.0f, 0.5f),
			RtLateFieldBins.MAX_DELAY_SECONDS + 0.02),
			"delays past the window must be rejected");
	}

	@Test
	void energyAddsIncoherentlyAndPassAverageIsRms() {
		CudaRayTracer.Hit loud = hit(0.023f, 1.0f, 0.0f, 0.0f, 0.5f);
		// Same octahedral cell as +x: the clamped +x edge cell, so both hits
		// must land in one bin (u = 0.95, v = 0.05 stays inside it for a 24
		// cell grid edge).
		CudaRayTracer.Hit soft = hit(0.027f, 0.9986185f, 0.0525588f, 0.0f,
			0.3f);

		RtLateFieldBins onePass = new RtLateFieldBins();
		assertTrue(onePass.accumulate(loud, loud.delaySeconds()));
		assertTrue(onePass.accumulate(soft, soft.delaySeconds()));
		onePass.finishPass();
		List<RtLateFieldBins.BinTap> single = onePass.taps(0.0);
		assertEquals(1, single.size(),
			"one delay/direction cell must merge into one tap");
		double expectedGain = Math.sqrt(0.5 * 0.5 + 0.3 * 0.3);
		assertEquals(expectedGain, single.get(0).gain(), 1.0e-6);
		assertEquals(0.34, onePass.meanEnergy(), 1.0e-6);
		double expectedDelay = (0.25 * loud.delaySeconds()
			+ 0.09 * soft.delaySeconds()) / 0.34;
		assertEquals(expectedDelay, single.get(0).delaySeconds(), 1.0e-6);
		float[] direction = single.get(0).direction();
		double length = Math.sqrt(direction[0] * direction[0]
			+ direction[1] * direction[1]
			+ direction[2] * direction[2]);
		assertEquals(1.0, length, 1.0e-6);
		assertTrue(direction[0] > 0.99f,
			"the louder hit must dominate the centroid x: " + direction[0]);
		assertTrue(direction[1] > 0.01f && direction[1] < 0.05f,
			"the centroid must lean towards the softer hit's y: "
				+ direction[1]);
		assertEquals(0.0f, direction[2], 1.0e-9f);
		assertEquals(CHANNEL, single.get(0).channel());
		assertEquals(MATERIAL, single.get(0).material());
		assertTrue(single.get(0).order() >= ORDER);

		// Repeating the same hits as a second pass must not raise the level:
		// the published gain is the RMS of the per-pass amplitudes.
		assertTrue(onePass.accumulate(loud, loud.delaySeconds()));
		assertTrue(onePass.accumulate(soft, soft.delaySeconds()));
		onePass.finishPass();
		List<RtLateFieldBins.BinTap> two = onePass.taps(0.0);
		assertEquals(1, two.size());
		assertEquals(expectedGain, two.get(0).gain(), 1.0e-6,
			"two identical passes must publish the same amplitude");
		assertEquals(0.34, onePass.meanEnergy(), 1.0e-6);
		double tapPower = 0.0;
		for (RtLateFieldBins.BinTap tap : two) {
			tapPower += tap.gain() * tap.gain();
		}
		assertEquals(onePass.meanEnergy(), tapPower, 1.0e-9);
	}

	@Test
	void separateDelayAndDirectionCellsStaySeparate() {
		RtLateFieldBins bins = new RtLateFieldBins();
		assertTrue(bins.accumulate(hit(0.02f, 1.0f, 0.0f, 0.0f, 0.5f), 0.02));
		assertTrue(bins.accumulate(hit(0.05f, 1.0f, 0.0f, 0.0f, 0.5f), 0.05));
		assertTrue(bins.accumulate(hit(0.02f, -1.0f, 0.0f, 0.0f, 0.5f), 0.02));
		bins.finishPass();
		assertEquals(3, bins.taps(0.0).size(),
			"delay and direction cells must not collapse together");
	}

	@Test
	void rejectsOutOfWindowAndSilentHits() {
		RtLateFieldBins bins = new RtLateFieldBins();
		assertFalse(bins.accumulate(hit(0.02f, 1.0f, 0.0f, 0.0f, 0.0f), 0.02),
			"a hit that reached no speaker is not binnable");
		assertFalse(bins.accumulate(hit(0.02f, 1.0f, 0.0f, 0.0f, 0.5f),
			RtLateFieldBins.MAX_DELAY_SECONDS + 0.001),
			"delays past the window must be dropped");
		assertFalse(bins.accumulate(new CudaRayTracer.Hit(0.02f, 1.0f, 0.0f,
			0.0f, 0.5f, -1, 0.5f, ORDER, HIGH, MATERIAL), 0.02),
			"channel -1 is not routable");
		bins.finishPass();
		assertTrue(bins.taps(0.0).isEmpty());
		assertEquals(0.0, bins.meanEnergy(), 0.0);
	}

	@Test
	void resetClearsBinsAndPasses() {
		RtLateFieldBins bins = new RtLateFieldBins();
		bins.accumulate(hit(0.02f, 1.0f, 0.0f, 0.0f, 0.5f), 0.02);
		bins.finishPass();
		assertEquals(1, bins.passes());
		bins.reset();
		assertEquals(0, bins.passes());
		assertTrue(bins.taps(0.0).isEmpty());
		assertEquals(0.0, bins.rawEnergy(), 0.0);
	}

	private static CudaRayTracer.Hit hit(float delay, float dx, float dy,
										 float dz, float gain) {
		return new CudaRayTracer.Hit(delay, dx, dy, dz, gain * gain, CHANNEL,
			gain, ORDER, HIGH, MATERIAL);
	}
}
