package com.example.cinema.client.media.audio.acoustics.room;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Bounded six-neighbour flood fill used to validate the ray box and measure the
 * connected air volume.
 *
 * <p>Only air cells whose centres lie inside the scan box are visited. A
 * solid neighbour contributes one block face of internal surface; the material
 * of each solid boundary face is also counted per wall for the ARD impedance
 * model. A passable neighbour outside the box is treated as an opening
 * (doorway or missing wall). Ignored devices such as speakers, seats, projectors and receivers are
 * traversed so they do not split the room. The fill stops at
 * {@link #MAX_CELLS}, the scan time budget, or an unloaded chunk and reports
 * {@code complete=false}; callers then keep the geometric box values.
 */
final class RoomFloodFill {
	static final int MAX_CELLS = 32 * 32 * 32;
	/** Keep a single scan under this budget so it cannot stall a frame. */
	private static final long MAX_SCAN_NANOS = 8_000_000L;
	private static final Direction[] DIRECTIONS = Direction.values();

	private RoomFloodFill() {
	}

	static RoomFill scan(Level level, Vec3 eye, Vec3 boxMin, Vec3 boxMax,
						 long gameTime) {
		int minX = Mth.floor(boxMin.x + 0.5);
		int minY = Mth.floor(boxMin.y + 0.5);
		int minZ = Mth.floor(boxMin.z + 0.5);
		int maxX = Mth.floor(boxMax.x - 0.5);
		int maxY = Mth.floor(boxMax.y - 0.5);
		int maxZ = Mth.floor(boxMax.z - 0.5);
		if (maxX < minX || maxY < minY || maxZ < minZ) {
			return null;
		}

		BlockPos start = new BlockPos(
			Mth.clamp(Mth.floor(eye.x), minX, maxX),
			Mth.clamp(Mth.floor(eye.y), minY, maxY),
			Mth.clamp(Mth.floor(eye.z), minZ, maxZ));
		if (!level.isLoaded(start) || !passable(level, start)) {
			return null;
		}

		long[] queue = new long[MAX_CELLS];
		LongOpenHashSet visited = new LongOpenHashSet(MAX_CELLS);
		int head = 0;
		int tail = 0;
		long startKey = start.asLong();
		queue[tail++] = startKey;
		visited.add(startKey);

		long deadline = System.nanoTime() + MAX_SCAN_NANOS;
		int cells = 0;
		boolean complete = true;
		boolean overflow = false;
		double area = 0.0;
		double openArea = 0.0;
		double low = 0.0;
		double mid = 0.0;
		double high = 0.0;
		double[] axisArea = new double[3];
		double[] axisLow = new double[3];
		double[] axisMid = new double[3];
		double[] axisHigh = new double[3];
		int openFaces = 0;
		ReflectionSurfaceMerger merger = new ReflectionSurfaceMerger();
		@SuppressWarnings("unchecked")
		Map<String, Integer>[] wallCounts = new Map[6];
		for (int i = 0; i < wallCounts.length; i++) {
			wallCounts[i] = new LinkedHashMap<>();
		}
		int fillMinX = start.getX();
		int fillMinY = start.getY();
		int fillMinZ = start.getZ();
		int fillMaxX = start.getX();
		int fillMaxY = start.getY();
		int fillMaxZ = start.getZ();

		while (head < tail) {
			BlockPos pos = BlockPos.of(queue[head++]);
			cells++;
			fillMinX = Math.min(fillMinX, pos.getX());
			fillMinY = Math.min(fillMinY, pos.getY());
			fillMinZ = Math.min(fillMinZ, pos.getZ());
			fillMaxX = Math.max(fillMaxX, pos.getX());
			fillMaxY = Math.max(fillMaxY, pos.getY());
			fillMaxZ = Math.max(fillMaxZ, pos.getZ());

			for (Direction direction : DIRECTIONS) {
				BlockPos neighbor = pos.relative(direction);
				boolean inside = inside(neighbor, minX, maxX, minY, maxY, minZ, maxZ);
				if (!level.isLoaded(neighbor)) {
					complete = false;
					continue;
				}
				BlockState state = level.getBlockState(neighbor);
				if (passable(level, neighbor, state)) {
					if (!inside) {
						openArea += 1.0;
						area += 1.0;
						low += 1.0;
						mid += 1.0;
						high += 1.0;
						addBoundaryFace(direction, axisArea, axisLow, axisMid,
							axisHigh, 1.0, 1.0, 1.0);
						openFaces |= faceBit(direction);
						continue;
					}
					long key = neighbor.asLong();
					if (!visited.add(key)) {
						continue;
					}
					if (tail >= queue.length) {
						complete = false;
						overflow = true;
						break;
					}
					queue[tail++] = key;
				} else {
					AcousticMaterial material = AcousticMaterials.forState(state);
					area += 1.0;
					low += material.low();
					mid += material.mid();
					high += material.high();
					addBoundaryFace(direction, axisArea, axisLow, axisMid,
						axisHigh, material.low(), material.mid(), material.high());
					merger.add(direction, neighbor, material);
					wallCounts[wallIndex(direction)].merge(material.name(), 1,
						Integer::sum);
				}
			}
			if (overflow || cells >= MAX_CELLS) {
				complete = false;
				break;
			}
			if ((cells & 0x3F) == 0 && System.nanoTime() >= deadline) {
				complete = false;
				break;
			}
		}

		if (cells == 0 || area <= 0.0) {
			return null;
		}
		List<Map<String, Double>> wallFractions = new ArrayList<>(6);
		for (Map<String, Integer> counts : wallCounts) {
			int total = 0;
			for (int count : counts.values()) {
				total += count;
			}
			if (total <= 0) {
				wallFractions.add(Map.of());
				continue;
			}
			Map<String, Double> fractions = new LinkedHashMap<>();
			for (Map.Entry<String, Integer> entry : counts.entrySet()) {
				fractions.put(entry.getKey(), entry.getValue() / (double) total);
			}
			wallFractions.add(Map.copyOf(fractions));
		}
		return new RoomFill(cells, area, openArea, low / area, mid / area, high / area,
			axisAbsorption(0, axisArea, axisLow, axisMid, axisHigh),
			axisAbsorption(1, axisArea, axisLow, axisMid, axisHigh),
			axisAbsorption(2, axisArea, axisLow, axisMid, axisHigh),
			cells, complete, openFaces,
			new Vec3(fillMinX, fillMinY, fillMinZ),
			new Vec3(fillMaxX + 1.0, fillMaxY + 1.0, fillMaxZ + 1.0), gameTime,
			merger.merge(), List.copyOf(wallFractions));
	}

	private static void addBoundaryFace(Direction direction, double[] area,
										double[] low, double[] mid, double[] high,
										double alphaLow, double alphaMid,
										double alphaHigh) {
		int axis = direction.getAxis().ordinal();
		area[axis] += 1.0;
		low[axis] += alphaLow;
		mid[axis] += alphaMid;
		high[axis] += alphaHigh;
	}

	private static AxisAbsorption axisAbsorption(int axis, double[] area,
												 double[] low, double[] mid,
												 double[] high) {
		double total = area[axis];
		if (total <= 0.0) {
			return AxisAbsorption.EMPTY;
		}
		return new AxisAbsorption(total, low[axis] / total,
			mid[axis] / total, high[axis] / total);
	}

	private static boolean inside(BlockPos pos, int minX, int maxX, int minY, int maxY,
								  int minZ, int maxZ) {
		return pos.getX() >= minX && pos.getX() <= maxX
			&& pos.getY() >= minY && pos.getY() <= maxY
			&& pos.getZ() >= minZ && pos.getZ() <= maxZ;
	}

	private static boolean passable(Level level, BlockPos pos) {
		return passable(level, pos, level.getBlockState(pos));
	}

	private static boolean passable(Level level, BlockPos pos, BlockState state) {
		if (AcousticMaterials.isIgnoredObstacle(state)) {
			return true;
		}
		if (!state.getFluidState().isEmpty()) {
			return false;
		}
		return state.getCollisionShape(level, pos).isEmpty();
	}

	private static int wallIndex(Direction direction) {
		return switch (direction) {
			case WEST -> 0;
			case EAST -> 1;
			case DOWN -> 2;
			case UP -> 3;
			case NORTH -> 4;
			case SOUTH -> 5;
		};
	}

	private static int faceBit(Direction direction) {
		return switch (direction) {
			case WEST -> RoomFill.Face.X_NEG.bit();
			case EAST -> RoomFill.Face.X_POS.bit();
			case DOWN -> RoomFill.Face.Y_NEG.bit();
			case UP -> RoomFill.Face.Y_POS.bit();
			case NORTH -> RoomFill.Face.Z_NEG.bit();
			case SOUTH -> RoomFill.Face.Z_POS.bit();
		};
	}
}
