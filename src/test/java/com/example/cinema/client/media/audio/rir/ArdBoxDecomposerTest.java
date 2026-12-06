package com.example.cinema.client.media.audio.rir;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ArdBoxDecomposerTest {
	@Test
	void lShapeCoverIsCompleteAndHasOnePartialInterface() {
		int nx = 6;
		int ny = 4;
		int nz = 4;
		boolean[] air = new boolean[nx * ny * nz];
		for (int z = 0; z < nz; z++) {
			for (int y = 0; y < ny; y++) {
				for (int x = 0; x < nx; x++) {
					air[index(x, y, z, nx, ny)] = x <= 3
						|| (x >= 4 && y <= 1);
				}
			}
		}
		ArdBoxPlan plan = ArdBoxDecomposer.decompose(air, nx, ny, nz,
			10, 20, 30, 4, 0.75, 2);

		assertNotNull(plan);
		assertEquals(2, plan.boxCount());
		assertEquals(1, plan.interfaceCount());
		assertEquals(0.1875, plan.dxMeters(), 1.0e-12);
		assertEquals(4, plan.boxes().get(0).blocksX());
		assertEquals(2, plan.boxes().get(1).blocksX());
		ArdBoxPlan.Interface face = plan.interfaces().get(0);
		assertEquals(ArdBoxPlan.Axis.X, face.axis());
		assertEquals(20, face.r0());
		assertEquals(21, face.r1());
		assertEquals(30, face.s0());
		assertEquals(33, face.s1());
	}

	@Test
	void tooThinBoxIsRejected() {
		int nx = 4;
		int ny = 1;
		int nz = 2;
		boolean[] air = new boolean[nx * ny * nz];
		java.util.Arrays.fill(air, true);

		assertNull(ArdBoxDecomposer.decompose(air, nx, ny, nz,
			0, 0, 0, 4, 0.75, 2));
	}

	@Test
	void solverGridUsesSharedSubCells() {
		boolean[] air = new boolean[4 * 4 * 4];
		java.util.Arrays.fill(air, true);
		ArdBoxPlan plan = ArdBoxDecomposer.decompose(air, 4, 4, 4,
			8, 8, 8, 4, 0.75, 2);

		assertNotNull(plan);
		assertEquals(1, plan.boxCount());
		assertEquals(16, plan.boxes().get(0).blocksX() * plan.subCells());
		assertEquals(0.1875, plan.dxMeters(), 1.0e-12);
		assertEquals(0, plan.boxAt(10, 10, 10));
		assertEquals(-1, plan.boxAt(7, 10, 10));
		assertTrue(plan.boxes().get(0).walls().isEmpty());
	}

	private static int index(int x, int y, int z, int nx, int ny) {
		return (z * ny + y) * nx + x;
	}
}
