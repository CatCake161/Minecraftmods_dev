package com.example.cinema.client.media.audio.m0;

import com.example.cinema.client.media.audio.acoustics.geometry.AcousticVoxelGrid;
import com.example.cinema.client.media.audio.acoustics.room.AcousticMaterial;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PffdtdModelBuilderTest {
	private static final double EPS = 1.0e-9;

	@Test
	void emptyCavityProducesSixInwardFacingQuads() {
		AcousticVoxelGrid grid = shellWithAirCentre();
		PffdtdModelBuilder.Built built = PffdtdModelBuilder.build(grid, 1.0,
			List.of(), List.of(new PffdtdModelBuilder.Point(1.0, 1.0, 1.0,
				"listener")));
		assertEquals(6, built.quads());
		assertEquals(8, built.vertices());
		assertEquals(List.of("stone"), built.materials());

		JsonObject mats = built.json().getAsJsonObject("mats_hash");
		JsonObject stone = mats.getAsJsonObject("stone");
		assertEquals(6 * 2, stone.getAsJsonArray("tris").size());
		assertEquals(8, stone.getAsJsonArray("pts").size());
		assertEquals(3, stone.getAsJsonArray("color").size());
		assertEquals(6 * 2, stone.getAsJsonArray("sides").size());
		for (JsonElement side : stone.getAsJsonArray("sides")) {
			assertEquals(2, side.getAsInt());
		}

		// Every triangle normal must point into the air cell at (1.5, 1.5, 1.5).
		JsonArray pts = stone.getAsJsonArray("pts");
		for (JsonElement element : stone.getAsJsonArray("tris")) {
			JsonArray tri = element.getAsJsonArray();
			double[] a = point(pts, tri.get(0).getAsInt());
			double[] b = point(pts, tri.get(1).getAsInt());
			double[] c = point(pts, tri.get(2).getAsInt());
			double[] normal = cross(sub(b, a), sub(c, a));
			double[] centroid = {
				(a[0] + b[0] + c[0]) / 3.0,
				(a[1] + b[1] + c[1]) / 3.0,
				(a[2] + b[2] + c[2]) / 3.0
			};
			double[] toAir = {1.5 - centroid[0], 1.5 - centroid[1],
				1.5 - centroid[2]};
			assertTrue(dot(normal, toAir) > 0.0,
				"triangle normal points away from the air cell");
		}
	}

	@Test
	void sourceAndReceiverUseMetres() {
		AcousticVoxelGrid grid = shellWithAirCentre();
		PffdtdModelBuilder.Built built = PffdtdModelBuilder.build(grid, 2.0,
			List.of(new PffdtdModelBuilder.Point(1.0, 1.0, 1.0, "FL")),
			List.of(new PffdtdModelBuilder.Point(1.0, 1.0, 1.0, "listener")));
		JsonObject source = built.json().getAsJsonArray("sources").get(0)
			.getAsJsonObject();
		assertEquals(2.0, source.getAsJsonArray("xyz").get(0).getAsDouble(), EPS);
		assertEquals(2.0, source.getAsJsonArray("xyz").get(1).getAsDouble(), EPS);
		assertEquals(2.0, source.getAsJsonArray("xyz").get(2).getAsDouble(), EPS);
		assertEquals("FL", source.get("name").getAsString());
		JsonObject points = built.json().getAsJsonObject("mats_hash")
			.getAsJsonObject("stone");
		for (JsonElement point : points.getAsJsonArray("pts")) {
			double x = point.getAsJsonArray().get(0).getAsDouble();
			double y = point.getAsJsonArray().get(1).getAsDouble();
			double z = point.getAsJsonArray().get(2).getAsDouble();
			assertTrue(x >= 2.0 && x <= 4.0);
			assertTrue(y >= 2.0 && y <= 4.0);
			assertTrue(z >= 2.0 && z <= 4.0);
		}
	}

	@Test
	void octaveExpansionMatchesDocumentedBands() {
		AcousticMaterial material = new AcousticMaterial("test",
			0.1, 0.2, 0.3, 0.0);
		double[] values = M0SceneExporter.absorption11(material);
		assertEquals(11, values.length);
		for (int i = 0; i < 5; i++) {
			assertEquals(0.1, values[i], EPS);
		}
		assertEquals(0.2, values[5], EPS);
		assertEquals(0.2, values[6], EPS);
		for (int i = 7; i < 11; i++) {
			assertEquals(0.3, values[i], EPS);
		}
	}

	@Test
	void modelPointsIncludeGridOrigin() {
		AcousticVoxelGrid grid = shellWithAirCentre(10.0f, 20.0f, 30.0f);
		PffdtdModelBuilder.Built built = PffdtdModelBuilder.build(grid, 1.0,
			List.of(), List.of(new PffdtdModelBuilder.Point(11.0, 21.0, 31.0,
				"listener")));
		JsonObject points = built.json().getAsJsonObject("mats_hash")
			.getAsJsonObject("stone");
		for (JsonElement point : points.getAsJsonArray("pts")) {
			double x = point.getAsJsonArray().get(0).getAsDouble();
			double y = point.getAsJsonArray().get(1).getAsDouble();
			double z = point.getAsJsonArray().get(2).getAsDouble();
			assertTrue(x >= 10.0 && x <= 12.0);
			assertTrue(y >= 20.0 && y <= 22.0);
			assertTrue(z >= 30.0 && z <= 32.0);
		}
	}

	@Test
	void isolatedCavityIsNotExported() {
		AcousticVoxelGrid grid = twoCavities();
		PffdtdModelBuilder.Built built = PffdtdModelBuilder.build(grid, 1.0,
			List.of(new PffdtdModelBuilder.Point(1.5, 1.5, 1.5, "FL")),
			List.of(new PffdtdModelBuilder.Point(1.5, 1.5, 1.5, "listener")));
		assertEquals(1, built.roomAirCells());
		assertEquals(6, built.quads(),
			"only the listener-connected cavity should be exported");
	}

	/** 5x3x5 solid block with two isolated one-cell air pockets. */
	private static AcousticVoxelGrid twoCavities() {
		int sizeX = 5;
		int sizeY = 3;
		int sizeZ = 5;
		int cells = sizeX * sizeY * sizeZ;
		byte[] solid = new byte[cells];
		float[] reflect = new float[cells];
		float[] scatter = new float[cells];
		float[] high = new float[cells];
		int[] material = new int[cells];
		java.util.Arrays.fill(solid, (byte) 1);
		java.util.Arrays.fill(reflect, 0.9f);
		java.util.Arrays.fill(scatter, 0.1f);
		java.util.Arrays.fill(high, 0.09f);
		java.util.Arrays.fill(material, 0);
		for (int[] air : new int[][]{{1, 1, 1}, {3, 1, 3}}) {
			int index = (air[2] * sizeY + air[1]) * sizeX + air[0];
			solid[index] = 0;
			reflect[index] = 0.0f;
			scatter[index] = 0.0f;
			high[index] = 0.0f;
			material[index] = -1;
		}
		AcousticMaterial stone = new AcousticMaterial("stone",
			0.015, 0.05, 0.09, 0.04, 0.10, 0.16);
		return AcousticVoxelGrid.of(solid, reflect, scatter, high, material,
			List.of(stone), sizeX, sizeY, sizeZ, 0.0f, 0.0f, 0.0f);
	}

	/** 3x3x3 block shell with one air cell in the middle. */
	private static AcousticVoxelGrid shellWithAirCentre() {
		return shellWithAirCentre(0.0f, 0.0f, 0.0f);
	}

	private static AcousticVoxelGrid shellWithAirCentre(float originX,
													  float originY,
													  float originZ) {
		int size = 3;
		int cells = size * size * size;
		byte[] solid = new byte[cells];
		float[] reflect = new float[cells];
		float[] scatter = new float[cells];
		float[] high = new float[cells];
		int[] material = new int[cells];
		java.util.Arrays.fill(material, -1);
		AcousticMaterial stone = new AcousticMaterial("stone",
			0.015, 0.05, 0.09, 0.04, 0.10, 0.16);
		for (int z = 0; z < size; z++) {
			for (int y = 0; y < size; y++) {
				for (int x = 0; x < size; x++) {
					if (x == 1 && y == 1 && z == 1) {
						continue;
					}
					int index = (z * size + y) * size + x;
					solid[index] = 1;
					reflect[index] = 0.9f;
					scatter[index] = 0.1f;
					high[index] = 0.09f;
					material[index] = 0;
				}
			}
		}
		return AcousticVoxelGrid.of(solid, reflect, scatter, high, material,
			List.of(stone), size, size, size, originX, originY, originZ);
	}

	private static double[] point(JsonArray pts, int index) {
		JsonArray point = pts.get(index).getAsJsonArray();
		return new double[]{point.get(0).getAsDouble(),
			point.get(1).getAsDouble(), point.get(2).getAsDouble()};
	}

	private static double[] sub(double[] a, double[] b) {
		return new double[]{a[0] - b[0], a[1] - b[1], a[2] - b[2]};
	}

	private static double[] cross(double[] a, double[] b) {
		return new double[]{
			a[1] * b[2] - a[2] * b[1],
			a[2] * b[0] - a[0] * b[2],
			a[0] * b[1] - a[1] * b[0]
		};
	}

	private static double dot(double[] a, double[] b) {
		return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
	}
}
