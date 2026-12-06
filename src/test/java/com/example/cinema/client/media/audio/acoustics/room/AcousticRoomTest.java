package com.example.cinema.client.media.audio.acoustics.room;

import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AcousticRoomTest {
	private static final AcousticMaterial UNIFORM =
		new AcousticMaterial("uniform", 0.2, 0.2, 0.2, 0.0);
	private static final AcousticMaterial ABSORBENT =
		new AcousticMaterial("absorbent", 0.7, 0.62, 0.5, 0.0);
	private static final AcousticMaterial HARD =
		new AcousticMaterial("hard", 0.05, 0.05, 0.05, 0.0);
	private static final AcousticMaterial DEAD =
		new AcousticMaterial("dead", 0.0, 0.0, 0.0, 0.0);

	@Test
	void uniformAbsorptionFitzroyMatchesEyring() {
		AcousticRoom room = AcousticRoom.box(Vec3.ZERO, new Vec3(10.0, 6.0, 4.0),
			boxSurfaces(10.0, 6.0, 4.0, UNIFORM), true, "");

		double volume = 10.0 * 6.0 * 4.0;
		double area = 2.0 * (10.0 * 6.0 + 10.0 * 4.0 + 6.0 * 4.0);
		double eyring = 0.161 * volume / (-area * Math.log(1.0 - 0.2));

		assertEquals(eyring, room.rt60Low(), 1.0e-9);
		assertEquals(eyring, room.rt60Mid(), 1.0e-9);
		assertEquals(eyring, room.rt60High(), 1.0e-9);
	}

	@Test
	void nonUniformAbsorptionUsesPerAxisFitzroyTimes() {
		AcousticRoom room = AcousticRoom.box(Vec3.ZERO, new Vec3(10.0, 6.0, 4.0),
			nonUniformSurfaces(), true, "");

		double volume = 10.0 * 6.0 * 4.0;
		double total = 2.0 * (10.0 * 6.0 + 10.0 * 4.0 + 6.0 * 4.0);
		double areaX = 2.0 * 6.0 * 4.0;
		double areaY = 2.0 * 10.0 * 4.0;
		double areaZ = 2.0 * 10.0 * 6.0;
		double expected = 0.161 * volume / (total * total)
			* (areaX / -Math.log(1.0 - ABSORBENT.mid())
			+ areaY / -Math.log(1.0 - HARD.mid())
			+ areaZ / -Math.log(1.0 - HARD.mid()));
		double average = (areaX * ABSORBENT.mid()
			+ (areaY + areaZ) * HARD.mid()) / total;
		double eyring = 0.161 * volume / (-total * Math.log(1.0 - average));

		assertEquals(expected, room.rt60Mid(), 1.0e-9);
		assertTrue(room.rt60Mid() > eyring);
	}

	@Test
	void perfectlyReflectiveAxisPairGivesInfiniteRt60() {
		AcousticRoom room = AcousticRoom.box(Vec3.ZERO, new Vec3(10.0, 6.0, 4.0),
			List.of(
				surface(AcousticSurface.Axis.X, 0.0, 1.0, 0.0, 4.0, 0.0, 6.0, DEAD),
				surface(AcousticSurface.Axis.X, 10.0, -1.0, 0.0, 4.0, 0.0, 6.0, DEAD),
				surface(AcousticSurface.Axis.Y, 0.0, 1.0, 0.0, 10.0, 0.0, 4.0, HARD),
				surface(AcousticSurface.Axis.Y, 6.0, -1.0, 0.0, 10.0, 0.0, 4.0, HARD),
				surface(AcousticSurface.Axis.Z, 0.0, 1.0, 0.0, 10.0, 0.0, 6.0, HARD),
				surface(AcousticSurface.Axis.Z, 4.0, -1.0, 0.0, 10.0, 0.0, 6.0, HARD)),
			true, "");

		assertTrue(Double.isInfinite(room.rt60Mid()));
	}

	@Test
	void completeFillProvidesPerAxisAbsorption() {
		AxisAbsorption xAxis = new AxisAbsorption(8.0, 0.6, 0.4, 0.3);
		AxisAbsorption yAxis = new AxisAbsorption(8.0, 0.2, 0.2, 0.2);
		AxisAbsorption zAxis = new AxisAbsorption(8.0, 0.1, 0.1, 0.1);
		RoomFill fill = new RoomFill(8.0, 24.0, 0.0, 0.3, 0.2333333333333333,
			0.2, xAxis, yAxis, zAxis, 8, true, 0, Vec3.ZERO,
			new Vec3(2.0, 2.0, 2.0), 1L, List.of());
		AcousticRoom room = AcousticRoom.box(Vec3.ZERO, new Vec3(4.0, 3.0, 6.0),
			boxSurfaces(4.0, 3.0, 6.0, UNIFORM), true, "", fill);

		double expected = 0.161 * 8.0 / (24.0 * 24.0)
			* (8.0 / -Math.log(1.0 - 0.4)
			+ 8.0 / -Math.log(1.0 - 0.2)
			+ 8.0 / -Math.log(1.0 - 0.1));

		assertEquals(expected, room.rt60Mid(), 1.0e-9);
		assertSame(xAxis, room.xAxis());
		assertSame(yAxis, room.yAxis());
		assertSame(zAxis, room.zAxis());
	}

	@Test
	void reflectionKeyIsStableForTheSameGeometryAndChangesWithBounds() {
		AcousticRoom first = AcousticRoom.box(Vec3.ZERO, new Vec3(10.0, 6.0, 4.0),
			boxSurfaces(10.0, 6.0, 4.0, UNIFORM), true, "");
		AcousticRoom second = AcousticRoom.box(Vec3.ZERO, new Vec3(10.0, 6.0, 4.0),
			boxSurfaces(10.0, 6.0, 4.0, UNIFORM), true, "");
		AcousticRoom larger = AcousticRoom.box(Vec3.ZERO, new Vec3(11.0, 6.0, 4.0),
			boxSurfaces(11.0, 6.0, 4.0, UNIFORM), true, "");

		assertEquals(first.reflectionKey(), second.reflectionKey());
		assertNotEquals(first.reflectionKey(), larger.reflectionKey());
	}

	@Test
	void schroederFrequencyFollowsMidRt60AndEffectiveVolume() {
		AcousticRoom room = AcousticRoom.box(Vec3.ZERO, new Vec3(5.0, 4.0, 3.0),
			List.of(), true, "");

		double expected = 2_000.0 * Math.sqrt(room.rt60Mid() / room.effectiveVolume());
		expected = Math.max(AcousticRoom.MIN_SCHROEDER_HZ,
			Math.min(AcousticRoom.MAX_SCHROEDER_HZ, expected));
		assertEquals(expected, room.schroederHz(), 1.0e-9);
	}

	@Test
	void invalidRt60FallsBackTo1000Hz() {
		AcousticRoom room = new AcousticRoom(true, "", Vec3.ZERO,
			new Vec3(1.0, 1.0, 1.0), 1.0, 6.0, 0.0, 0.0, 0.0,
			Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY,
			Double.POSITIVE_INFINITY, AxisAbsorption.EMPTY, AxisAbsorption.EMPTY,
			AxisAbsorption.EMPTY, List.of(), null);

		assertEquals(AcousticRoom.DEFAULT_SCHROEDER_HZ, room.schroederHz(),
			1.0e-9);
	}

	@Test
	void reflectionKeyChangesWhenFillCompletenessChanges() {
		RoomFill complete = new RoomFill(24.0, 40.0, 0.0, 0.1, 0.1, 0.1,
			AxisAbsorption.EMPTY, AxisAbsorption.EMPTY, AxisAbsorption.EMPTY,
			24, true, 0, Vec3.ZERO, new Vec3(4.0, 3.0, 6.0), 1L, List.of());
		RoomFill incomplete = new RoomFill(24.0, 40.0, 0.0, 0.1, 0.1, 0.1,
			AxisAbsorption.EMPTY, AxisAbsorption.EMPTY, AxisAbsorption.EMPTY,
			24, false, 0, Vec3.ZERO, new Vec3(4.0, 3.0, 6.0), 1L, List.of());
		AcousticRoom a = AcousticRoom.box(Vec3.ZERO,
			new Vec3(4.0, 3.0, 6.0), boxSurfaces(4.0, 3.0, 6.0, UNIFORM),
			true, "", complete);
		AcousticRoom b = AcousticRoom.box(Vec3.ZERO,
			new Vec3(4.0, 3.0, 6.0), boxSurfaces(4.0, 3.0, 6.0, UNIFORM),
			true, "", incomplete);

		assertNotEquals(a.reflectionKey(), b.reflectionKey());
	}

	@Test
	void reflectionSurfacesPreferFillPatchesAndFallBackToBoxPlanes() {
		AcousticSurface patch = new AcousticSurface(AcousticSurface.Axis.X, 4.0,
			-1.0, 0.0, 2.0, 0.0, 2.0,
			new AcousticMaterial("patch", 0.1, 0.2, 0.3, 0.0), 4);
		RoomFill fill = new RoomFill(8.0, 24.0, 0.0, 0.1, 0.2, 0.3,
			AxisAbsorption.EMPTY, AxisAbsorption.EMPTY, AxisAbsorption.EMPTY,
			8, true, 0, Vec3.ZERO, new Vec3(2.0, 2.0, 2.0), 1L, List.of(patch));
		AcousticSurface boxPlane = new AcousticSurface(AcousticSurface.Axis.Z, 6.0,
			-1.0, 0.0, 4.0, 0.0, 4.0,
			new AcousticMaterial("box", 0.2, 0.3, 0.4, 0.0), 16);

		AcousticRoom withFill = AcousticRoom.box(Vec3.ZERO,
			new Vec3(4.0, 3.0, 6.0), List.of(boxPlane), true, "", fill);
		AcousticRoom withoutFill = AcousticRoom.box(Vec3.ZERO,
			new Vec3(4.0, 3.0, 6.0), List.of(boxPlane), true, "");

		assertEquals(1, withFill.reflectionSurfaces().size());
		assertSame(patch, withFill.reflectionSurfaces().get(0));
		assertEquals(1, withoutFill.reflectionSurfaces().size());
		assertSame(boxPlane, withoutFill.reflectionSurfaces().get(0));
	}

	@Test
	void completeFillExtendsAcousticBounds() {
		RoomFill complete = new RoomFill(80.0, 100.0, 0.0, 0.1, 0.1, 0.1,
			AxisAbsorption.EMPTY, AxisAbsorption.EMPTY, AxisAbsorption.EMPTY,
			80, true, 0, Vec3.ZERO, new Vec3(4.0, 5.0, 6.0), 1L, List.of());
		AcousticRoom room = AcousticRoom.box(Vec3.ZERO,
			new Vec3(4.0, 3.0, 6.0), boxSurfaces(4.0, 3.0, 6.0, UNIFORM),
			true, "", complete);
		assertEquals(4.0, room.acousticMax().x - room.acousticMin().x, 1.0e-9);
		assertEquals(5.0, room.acousticMax().y - room.acousticMin().y, 1.0e-9);
		assertEquals(6.0, room.acousticMax().z - room.acousticMin().z, 1.0e-9);

		RoomFill incomplete = new RoomFill(80.0, 100.0, 0.0, 0.1, 0.1, 0.1,
			AxisAbsorption.EMPTY, AxisAbsorption.EMPTY, AxisAbsorption.EMPTY,
			80, false, 0, Vec3.ZERO, new Vec3(4.0, 5.0, 6.0), 1L, List.of());
		AcousticRoom fallback = AcousticRoom.box(Vec3.ZERO,
			new Vec3(4.0, 3.0, 6.0), boxSurfaces(4.0, 3.0, 6.0, UNIFORM),
			true, "", incomplete);
		assertEquals(3.0, fallback.acousticMax().y - fallback.acousticMin().y,
			1.0e-9);
	}

	@Test
	void fillThatIsNarrowerThanThePlanesDoesNotShrinkTheAcousticBox() {
		RoomFill inset = new RoomFill(4.0, 20.0, 0.0, 0.1, 0.1, 0.1,
			AxisAbsorption.EMPTY, AxisAbsorption.EMPTY, AxisAbsorption.EMPTY,
			4, true, 0, new Vec3(1.0, 0.0, 1.0),
			new Vec3(3.0, 2.0, 5.0), 1L, List.of());
		AcousticRoom room = AcousticRoom.box(Vec3.ZERO,
			new Vec3(4.0, 3.0, 6.0), boxSurfaces(4.0, 3.0, 6.0, UNIFORM),
			true, "", inset);

		assertEquals(0.0, room.acousticMin().x, 1.0e-9);
		assertEquals(4.0, room.acousticMax().x, 1.0e-9);
		assertEquals(3.0, room.acousticMax().y, 1.0e-9);
		assertEquals(0.0, room.acousticMin().z, 1.0e-9);
		assertEquals(6.0, room.acousticMax().z, 1.0e-9);
	}

	@Test
	void fillWallFractionsOnlyReplaceExtendedAxes() {
		Map<String, Double> planeX = Map.of("plane-x", 1.0);
		Map<String, Double> planeY = Map.of("plane-y", 1.0);
		Map<String, Double> planeZ = Map.of("plane-z", 1.0);
		Map<String, Double> fillX = Map.of("fill-x", 1.0);
		Map<String, Double> fillY = Map.of("fill-y", 1.0);
		Map<String, Double> fillZ = Map.of("fill-z", 1.0);
		RoomFill fill = new RoomFill(80.0, 100.0, 0.0, 0.1, 0.1, 0.1,
			AxisAbsorption.EMPTY, AxisAbsorption.EMPTY, AxisAbsorption.EMPTY,
			80, true, 0, Vec3.ZERO, new Vec3(4.0, 5.0, 6.0), 1L, List.of(),
			List.of(fillX, fillX, fillY, fillY, fillZ, fillZ));
		AcousticRoom room = AcousticRoom.box(Vec3.ZERO,
			new Vec3(4.0, 3.0, 6.0),
			boxSurfaces(4.0, 3.0, 6.0, UNIFORM, planeX, planeY, planeZ),
			true, "", fill);

		List<Map<String, Double>> walls = room.impedanceWallFractions();
		assertEquals(planeX, walls.get(0));
		assertEquals(planeX, walls.get(1));
		assertEquals(fillY, walls.get(2));
		assertEquals(fillY, walls.get(3));
		assertEquals(planeZ, walls.get(4));
		assertEquals(planeZ, walls.get(5));
	}

	@Test
	void fillWallFractionsAreUsedWhenThePlaneSampleIsMissing() {
		Map<String, Double> fillX = Map.of("fill-x", 1.0);
		Map<String, Double> fillY = Map.of("fill-y", 1.0);
		Map<String, Double> fillZ = Map.of("fill-z", 1.0);
		RoomFill fill = new RoomFill(24.0, 52.0, 0.0, 0.1, 0.1, 0.1,
			AxisAbsorption.EMPTY, AxisAbsorption.EMPTY, AxisAbsorption.EMPTY,
			24, true, 0, Vec3.ZERO, new Vec3(4.0, 3.0, 6.0), 1L, List.of(),
			List.of(fillX, fillX, fillY, fillY, fillZ, fillZ));
		AcousticRoom room = AcousticRoom.box(Vec3.ZERO,
			new Vec3(4.0, 3.0, 6.0), boxSurfaces(4.0, 3.0, 6.0, UNIFORM),
			true, "", fill);

		List<Map<String, Double>> walls = room.impedanceWallFractions();
		assertEquals(fillX, walls.get(0));
		assertEquals(fillY, walls.get(2));
		assertEquals(fillZ, walls.get(4));
	}

	private static List<AcousticSurface> boxSurfaces(double dx, double dy, double dz,
													 AcousticMaterial material) {
		return boxSurfaces(dx, dy, dz, material, Map.of(), Map.of(), Map.of());
	}

	private static List<AcousticSurface> boxSurfaces(double dx, double dy, double dz,
													 AcousticMaterial material,
													 Map<String, Double> x,
													 Map<String, Double> y,
													 Map<String, Double> z) {
		return List.of(
			surface(AcousticSurface.Axis.X, 0.0, 1.0, 0.0, dz, 0.0, dy, material, x),
			surface(AcousticSurface.Axis.X, dx, -1.0, 0.0, dz, 0.0, dy, material, x),
			surface(AcousticSurface.Axis.Y, 0.0, 1.0, 0.0, dx, 0.0, dz, material, y),
			surface(AcousticSurface.Axis.Y, dy, -1.0, 0.0, dx, 0.0, dz, material, y),
			surface(AcousticSurface.Axis.Z, 0.0, 1.0, 0.0, dx, 0.0, dy, material, z),
			surface(AcousticSurface.Axis.Z, dz, -1.0, 0.0, dx, 0.0, dy, material, z));
	}

	private static List<AcousticSurface> nonUniformSurfaces() {
		return List.of(
			surface(AcousticSurface.Axis.X, 0.0, 1.0, 0.0, 4.0, 0.0, 6.0,
				ABSORBENT),
			surface(AcousticSurface.Axis.X, 10.0, -1.0, 0.0, 4.0, 0.0, 6.0,
				ABSORBENT),
			surface(AcousticSurface.Axis.Y, 0.0, 1.0, 0.0, 10.0, 0.0, 4.0, HARD),
			surface(AcousticSurface.Axis.Y, 6.0, -1.0, 0.0, 10.0, 0.0, 4.0, HARD),
			surface(AcousticSurface.Axis.Z, 0.0, 1.0, 0.0, 10.0, 0.0, 6.0, HARD),
			surface(AcousticSurface.Axis.Z, 4.0, -1.0, 0.0, 10.0, 0.0, 6.0, HARD));
	}

	private static AcousticSurface surface(AcousticSurface.Axis axis,
										   double coordinate, double normal,
										   double minU, double maxU,
										   double minV, double maxV,
										   AcousticMaterial material) {
		return surface(axis, coordinate, normal, minU, maxU, minV, maxV,
			material, Map.of());
	}

	private static AcousticSurface surface(AcousticSurface.Axis axis,
										   double coordinate, double normal,
										   double minU, double maxU,
										   double minV, double maxV,
										   AcousticMaterial material,
										   Map<String, Double> fractions) {
		return new AcousticSurface(axis, coordinate, normal, minU, maxU, minV, maxV,
			material, 1, fractions);
	}

}
