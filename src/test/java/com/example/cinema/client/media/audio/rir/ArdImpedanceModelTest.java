package com.example.cinema.client.media.audio.rir;

import com.example.cinema.client.media.audio.acoustics.truth.AcousticSceneAnalysis;
import com.example.cinema.client.media.audio.acoustics.truth.SyntheticSceneTruth;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Cross-checks the Java H5 impedance port against the Python wall_impedance
 * reference on the 2026-12-05 room. Expected values were generated with the
 * same 11-branch DEF tables and wall fractions.
 */
class ArdImpedanceModelTest {
	private static final double EPS = 1.0e-9;

	@Test
	void matchesPythonWallImpedanceReference() {
		ArdImpedanceModel.WallModel model = ArdImpedanceModel.forBox(
			orderedWalls(), 12.0, 5.25, 6.75);
		assertNotNull(model, "impedance model should load");
		check(model, 8_063.535334609456, 1, 0, 0,
			1.460789263190, -1.268229533718);
		check(model, 436_889.617660810240, 2, 3, 1,
			2.469834074454, -2.279991469160);
		check(model, 3_108_302.914184365422, 10, 5, 7,
			4.182691845912, -6.029745570735);
	}

	private static void check(ArdImpedanceModel.WallModel model, double w2,
							  int kx, int ky, int kz, double sigma,
							  double dOmega) {
		ArdImpedanceModel.Damping damping = model.damping(w2, kx, ky, kz);
		assertEquals(sigma, damping.sigma(),
			EPS * Math.max(1.0, Math.abs(sigma)), "sigma");
		assertEquals(dOmega, damping.dOmega(),
			EPS * Math.max(1.0, Math.abs(dOmega)), "dOmega");
	}

	private static List<Map<String, Double>> orderedWalls() {
		return List.of(fractions("-x"), fractions("+x"), fractions("-y"),
			fractions("+y"), fractions("-z"), fractions("+z"));
	}

	private static Map<String, Double> fractions(String label) {
		Map<String, Double> map = new LinkedHashMap<>();
		switch (label) {
			case "-x" -> {
				map.put("concrete", 0.6031746031746031);
				map.put("fabric", 0.3968253968253968);
			}
			case "+x" -> {
				map.put("fabric", 0.15873015873015872);
				map.put("screen", 0.5555555555555556);
				map.put("concrete", 0.2857142857142857);
			}
			case "-y" -> {
				map.put("fabric", 0.5625);
				map.put("concrete", 0.4375);
			}
			case "+y" -> {
				map.put("glass", 0.038834951456310676);
				map.put("concrete", 0.8737864077669902);
				map.put("fabric", 0.08737864077669903);
			}
			case "-z" -> {
				map.put("wood", 0.03571428571428571);
				map.put("concrete", 0.8571428571428571);
				map.put("fabric", 0.10714285714285714);
			}
			case "+z" -> {
				map.put("concrete", 0.875);
				map.put("wood", 0.017857142857142856);
				map.put("fabric", 0.10714285714285714);
			}
			default -> throw new IllegalArgumentException(label);
		}
		return Map.copyOf(map);
	}

	@Test
	void usesCanonicalTruthWallFractions() {
		Map<Integer, Map<String, Double>> walls = new LinkedHashMap<>();
		walls.put(0, fractions("-x"));
		walls.put(1, fractions("+x"));
		walls.put(2, fractions("-y"));
		walls.put(3, fractions("+y"));
		walls.put(4, fractions("-z"));
		walls.put(5, fractions("+z"));
		AcousticSceneAnalysis analysis = SyntheticSceneTruth.shellBox(12, 5, 7,
			Vec3.ZERO, new Vec3(6.0, 2.0, 3.0), walls, 1L, 0L).analysis();
		ArdImpedanceModel.WallModel model = ArdImpedanceModel.forRoom(analysis,
			12.0, 5.25, 6.75);
		ArdImpedanceModel.WallModel reference = ArdImpedanceModel.forBox(
			analysis.impedanceWallFractions(), 12.0, 5.25, 6.75);
		assertNotNull(model);
		assertNotNull(reference);
		double[][] probes = {
			{8_063.535334609456, 1, 0, 0},
			{436_889.617660810240, 2, 3, 1},
			{3_108_302.914184365422, 10, 5, 7}
		};
		for (double[] probe : probes) {
			ArdImpedanceModel.Damping expected = reference.damping(
				probe[0], (int) probe[1], (int) probe[2], (int) probe[3]);
			ArdImpedanceModel.Damping actual = model.damping(
				probe[0], (int) probe[1], (int) probe[2], (int) probe[3]);
			assertEquals(expected.sigma(), actual.sigma(), EPS, "sigma");
			assertEquals(expected.dOmega(), actual.dOmega(), EPS, "dOmega");
		}
	}

}
