package com.example.cinema.client.media.audio.acoustics.truth;

import com.example.cinema.client.media.audio.AcousticScale;
import com.example.cinema.client.media.audio.acoustics.room.AcousticMaterial;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AcousticSceneAnalysisTest {
	private static final double EPS = 1.0e-9;

	@Test
	void derivesBoxBoundsDiagnosticsAndStableReflectionKey() {
		try {
			AcousticScale.setMetersPerBlock(
				AcousticScale.DEFAULT_METERS_PER_BLOCK);
			AcousticSceneTruth truth = SyntheticSceneTruth.airBox(5, 4, 3,
				Vec3.ZERO, new Vec3(2.5, 2.0, 1.5), 7L, 9L);
			AcousticSceneAnalysis analysis = truth.analysis();
			assertSame(analysis, truth.analysis());
			assertTrue(analysis.valid());
			assertEquals(0.0, analysis.min().x, EPS);
			assertEquals(0.0, analysis.max().x - 5.0, EPS);
			assertEquals(5.0, analysis.widthMeters(), EPS);
			assertEquals(4.0, analysis.heightMeters(), EPS);
			assertEquals(3.0, analysis.depthMeters(), EPS);
			assertEquals(Math.sqrt(50.0), analysis.diagonalMeters(), EPS);
			assertEquals("5.00 x 4.00 x 3.00 m", analysis.sizeLabel());
			assertEquals(60.0, analysis.volumeMeters3(), EPS);
			assertEquals(2.0 * (20.0 + 15.0 + 12.0),
				analysis.surfaceAreaMeters2(), EPS);
			assertTrue(analysis.reflectionKey() != 0L);

			AcousticSceneAnalysis same = SyntheticSceneTruth.airBox(5, 4, 3,
				Vec3.ZERO, new Vec3(2.5, 2.0, 1.5), 7L, 9L).analysis();
			AcousticSceneAnalysis larger = SyntheticSceneTruth.airBox(6, 4, 3,
				Vec3.ZERO, new Vec3(2.5, 2.0, 1.5), 7L, 9L).analysis();
			assertEquals(analysis.reflectionKey(), same.reflectionKey());
			assertNotEquals(analysis.reflectionKey(), larger.reflectionKey());
		} finally {
			AcousticScale.setMetersPerBlock(
				AcousticScale.DEFAULT_METERS_PER_BLOCK);
		}
	}

	@Test
	void computesFitzroyRt60FromConnectedFill() {
		try {
			AcousticScale.setMetersPerBlock(
				AcousticScale.DEFAULT_METERS_PER_BLOCK);
			AcousticMaterial uniform = new AcousticMaterial("uniform-test",
				0.2, 0.2, 0.2, 0.0, 0.0, 0.0);
			AcousticSceneAnalysis analysis = SyntheticSceneTruth.shellBox(
				10, 6, 4, Vec3.ZERO, new Vec3(5.0, 3.0, 2.0), uniform,
				1L, 0L).analysis();
			assertTrue(analysis.valid());
			assertTrue(analysis.fillComplete());
			assertEquals(0.2, analysis.alphaLow(), EPS);
			assertEquals(0.2, analysis.alphaMid(), EPS);
			assertEquals(0.2, analysis.alphaHigh(), EPS);
			assertEquals(64.0, analysis.effectiveVolume(), EPS);
			assertEquals(112.0, analysis.effectiveSurfaceArea(), EPS);
			assertEquals(240.0, analysis.volumeMeters3(), EPS);
			assertEquals(248.0, analysis.surfaceAreaMeters2(), EPS);
			double expected = 0.161 * 64.0
				/ (112.0 * -Math.log(0.8));
			assertEquals(expected, analysis.rt60Low(), EPS);
			assertEquals(expected, analysis.rt60Mid(), EPS);
			assertEquals(expected, analysis.rt60High(), EPS);
		} finally {
			AcousticScale.setMetersPerBlock(
				AcousticScale.DEFAULT_METERS_PER_BLOCK);
		}
	}

	@Test
	void marksListenerOutsideGridInvalidWithSafeDefaults() {
		AcousticSceneAnalysis analysis = SyntheticSceneTruth.airBox(5, 4, 3,
			Vec3.ZERO, new Vec3(6.0, 2.0, 1.5), 1L, 0L).analysis();
		assertFalse(analysis.valid());
		assertEquals("listener outside scene truth grid",
			analysis.fallbackReason());
		assertEquals(1000.0, analysis.schroederHz(), EPS);
		assertEquals(0.0, analysis.fillCoverage(), EPS);
	}

	@Test
	void normalizesPerWallMaterialFractionsFromTruthSurfaces() {
		Map<Integer, Map<String, Double>> walls = new LinkedHashMap<>();
		Map<String, Double> mixed = new LinkedHashMap<>();
		mixed.put("concrete", 0.5);
		mixed.put("fabric", 0.5);
		walls.put(0, mixed);
		walls.put(1, Map.of("concrete", 1.0));
		AcousticSceneAnalysis analysis = SyntheticSceneTruth.shellBox(6, 4, 4,
			Vec3.ZERO, new Vec3(3.0, 2.0, 2.0), walls, 1L, 0L).analysis();
		assertTrue(analysis.valid());
		List<Map<String, Double>> fractions = analysis.planeWallFractions();
		assertEquals(6, fractions.size());
		assertEquals(0.5, fractions.get(0).get("concrete"), 1.0e-6);
		assertEquals(0.5, fractions.get(0).get("fabric"), 1.0e-6);
		assertEquals(1.0, fractions.get(1).get("concrete"), 1.0e-6);
		assertEquals(fractions, analysis.impedanceWallFractions());
	}
}
