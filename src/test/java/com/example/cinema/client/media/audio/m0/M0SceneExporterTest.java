package com.example.cinema.client.media.audio.m0;

import com.example.cinema.client.media.audio.acoustics.geometry.AcousticVoxelGrid;
import com.example.cinema.client.media.audio.acoustics.room.AcousticMaterial;
import org.junit.jupiter.api.Test;

import java.io.DataInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class M0SceneExporterTest {
	@Test
	void screenCellsBecomeAirForM0() {
		int sizeX = 3;
		int sizeY = 1;
		int sizeZ = 3;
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
		AcousticMaterial stone = new AcousticMaterial("stone",
			0.015, 0.05, 0.09, 0.04, 0.10, 0.16);
		AcousticMaterial screen = new AcousticMaterial("screen",
			0.05, 0.10, 0.15, 0.06, 0.10, 0.14);
		int screenIndex = (0 * sizeY + 0) * sizeX + 1;
		material[screenIndex] = 1;
		for (int[] air : new int[][]{{0, 0, 0}, {2, 0, 0}}) {
			int index = (air[2] * sizeY + air[1]) * sizeX + air[0];
			solid[index] = 0;
			reflect[index] = 0.0f;
			scatter[index] = 0.0f;
			high[index] = 0.0f;
			material[index] = -1;
		}
		AcousticVoxelGrid grid = AcousticVoxelGrid.of(solid, reflect, scatter,
			high, material, List.of(stone, screen), sizeX, sizeY, sizeZ,
			0.0f, 0.0f, 0.0f);
		assertEquals(1, M0SceneExporter.screenCellCount(grid));
		AcousticVoxelGrid opened = M0SceneExporter.openScreens(grid);
		assertEquals(0, opened.solid[screenIndex]);
		assertEquals(-1, opened.materialId[screenIndex]);
		PffdtdModelBuilder.Built built = PffdtdModelBuilder.build(opened, 1.0,
			List.of(new PffdtdModelBuilder.Point(2.5, 0.5, 0.5, "FC")),
			List.of(new PffdtdModelBuilder.Point(0.5, 0.5, 0.5, "listener")));
		assertEquals(3, built.roomAirCells(),
			"screen should connect the front cavity to the room");
	}

	@Test
	void voxelFileRoundTripsHeaderNamesAndIds() throws IOException {
		AcousticVoxelGrid grid = shellWithAirCentre();
		Path file = Files.createTempFile("cinema-m0-", ".bin");
		try {
			M0SceneExporter.writeVoxels(file, grid, 1.5);
			try (DataInputStream in = new DataInputStream(
				Files.newInputStream(file))) {
				byte[] magic = new byte[4];
				in.readFully(magic);
				assertEquals("CM0V", new String(magic, StandardCharsets.US_ASCII));
				assertEquals(1, in.readInt());
				assertEquals(3, in.readInt());
				assertEquals(3, in.readInt());
				assertEquals(3, in.readInt());
				assertEquals(0, in.readInt());
				assertEquals(0, in.readInt());
				assertEquals(0, in.readInt());
				assertEquals(1.5, in.readFloat(), 1.0e-6);
				assertEquals(1, in.readInt());
				int length = in.readShort();
				byte[] name = new byte[length];
				in.readFully(name);
				assertEquals("stone", new String(name, StandardCharsets.UTF_8));
				for (int index = 0; index < 27; index++) {
					int id = in.readShort();
					assertEquals(index == 13 ? -1 : 0, id,
						"unexpected material id at cell " + index);
				}
				assertEquals(-1, in.read());
			}
		} finally {
			Files.deleteIfExists(file);
		}
	}

	/** 3x3x3 block shell with one air cell in the middle. */
	private static AcousticVoxelGrid shellWithAirCentre() {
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
			List.of(stone), size, size, size, 0.0f, 0.0f, 0.0f);
	}
}
