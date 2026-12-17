package com.example.cinema.client.media.audio.acoustics.truth;

import com.example.cinema.block.entity.SpeakerRole;
import com.example.cinema.block.entity.SpeakerType;
import com.example.cinema.client.media.audio.acoustics.geometry.AcousticVoxelGrid;
import com.example.cinema.client.media.audio.acoustics.room.AcousticMaterial;
import com.example.cinema.client.media.audio.acoustics.scene.AcousticListener;
import com.example.cinema.client.media.audio.acoustics.scene.AcousticSpeaker;
import com.example.cinema.client.media.audio.speaker.SpeakerDataRegistry;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Characterization baseline for the canonical acoustic scene truth. These
 * tests freeze deterministic content, bounds, material accounting and the
 * legacy-compatible connected-air view before consumers are migrated.
 */
class AcousticSceneTruthContractTest {
	private static final AcousticMaterial STONE = new AcousticMaterial("stone",
		0.015, 0.05, 0.09, 0.04, 0.10, 0.16);
	private static final AcousticMaterial WOOD = new AcousticMaterial("wood",
		0.25, 0.13, 0.105, 0.06, 0.15, 0.24);
	private static final AcousticMaterial ALT_WOOD = new AcousticMaterial("wood-alt",
		0.30, 0.18, 0.12, 0.08, 0.20, 0.30);

	private static final int SIZE_X = 5;
	private static final int SIZE_Y = 4;
	private static final int SIZE_Z = 5;
	private static final double LISTENER_X = 1.5;
	private static final double LISTENER_Y = 1.5;
	private static final double LISTENER_Z = 2.5;

	@Test
	void fixtureFingerprintAndMaterialBaselineAreStable() {
		AcousticSceneTruth first = truth(fixtureGrid(), listener(LISTENER_X,
			LISTENER_Y, LISTENER_Z), List.of(speaker(3, 1, 2)), 11L, 2_000L);
		AcousticSceneTruth second = truth(fixtureGrid(), listener(LISTENER_X,
			LISTENER_Y, LISTENER_Z), List.of(speaker(3, 1, 2)), 11L, 2_000L);

		// version/gameTime are metadata, not scene content.
		AcousticSceneTruth laterVersion = truth(fixtureGrid(), listener(LISTENER_X,
			LISTENER_Y, LISTENER_Z), List.of(speaker(3, 1, 2)), 12L, 2_419L);

		assertEquals(first.fingerprint(), second.fingerprint());
		assertEquals(first.fingerprint(), laterVersion.fingerprint());
		assertEquals(64, first.fingerprint().length());
		assertEquals("498106bcefae7baf6b751f23e8461fa409caa7a68a3ce62af87ef167a9657a9f", first.fingerprint());
		assertEquals(Map.of("stone", 82, "wood", 6), first.materialHistogram());
		assertEquals(SIZE_X * SIZE_Y * SIZE_Z, first.airCells() + first.solidCells());
		assertEquals(12, first.airCells());
		assertEquals(88, first.solidCells());
		assertTrue(first.listenerInsideGrid());
	}

	@Test
	void fingerprintTracksGeometryMaterialListenerAndSpeakers() {
		AcousticSceneTruth base = truth(fixtureGrid(), listener(LISTENER_X,
			LISTENER_Y, LISTENER_Z), List.of(speaker(3, 1, 2)), 1L, 1L);

		AcousticSceneTruth movedListener = truth(fixtureGrid(),
			listener(1.0, LISTENER_Y, LISTENER_Z), List.of(speaker(3, 1, 2)),
			1L, 1L);
		AcousticSceneTruth movedSpeaker = truth(fixtureGrid(), listener(LISTENER_X,
			LISTENER_Y, LISTENER_Z), List.of(speaker(3, 1, 3)), 1L, 1L);
		AcousticSceneTruth changedMaterial = truth(
			gridWithMaterial(SIZE_X, SIZE_Y, SIZE_Z, STONE, ALT_WOOD),
			listener(LISTENER_X, LISTENER_Y, LISTENER_Z),
			List.of(speaker(3, 1, 2)), 1L, 1L);

		assertNotEquals(base.fingerprint(), movedListener.fingerprint());
		assertNotEquals(base.fingerprint(), movedSpeaker.fingerprint());
		assertNotEquals(base.fingerprint(), changedMaterial.fingerprint());
	}

	@Test
	void inputArraysCannotMutateTruth() {
		AcousticVoxelGrid source = fixtureGrid();
		AcousticSceneTruth truth = truth(source, listener(LISTENER_X, LISTENER_Y,
			LISTENER_Z), List.of(speaker(3, 1, 2)), 1L, 1L);
		String baseline = truth.fingerprint();
		Map<String, Integer> histogram = truth.materialHistogram();

		source.solid[0] = 0;
		source.materialId[0] = -1;

		assertEquals(baseline, truth.fingerprint());
		assertEquals(histogram, truth.materialHistogram());
	}

	@Test
	void connectedViewMatchesLegacyVoxelContract() {
		AcousticVoxelGrid source = fixtureGrid();
		AcousticSceneTruth truth = truth(source, listener(LISTENER_X, LISTENER_Y,
			LISTENER_Z), List.of(speaker(3, 1, 2)), 1L, 1L);
		AcousticVoxelGrid legacy = source.connectedAirOnly(1, 1, 2);

		assertEquals(legacy.solid.length, truth.connectedGrid().solid.length);
		for (int i = 0; i < legacy.solid.length; i++) {
			assertEquals(legacy.solid[i], truth.connectedGrid().solid[i]);
			assertEquals(Float.floatToIntBits(legacy.reflect[i]),
				Float.floatToIntBits(truth.connectedGrid().reflect[i]));
		}
		// The full partition splits the 12 air cells into two 6-cell rooms;
		// only the listener's left room stays air and the right room is sealed.
		assertEquals(12, truth.airCells());
		assertEquals(6, truth.connectedAirCells());
		assertEquals(truth.connectedAirCells(),
			legacy.solid.length - countSolid(truth.connectedGrid()));
		// Sealed cells are opaque absorbing cells, not mirrors.
		for (int i = 0; i < truth.connectedGrid().solid.length; i++) {
			if (truth.connectedGrid().solid[i] != 0
				&& truth.grid().solid[i] == 0) {
				assertEquals(0.0f, truth.connectedGrid().reflect[i]);
				assertEquals(-1, truth.connectedGrid().materialId[i]);
			}
		}
	}

	@Test
	void boundsAreDeterministicAndClampedToBuildHeight() {
		AcousticSpeaker speaker = speaker(10, 66, -4);
		int[] bounds = AcousticSceneTruthBuilder.boundsAround(
			listener(0.5, 65.5, 0.5).eye(), List.of(speaker), 2, -64, 320);

		assertEquals(List.of(-2, 63, -6, 12, 69, 2), toList(bounds));
		assertEquals(15L * 7L * 9L, AcousticSceneTruthBuilder.cellCount(bounds));

		int[] clamped = AcousticSceneTruthBuilder.boundsAround(
			new Vec3(0.5, -63.2, 0.5), List.of(), 2, -64, 320);
		assertEquals(-64, clamped[1]);
		assertEquals(-62, clamped[4]);

		int[] topClamped = AcousticSceneTruthBuilder.boundsAround(
			new Vec3(0.5, 319.2, 0.5), List.of(), 2, -64, 320);
		assertEquals(320, topClamped[4]);
	}

	@Test
	void rtFloatBoundsFollowCanonicalRuleAndIgnoreNonFiniteSpeakers() {
		float[][] speakers = {
			{10.2f, 66.1f, -3.8f},
			{Float.NaN, 0.0f, 0.0f},
			null,
			{3.0f, 64.9f, 4.2f}
		};
		int[] bounds = AcousticSceneTruthBuilder.boundsAround(
			listener(0.5, 65.5, 0.5).eye(), speakers, 2, -64, 320);

		// Listener floor (0,65,0); valid speaker floors (10,66,-4) and
		// (3,64,4); margin 2 on all sides.
		assertEquals(List.of(-2, 62, -6, 12, 68, 6), toList(bounds));
		assertEquals(15L * 7L * 13L, AcousticSceneTruthBuilder.cellCount(bounds));
	}

	@Test
	void oversizedBoundsAreRejected() {
		int[] huge = {0, 0, 0, 200, 200, 200};
		assertTrue(AcousticSceneTruthBuilder.cellCount(huge)
			> AcousticVoxelGrid.MAX_CELLS);
		assertFalse(AcousticSceneTruthBuilder.cellCount(
			new int[]{0, 0, 0, 0, 0, 0}) > AcousticVoxelGrid.MAX_CELLS);
	}

	private static List<Integer> toList(int[] values) {
		return java.util.Arrays.stream(values).boxed().toList();
	}

	private static int countSolid(AcousticVoxelGrid grid) {
		int count = 0;
		for (byte value : grid.solid) {
			if (value != 0) {
				count++;
			}
		}
		return count;
	}

	private static AcousticSceneTruth truth(AcousticVoxelGrid grid,
											AcousticListener listener,
											List<AcousticSpeaker> speakers,
											long version, long gameTime) {
		return AcousticSceneTruth.fromGrid(grid, listener, speakers, version,
			gameTime);
	}

	private static AcousticListener listener(double x, double y, double z) {
		return new AcousticListener(new Vec3(x, y, z), new Vec3(0.0, 0.0, 1.0),
			new Vec3(0.0, 1.0, 0.0));
	}

	private static AcousticSpeaker speaker(int x, int y, int z) {
		BlockPos pos = new BlockPos(x, y, z);
		return new AcousticSpeaker(pos, SpeakerRole.FL, SpeakerType.FLOORSTANDING,
			new Vec3(x + 0.5, y + 1.31, z + 0.5), new Vec3(0.0, 0.0, -1.0),
			0.0f, -2.0, "test-profile",
			new SpeakerDataRegistry.SpeakerSettings("test-profile", 30.0,
				18_000.0, 0.0));
	}

	private static AcousticVoxelGrid fixtureGrid() {
		return gridWithMaterial(SIZE_X, SIZE_Y, SIZE_Z, STONE, WOOD);
	}

	/**
	 * 5x4x5 box: outer shell stone, 3x2x3 interior air split by a full wood
	 * partition at x=2. Air = 18 - 6 = 12; left/right components = 6 each.
	 */
	private static AcousticVoxelGrid gridWithMaterial(int nx, int ny, int nz,
													  AcousticMaterial shell,
													  AcousticMaterial partition) {
		int cells = nx * ny * nz;
		byte[] solid = new byte[cells];
		float[] reflect = new float[cells];
		float[] scatter = new float[cells];
		float[] high = new float[cells];
		int[] materialId = new int[cells];
		java.util.Arrays.fill(materialId, -1);
		for (int z = 0; z < nz; z++) {
			for (int y = 0; y < ny; y++) {
				for (int x = 0; x < nx; x++) {
					boolean outer = x == 0 || x == nx - 1 || y == 0
						|| y == ny - 1 || z == 0 || z == nz - 1;
					boolean wall = x == 2 && y >= 1 && y <= 2
						&& z >= 1 && z <= 3;
					if (!outer && !wall) {
						continue;
					}
					int index = index(x, y, z, nx, ny);
					solid[index] = 1;
					int id = outer ? 0 : 1;
					AcousticMaterial material = outer ? shell : partition;
					materialId[index] = id;
					reflect[index] = (float) Math.sqrt(Math.max(0.0,
						1.0 - material.mid()));
					scatter[index] = (float) material.scatteringMid();
					high[index] = (float) material.high();
				}
			}
		}
		return AcousticVoxelGrid.of(solid, reflect, scatter, high,
			materialId, List.of(shell, partition), nx, ny, nz,
			0.0f, 0.0f, 0.0f);
	}

	private static int index(int x, int y, int z, int nx, int ny) {
		return (z * ny + y) * nx + x;
	}
}
