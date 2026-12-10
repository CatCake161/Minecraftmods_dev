package com.example.cinema.client.media.audio.acoustics.geometry;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EdgeDiffractionSolverTest {
	private static final int SIZE_X = 18;
	private static final int SIZE_Y = 10;
	private static final int SIZE_Z = 10;

	@Test
	void blockedDirectPathFindsDoorwayEdge() {
		AcousticVoxelGrid grid = doorwayRoom();
		EdgeDiffractionSolver.Path path = EdgeDiffractionSolver.solve(grid,
			2.5, 4.5, 2.5, 15.5, 4.5, 7.5, 1.0, 343.0);
		assertNotNull(path, "a blocked doorway must produce a diffraction path");
		assertTrue(path.pathMeters() > path.directMeters(),
			"diffraction path must be longer than the blocked direct path");
		assertEquals(13.928, path.directMeters(), 0.02,
			"distance must be reported in metres, not blocks");
		assertTrue(path.excessMeters() > 0.0);
		assertTrue(path.attenuationDb() >= 4.0,
			"Maekawa attenuation at the shadow boundary is at least 3");
		double norm = Math.sqrt(path.dirX() * path.dirX()
			+ path.dirY() * path.dirY() + path.dirZ() * path.dirZ());
		assertTrue(Math.abs(norm - 1.0) < 1.0e-5,
			"direction must be a unit vector: " + norm);
	}

	@Test
	void clearDirectPathHasNoDiffractionTap() {
		AcousticVoxelGrid grid = doorwayRoom();
		assertNull(EdgeDiffractionSolver.solve(grid,
			2.5, 4.5, 2.5, 4.5, 4.5, 2.5, 1.0, 343.0),
			"a clear segment must not add a diffraction tap");
	}

	@Test
	void pathLengthsScaleWithMetersPerBlock() {
		AcousticVoxelGrid grid = doorwayRoom();
		EdgeDiffractionSolver.Path blocks = EdgeDiffractionSolver.solve(grid,
			2.5, 4.5, 2.5, 15.5, 4.5, 7.5, 1.0, 343.0);
		EdgeDiffractionSolver.Path scaled = EdgeDiffractionSolver.solve(grid,
			2.5, 4.5, 2.5, 15.5, 4.5, 7.5, 0.75, 343.0);
		assertNotNull(blocks);
		assertNotNull(scaled);
		assertEquals(blocks.directMeters() * 0.75, scaled.directMeters(),
			1.0e-9);
		assertEquals(blocks.pathMeters() * 0.75, scaled.pathMeters(), 1.0e-9);
		assertEquals(blocks.excessMeters() * 0.75, scaled.excessMeters(),
			1.0e-9);
	}

	private static AcousticVoxelGrid doorwayRoom() {
		int cells = SIZE_X * SIZE_Y * SIZE_Z;
		byte[] solid = new byte[cells];
		float[] reflect = new float[cells];
		float[] scatter = new float[cells];
		float[] high = new float[cells];
		int[] material = new int[cells];
		for (int y = 0; y < SIZE_Y; y++) {
			for (int z = 0; z < SIZE_Z; z++) {
				// Wall at x = 8 with a doorway at z = 2..3.
				if (z >= 2 && z <= 3) {
					continue;
				}
				set(solid, reflect, scatter, high, material, 8, y, z);
			}
		}
		return AcousticVoxelGrid.of(solid, reflect, scatter, high, material,
			List.of(), SIZE_X, SIZE_Y, SIZE_Z, 0.0f, 0.0f, 0.0f);
	}

	private static void set(byte[] solid, float[] reflect, float[] scatter,
							float[] high, int[] material,
							int x, int y, int z) {
		int index = (z * SIZE_Y + y) * SIZE_X + x;
		solid[index] = 1;
		reflect[index] = 0.8f;
		scatter[index] = 0.2f;
		high[index] = 0.5f;
		material[index] = 0;
	}
}
