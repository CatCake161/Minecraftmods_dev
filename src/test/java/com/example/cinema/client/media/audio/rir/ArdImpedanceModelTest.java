package com.example.cinema.client.media.audio.rir;

import com.example.cinema.client.media.audio.acoustics.room.AcousticMaterials;
import com.example.cinema.client.media.audio.acoustics.room.AcousticRoom;
import com.example.cinema.client.media.audio.acoustics.room.AcousticSurface;
import com.example.cinema.client.media.audio.acoustics.room.AxisAbsorption;
import com.example.cinema.client.media.audio.acoustics.room.RoomFill;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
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
		AcousticRoom room = room();
		ArdImpedanceModel.WallModel model = ArdImpedanceModel.forRoom(room,
			12.0, 5.25, 6.75);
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

	private static AcousticRoom room() {
		List<AcousticSurface> surfaces = new ArrayList<>(6);
		surfaces.add(surface(AcousticSurface.Axis.X, 0.0, 1.0, "-x"));
		surfaces.add(surface(AcousticSurface.Axis.X, 12.0, -1.0, "+x"));
		surfaces.add(surface(AcousticSurface.Axis.Y, 0.0, 1.0, "-y"));
		surfaces.add(surface(AcousticSurface.Axis.Y, 5.25, -1.0, "+y"));
		surfaces.add(surface(AcousticSurface.Axis.Z, 0.0, 1.0, "-z"));
		surfaces.add(surface(AcousticSurface.Axis.Z, 6.75, -1.0, "+z"));
		return new AcousticRoom(true, "", Vec3.ZERO, new Vec3(12.0, 5.25, 6.75),
			12.0 * 5.25 * 6.75, 2.0 * (12.0 * 5.25 + 12.0 * 6.75
			+ 5.25 * 6.75), 0.0, 0.0, 0.0, 0.8, 0.4, 0.3,
			AxisAbsorption.EMPTY, AxisAbsorption.EMPTY,
			AxisAbsorption.EMPTY, List.copyOf(surfaces), null);
	}

	private static AcousticSurface surface(AcousticSurface.Axis axis,
										   double coordinate, double normal,
										   String label) {
		return new AcousticSurface(axis, coordinate, normal, 0.0, 12.0,
			0.0, 6.75, AcousticMaterials.defaultMaterial(), 1,
			fractions(label));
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
	void usesConnectedFillWallFractions() {
		List<Map<String, Double>> walls = List.of(
			fractions("-x"), fractions("+x"), fractions("-y"),
			fractions("+y"), fractions("-z"), fractions("+z"));
		RoomFill fill = new RoomFill(12.0 * 5.25 * 6.75,
			2.0 * (12.0 * 5.25 + 12.0 * 6.75 + 5.25 * 6.75), 0.0,
			0.0, 0.0, 0.0, AxisAbsorption.EMPTY, AxisAbsorption.EMPTY,
			AxisAbsorption.EMPTY, 1, true, 0, Vec3.ZERO,
			new Vec3(12.0, 5.25, 6.75), 1L, List.of(), walls);
		AcousticRoom room = new AcousticRoom(true, "", Vec3.ZERO,
			new Vec3(12.0, 5.25, 6.75), 12.0 * 5.25 * 6.75,
			2.0 * (12.0 * 5.25 + 12.0 * 6.75 + 5.25 * 6.75),
			0.0, 0.0, 0.0, 0.8, 0.4, 0.3,
			AxisAbsorption.EMPTY, AxisAbsorption.EMPTY,
			AxisAbsorption.EMPTY, List.of(), fill);
		ArdImpedanceModel.WallModel model = ArdImpedanceModel.forRoom(room,
			12.0, 5.25, 6.75);
		assertNotNull(model);
		check(model, 8_063.535334609456, 1, 0, 0,
			1.460789263190, -1.268229533718);
	}

}
