package com.example.cinema.client.media.audio.acoustics.geometry;

import com.example.cinema.client.media.audio.acoustics.room.AcousticMaterials;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AcousticVoxelGridTest {
	@Test
	void connectedAirOnlySealsOtherRooms() {
		int nx = 5;
		int ny = 3;
		int nz = 3;
		byte[] solid = new byte[nx * ny * nz];
		float[] reflect = new float[solid.length];
		float[] scatter = new float[solid.length];
		float[] high = new float[solid.length];
		int[] material = new int[solid.length];
		for (int z = 0; z < nz; z++) {
			for (int y = 0; y < ny; y++) {
				solid[index(2, y, z, nx, ny)] = 1;
			}
		}
		AcousticVoxelGrid grid = AcousticVoxelGrid.of(solid, reflect,
			scatter, high, material, List.of(AcousticMaterials.defaultMaterial()),
			nx, ny, nz, 0.0f, 0.0f, 0.0f);

		AcousticVoxelGrid connected = grid.connectedAirOnly(0, 1, 1);

		assertEquals(0, connected.solid[index(0, 1, 1, nx, ny)]);
		assertEquals(0, connected.solid[index(1, 1, 1, nx, ny)]);
		assertEquals(1, connected.solid[index(3, 1, 1, nx, ny)]);
		assertEquals(1, connected.solid[index(4, 2, 2, nx, ny)]);
		assertEquals(0.0f, connected.reflect[index(3, 1, 1, nx, ny)]);
		assertEquals(0.0f, connected.scatter[index(3, 1, 1, nx, ny)]);
		// The source grid is immutable from the caller's point of view.
		assertEquals(0, grid.solid[index(3, 1, 1, nx, ny)]);
	}

	private static int index(int x, int y, int z, int nx, int ny) {
		return (z * ny + y) * nx + x;
	}
}
