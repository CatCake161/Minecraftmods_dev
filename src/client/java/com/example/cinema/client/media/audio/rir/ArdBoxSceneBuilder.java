package com.example.cinema.client.media.audio.rir;

import com.example.cinema.client.media.audio.AcousticScale;
import com.example.cinema.client.media.audio.acoustics.room.AcousticMaterials;
import com.example.cinema.client.media.audio.acoustics.truth.AcousticSceneAnalysis;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds an {@link ArdBoxPlan} from the current client world and the detected
 * acoustic room. The plan covers only air reachable from the listener and
 * samples each box outer face from the block materials.
 */
public final class ArdBoxSceneBuilder {
	private static final double SOUND_SPEED = 343.0;

	private ArdBoxSceneBuilder() {
	}

	/** Returns {@code null} when the room/air mask cannot be decomposed. */
	public static ArdBoxPlan build(Level level, AcousticSceneAnalysis room, Vec3 listener,
								   double solverFcHz) {
		if (level == null || room == null || !room.valid() || listener == null) {
			return null;
		}
		Vec3 min = room.acousticMin();
		Vec3 max = room.acousticMax();
		int minX = (int) Math.floor(min.x + 1.0e-6);
		int minY = (int) Math.floor(min.y + 1.0e-6);
		int minZ = (int) Math.floor(min.z + 1.0e-6);
		int maxX = (int) Math.ceil(max.x - 1.0e-6) - 1;
		int maxY = (int) Math.ceil(max.y - 1.0e-6) - 1;
		int maxZ = (int) Math.ceil(max.z - 1.0e-6) - 1;
		if (maxX < minX || maxY < minY || maxZ < minZ) {
			return null;
		}
		int nx = maxX - minX + 1;
		int ny = maxY - minY + 1;
		int nz = maxZ - minZ + 1;
		boolean[] air = new boolean[nx * ny * nz];
		BlockPos listenerCell = BlockPos.containing(listener);
		int startX = clamp(listenerCell.getX(), minX, maxX);
		int startY = clamp(listenerCell.getY(), minY, maxY);
		int startZ = clamp(listenerCell.getZ(), minZ, maxZ);
		if (!passable(level, new BlockPos(startX, startY, startZ))) {
			return null;
		}
		ArrayDeque<int[]> queue = new ArrayDeque<>();
		queue.add(new int[]{startX, startY, startZ});
		air[index(startX - minX, startY - minY, startZ - minZ, nx, ny)] = true;
		int[] dx = {1, -1, 0, 0, 0, 0};
		int[] dy = {0, 0, 1, -1, 0, 0};
		int[] dz = {0, 0, 0, 0, 1, -1};
		while (!queue.isEmpty()) {
			int[] cell = queue.poll();
			for (int i = 0; i < 6; i++) {
				int x = cell[0] + dx[i];
				int y = cell[1] + dy[i];
				int z = cell[2] + dz[i];
				if (x < minX || x > maxX || y < minY || y > maxY
					|| z < minZ || z > maxZ) {
					continue;
				}
				int local = index(x - minX, y - minY, z - minZ, nx, ny);
				if (air[local] || !passable(level, new BlockPos(x, y, z))) {
					continue;
				}
				air[local] = true;
				queue.add(new int[]{x, y, z});
			}
		}
		double blockMeters = AcousticScale.metersPerBlock();
		double targetDx = SOUND_SPEED
			/ (Math.max(20.0, solverFcHz) * ArdWaveRirSolver.PPW);
		int subCells = Math.max(1, Math.min(16,
			(int) Math.round(blockMeters / targetDx)));
		int minBoxBlocks = Math.max(1, (int) Math.ceil(6.0 / subCells));
		ArdBoxPlan plan = ArdBoxDecomposer.decompose(air, nx, ny, nz,
			minX, minY, minZ, subCells, blockMeters, minBoxBlocks);
		if (plan == null) {
			return null;
		}
		List<ArdBoxPlan.Box> boxes = new ArrayList<>(plan.boxCount());
		for (ArdBoxPlan.Box box : plan.boxes()) {
			boxes.add(box.withWalls(sampleWalls(level, plan, box)));
		}
		return new ArdBoxPlan(plan.originX(), plan.originY(), plan.originZ(),
			plan.subCells(), plan.blockMeters(), boxes, plan.interfaces());
	}

	private static List<Map<String, Double>> sampleWalls(Level level,
														  ArdBoxPlan plan,
														  ArdBoxPlan.Box box) {
		List<Map<String, Double>> walls = new ArrayList<>(6);
		walls.add(face(level, plan, box, 0, -1));
		walls.add(face(level, plan, box, 0, 1));
		walls.add(face(level, plan, box, 1, -1));
		walls.add(face(level, plan, box, 1, 1));
		walls.add(face(level, plan, box, 2, -1));
		walls.add(face(level, plan, box, 2, 1));
		return walls;
	}

	private static Map<String, Double> face(Level level, ArdBoxPlan plan,
											ArdBoxPlan.Box box, int axis,
											int side) {
		Map<String, Integer> counts = new LinkedHashMap<>();
		int total = 0;
		int u = (axis + 1) % 3;
		int v = (axis + 2) % 3;
		int[] lo = {box.x0(), box.y0(), box.z0()};
		int[] hi = {box.x1(), box.y1(), box.z1()};
		int plane = side < 0 ? lo[axis] - 1 : hi[axis] + 1;
		for (int iu = lo[u]; iu <= hi[u]; iu++) {
			for (int iv = lo[v]; iv <= hi[v]; iv++) {
				total++;
				int[] cell = {0, 0, 0};
				cell[axis] = plane;
				cell[u] = iu;
				cell[v] = iv;
				if (plan.boxAt(cell[0], cell[1], cell[2]) >= 0) {
					continue;
				}
				BlockPos pos = new BlockPos(cell[0], cell[1], cell[2]);
				BlockState state = level.getBlockState(pos);
				if (passable(level, pos)) {
					continue;
				}
				String name = AcousticMaterials.forState(state).name();
				counts.merge(name, 1, Integer::sum);
			}
		}
		if (counts.isEmpty() || total <= 0) {
			return Map.of();
		}
		Map<String, Double> fractions = new LinkedHashMap<>();
		for (Map.Entry<String, Integer> entry : counts.entrySet()) {
			fractions.put(entry.getKey(), entry.getValue() / (double) total);
		}
		return Map.copyOf(fractions);
	}

	private static boolean passable(Level level, BlockPos pos) {
		if (!level.isLoaded(pos)) {
			return false;
		}
		BlockState state = level.getBlockState(pos);
		if (AcousticMaterials.isIgnoredObstacle(state)) {
			return true;
		}
		if (!state.getFluidState().isEmpty()) {
			return false;
		}
		return state.getCollisionShape(level, pos).isEmpty();
	}

	private static int index(int x, int y, int z, int nx, int ny) {
		return (z * ny + y) * nx + x;
	}

	private static int clamp(int value, int min, int max) {
		return Math.max(min, Math.min(max, value));
	}
}
