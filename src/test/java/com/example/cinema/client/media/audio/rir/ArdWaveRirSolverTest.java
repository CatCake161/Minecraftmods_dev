package com.example.cinema.client.media.audio.rir;

import com.example.cinema.client.media.audio.AcousticScale;
import com.example.cinema.client.media.audio.acoustics.room.AcousticMaterials;
import com.example.cinema.client.media.audio.acoustics.room.AcousticRoom;
import com.example.cinema.client.media.audio.acoustics.room.AcousticSurface;
import com.example.cinema.client.media.audio.acoustics.room.AxisAbsorption;
import com.example.cinema.client.media.audio.acoustics.scene.AcousticListener;
import com.example.cinema.client.media.audio.acoustics.scene.RoomAcousticSnapshot;
import com.example.cinema.client.media.audio.dsp.ArdCudaSolver;
import com.example.cinema.client.media.audio.dsp.Biquad;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ArdWaveRirSolverTest {
	@Test
	void solvesFiniteDecayingRir() {
		AcousticScale.setMetersPerBlock(1.0);
		try {
			AcousticRoom room = new AcousticRoom(true, "", Vec3.ZERO,
				new Vec3(6.0, 3.0, 4.0), 72.0, 108.0,
				0.1, 0.2, 0.3, 0.8, 0.4, 0.3,
				AxisAbsorption.EMPTY, AxisAbsorption.EMPTY,
				AxisAbsorption.EMPTY, List.of(), null);
			RoomAcousticSnapshot scene = new RoomAcousticSnapshot(1L, 0L,
				room, new AcousticListener(new Vec3(4.0, 1.9, 2.6),
				new Vec3(0.0, 0.0, -1.0), new Vec3(0.0, 1.0, 0.0)),
				List.of());
			RirRequest request = new RirRequest(null, scene, 500.0, 0.2,
				8_000, 7L, 9L, new RirOptions(RirOptions.ENGINE_ARD, 0,
				false));
			SpatialRir rir = new ArdWaveRirSolver(
				new Vec3(2.0, 1.1, 0.8)).solve(request);

			assertEquals(8_000, rir.sampleRate());
			assertEquals(1, rir.channels());
			assertEquals(1_600, rir.frames());
			assertEquals(7L, rir.roomVersion());
			assertEquals(9L, rir.speakerVersion());
			float[] samples = rir.samples()[0];
			int peak = 0;
			double early = 0.0;
			double late = 0.0;
			for (int n = 0; n < samples.length; n++) {
				assertTrue(Float.isFinite(samples[n]),
					"non-finite sample at " + n);
				if (Math.abs(samples[n]) > Math.abs(samples[peak])) {
					peak = n;
				}
				double t = n / 8_000.0;
				if (t < 0.05) {
					early += samples[n] * (double) samples[n];
				} else if (t >= 0.15) {
					late += samples[n] * (double) samples[n];
				}
			}
			double peakMs = peak / 8.0;
			int arrival = 0;
			double threshold = 0.1 * Math.abs(samples[peak]);
			while (arrival < samples.length
				&& Math.abs(samples[arrival]) < threshold) {
				arrival++;
			}
			double arrivalMs = arrival / 8.0;
			assertTrue(arrivalMs > 2.0 && arrivalMs < 20.0,
				"first arrival should be near the direct time, got "
					+ arrivalMs + " ms (peak " + peakMs + " ms)");
			assertTrue(late < early,
				"tail should be below the early field");
		} finally {
			AcousticScale.setMetersPerBlock(AcousticScale.DEFAULT_METERS_PER_BLOCK);
		}
	}

	@Test
	void solveAllRendersOneRirPerSource() {
		AcousticScale.setMetersPerBlock(1.0);
		try {
			AcousticRoom room = new AcousticRoom(true, "", Vec3.ZERO,
				new Vec3(6.0, 3.0, 4.0), 72.0, 108.0,
				0.1, 0.2, 0.3, 0.8, 0.4, 0.3,
				AxisAbsorption.EMPTY, AxisAbsorption.EMPTY,
				AxisAbsorption.EMPTY, List.of(), null);
			RoomAcousticSnapshot scene = new RoomAcousticSnapshot(1L, 0L,
				room, new AcousticListener(new Vec3(4.0, 1.9, 2.6),
				new Vec3(0.0, 0.0, -1.0), new Vec3(0.0, 1.0, 0.0)),
				List.of());
			RirRequest request = new RirRequest(null, scene, 500.0, 0.1,
				8_000, 1L, 1L, new RirOptions(RirOptions.ENGINE_ARD, 0,
				false));
			List<SpatialRir> rirs = new ArdWaveRirSolver(
				new Vec3(2.0, 1.1, 0.8)).solveAll(request,
				List.of(new Vec3(2.0, 1.1, 0.8),
					new Vec3(4.5, 1.2, 1.0)));
			assertEquals(2, rirs.size());
			for (SpatialRir rir : rirs) {
				assertEquals(800, rir.frames());
				float[] samples = rir.samples()[0];
				for (float value : samples) {
					assertTrue(Float.isFinite(value));
				}
			}
		} finally {
			AcousticScale.setMetersPerBlock(
				AcousticScale.DEFAULT_METERS_PER_BLOCK);
		}
	}

	@Test
	void productionScaleGpu() {
		org.junit.jupiter.api.Assumptions.assumeTrue(
			ArdCudaSolver.available(), "CUDA ARD unavailable");
		AcousticScale.setMetersPerBlock(0.75);
		try {
			AcousticRoom room = new AcousticRoom(true, "", Vec3.ZERO,
				new Vec3(16.0, 7.0, 9.0), 1008.0, 400.0,
				0.1, 0.2, 0.3, 0.85, 0.4, 0.3,
				AxisAbsorption.EMPTY, AxisAbsorption.EMPTY,
				AxisAbsorption.EMPTY, List.of(), null);
			RoomAcousticSnapshot scene = new RoomAcousticSnapshot(1L, 0L,
				room, new AcousticListener(new Vec3(8.5, 2.4, 4.5),
				new Vec3(0.0, 0.0, -1.0), new Vec3(0.0, 1.0, 0.0)),
				List.of());
			RirRequest request = new RirRequest(null, scene,
				ArdWaveRirSolver.DEFAULT_FC_HZ, 5.0,
				48_000, 1L, 1L, new RirOptions(RirOptions.ENGINE_ARD, 0,
				false));
			SpatialRir rir = new ArdWaveRirSolver(
				new Vec3(15.1, 2.3, 0.72)).solve(request);
			assertEquals(240_000, rir.frames());
			float[] samples = rir.samples()[0];
			for (float value : samples) {
				assertTrue(Float.isFinite(value));
			}
		} finally {
			AcousticScale.setMetersPerBlock(
				AcousticScale.DEFAULT_METERS_PER_BLOCK);
		}
	}

	@Test
	void inMemorySetPreparesLowPath() {
		float[] samples = new float[2_000];
		samples[100] = 1.0f;
		SpatialRir one = new SpatialRir(48_000, 1,
			new float[][]{samples}, 0.0, 2_000 / 48_000.0, 0L, 0L, "test");
		SpatialRir two = new SpatialRir(48_000, 1,
			new float[][]{samples.clone()}, 0.0, 2_000 / 48_000.0,
			0L, 0L, "test");
		LowRirSet set = LowRirSet.of(List.of(one, two));
		assertEquals(48_000, set.sampleRate());
		assertEquals(2_000, set.frames());
		assertEquals(100, set.firstArrivalFrame());
		LowFrequencyPath path = new LowFrequencyPath(2, 48_000, 128, 5.0);
		assertTrue(path.prepare(set) != null);
		assertTrue(path.preparedFrames() > 0);
	}

	@Test
	void solvesWithPerSurfaceImpedance() {
		AcousticScale.setMetersPerBlock(1.0);
		try {
			List<AcousticSurface> surfaces = new ArrayList<>(6);
			surfaces.add(impedanceSurface(AcousticSurface.Axis.X, 0.0, 1.0,
				6.0, 4.0));
			surfaces.add(impedanceSurface(AcousticSurface.Axis.X, 6.0, -1.0,
				3.0, 4.0));
			surfaces.add(impedanceSurface(AcousticSurface.Axis.Y, 0.0, 1.0,
				6.0, 4.0));
			surfaces.add(impedanceSurface(AcousticSurface.Axis.Y, 3.0, -1.0,
				6.0, 4.0));
			surfaces.add(impedanceSurface(AcousticSurface.Axis.Z, 0.0, 1.0,
				6.0, 3.0));
			surfaces.add(impedanceSurface(AcousticSurface.Axis.Z, 4.0, -1.0,
				6.0, 3.0));
			AcousticRoom room = new AcousticRoom(true, "", Vec3.ZERO,
				new Vec3(6.0, 3.0, 4.0), 72.0, 108.0,
				0.1, 0.2, 0.3, 0.425, 0.4, 0.3,
				AxisAbsorption.EMPTY, AxisAbsorption.EMPTY,
				AxisAbsorption.EMPTY, List.copyOf(surfaces), null);
			RoomAcousticSnapshot scene = new RoomAcousticSnapshot(1L, 0L,
				room, new AcousticListener(new Vec3(4.0, 1.9, 2.6),
				new Vec3(0.0, 0.0, -1.0), new Vec3(0.0, 1.0, 0.0)),
				List.of());
			RirRequest request = new RirRequest(null, scene, 500.0, 0.2,
				8_000, 1L, 1L, new RirOptions(RirOptions.ENGINE_ARD, 0,
				false));
			SpatialRir rir = new ArdWaveRirSolver(
				new Vec3(2.0, 1.1, 0.8)).solve(request);
			assertEquals(1_600, rir.frames());
			for (float value : rir.samples()[0]) {
				assertTrue(Float.isFinite(value));
			}
		} finally {
			AcousticScale.setMetersPerBlock(
				AcousticScale.DEFAULT_METERS_PER_BLOCK);
		}
	}

	private static AcousticSurface impedanceSurface(
			AcousticSurface.Axis axis, double coordinate, double normal,
			double u, double v) {
		return new AcousticSurface(axis, coordinate, normal, 0.0, u, 0.0, v,
			AcousticMaterials.get("concrete"), 1,
			Map.of("concrete", 1.0));
	}


	@Test
	void h5ImpedanceExtendsLowFrequencyDecay() throws Exception {
		Path wallFile = Path.of("run", "cinema-m0", "ard",
			"wall-impedance.json");
		Assumptions.assumeTrue(Files.isRegularFile(wallFile),
			"no wall-impedance.json");
		JsonObject root = JsonParser.parseString(
			Files.readString(wallFile)).getAsJsonObject();
		Map<String, Map<String, Double>> walls = new LinkedHashMap<>();
		for (Map.Entry<String, JsonElement> entry
			: root.getAsJsonObject("walls").entrySet()) {
			Map<String, Double> fractions = new LinkedHashMap<>();
			for (Map.Entry<String, JsonElement> material
				: entry.getValue().getAsJsonObject().entrySet()) {
				fractions.put(material.getKey(),
					material.getValue().getAsDouble());
			}
			walls.put(entry.getKey(), Map.copyOf(fractions));
		}
		AcousticScale.setMetersPerBlock(1.0);
		try {
			float[] impedance = renderArd(impedanceRoom(walls));
			float[] uniform = renderArd(impedanceRoom(Map.of()));
			double impedanceT30 = t30At250(impedance, 4_000);
			double uniformT30 = t30At250(uniform, 4_000);
			System.out.printf(java.util.Locale.ROOT,
				"[ard-h5] T30 250 Hz: impedance=%.3f s uniform=%.3f s%n",
				impedanceT30, uniformT30);
			assertTrue(impedanceT30 > uniformT30 * 1.2,
				"H5 impedance should extend the 250 Hz decay: "
					+ impedanceT30 + " vs " + uniformT30);
		} finally {
			AcousticScale.setMetersPerBlock(
				AcousticScale.DEFAULT_METERS_PER_BLOCK);
		}
	}

	private static AcousticRoom impedanceRoom(
		Map<String, Map<String, Double>> walls) {
		List<AcousticSurface> surfaces = new ArrayList<>(6);
		if (!walls.isEmpty()) {
			surfaces.add(impedanceSurface(AcousticSurface.Axis.X, 0.0, 1.0,
				5.25, 6.75, walls.get("-x")));
			surfaces.add(impedanceSurface(AcousticSurface.Axis.X, 12.0, -1.0,
				5.25, 6.75, walls.get("+x")));
			surfaces.add(impedanceSurface(AcousticSurface.Axis.Y, 0.0, 1.0,
				12.0, 6.75, walls.get("-y")));
			surfaces.add(impedanceSurface(AcousticSurface.Axis.Y, 5.25, -1.0,
				12.0, 6.75, walls.get("+y")));
			surfaces.add(impedanceSurface(AcousticSurface.Axis.Z, 0.0, 1.0,
				12.0, 5.25, walls.get("-z")));
			surfaces.add(impedanceSurface(AcousticSurface.Axis.Z, 6.75, -1.0,
				12.0, 5.25, walls.get("+z")));
		}
		return new AcousticRoom(true, "", Vec3.ZERO,
			new Vec3(12.0, 5.25, 6.75), 12.0 * 5.25 * 6.75,
			2.0 * (12.0 * 5.25 + 12.0 * 6.75 + 5.25 * 6.75),
			0.0, 0.0, 0.0, 0.425, 0.4, 0.3,
			AxisAbsorption.EMPTY, AxisAbsorption.EMPTY,
			AxisAbsorption.EMPTY, List.copyOf(surfaces), null);
	}

	private static AcousticSurface impedanceSurface(
			AcousticSurface.Axis axis, double coordinate, double normal,
			double u, double v, Map<String, Double> fractions) {
		return new AcousticSurface(axis, coordinate, normal, 0.0, u, 0.0, v,
			AcousticMaterials.get("concrete"), 1,
			fractions == null ? Map.of() : fractions);
	}

	private static float[] renderArd(AcousticRoom room) {
		RoomAcousticSnapshot scene = new RoomAcousticSnapshot(1L, 0L,
			room, new AcousticListener(new Vec3(6.375, 1.8, 3.375),
			new Vec3(0.0, 0.0, -1.0), new Vec3(0.0, 1.0, 0.0)),
			List.of());
		RirRequest request = new RirRequest(null, scene, 250.0, 3.0,
			4_000, 1L, 1L, new RirOptions(RirOptions.ENGINE_ARD, 0, false));
		return new ArdWaveRirSolver(new Vec3(11.3325, 1.7325, 0.54375))
			.solve(request).samples()[0];
	}

	private static double t30At250(float[] samples, int sampleRate) {
		Biquad band = Biquad.bandPass(250.0, 1.0, sampleRate);
		double[] filtered = new double[samples.length];
		double x1 = 0.0;
		double x2 = 0.0;
		double y1 = 0.0;
		double y2 = 0.0;
		for (int n = 0; n < samples.length; n++) {
			double x = samples[n];
			double y = band.b0() * x + band.b1() * x1 + band.b2() * x2
				- band.a1() * y1 - band.a2() * y2;
			filtered[n] = y;
			x2 = x1;
			x1 = x;
			y2 = y1;
			y1 = y;
		}
		double[] energy = new double[samples.length];
		double sum = 0.0;
		for (int n = samples.length - 1; n >= 0; n--) {
			sum += filtered[n] * filtered[n];
			energy[n] = sum;
		}
		double max = energy[0];
		if (!(max > 0.0)) {
			return 0.0;
		}
		int at5 = -1;
		int at35 = -1;
		for (int n = 0; n < energy.length; n++) {
			double db = 10.0 * Math.log10(energy[n] / max);
			if (at5 < 0 && db <= -5.0) {
				at5 = n;
			}
			if (at5 >= 0 && db <= -35.0) {
				at35 = n;
				break;
			}
		}
		if (at5 < 0 || at35 < 0) {
			return 0.0;
		}
		return 2.0 * (at35 - at5) / sampleRate;
	}

}
