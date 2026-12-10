package com.example.cinema.client.media.audio.acoustics.geometry;

import com.example.cinema.client.media.audio.acoustics.room.AcousticMaterial;
import com.example.cinema.client.media.audio.acoustics.room.AcousticMaterials;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Immutable voxel snapshot for the CUDA ray tracer.
 *
 * <p>One cell per block, built on the client thread from live
 * {@link BlockGetter} data. The grid is rebuilt when the room version changes,
 * but it is deliberately small (room bounds + margin), so a rebuild costs the
 * same order as one mirror-plane scan. It is not a replacement for the live
 * world probe used by the exact image solver.
 */
public final class AcousticVoxelGrid {
	/** Hard cap so a pathological selection cannot allocate gigabytes. */
	public static final int MAX_CELLS = 4_000_000;

	public final int sizeX;
	public final int sizeY;
	public final int sizeZ;
	public final float originX;
	public final float originY;
	public final float originZ;
	/** 0 = air, 1 = solid. */
	public final byte[] solid;
	/** Reflection amplitude for solid cells, 0 for air. */
	public final float[] reflect;
	/** Diffuse scattering coefficient for solid cells, 0 for air. */
	public final float[] scatter;
	/** Mid/high-band material coefficient, used for tap damping. */
	public final float[] high;
	/** Per-cell material index into {@link #materials}; -1 for air. */
	public final int[] materialId;
	public final List<AcousticMaterial> materials;

	private AcousticVoxelGrid(int sizeX, int sizeY, int sizeZ,
							  float originX, float originY, float originZ,
							  byte[] solid, float[] reflect, float[] scatter, float[] high,
						  int[] materialId, List<AcousticMaterial> materials) {
		this.sizeX = sizeX;
		this.sizeY = sizeY;
		this.sizeZ = sizeZ;
		this.originX = originX;
		this.originY = originY;
		this.originZ = originZ;
		this.solid = solid;
		this.reflect = reflect;
		this.scatter = scatter;
		this.high = high;
		this.materialId = materialId;
		this.materials = materials;
	}

	public int cellCount() {
		return sizeX * sizeY * sizeZ;
	}

	/** Flat array index for a local cell, or {@code -1} when out of bounds. */
	public int cellIndex(int x, int y, int z) {
		if (x < 0 || y < 0 || z < 0 || x >= sizeX || y >= sizeY
			|| z >= sizeZ) {
			return -1;
		}
		return (z * sizeY + y) * sizeX + x;
	}

	/** Material id at a local cell, or {@code -1} for air/out of bounds. */
	public int materialIdAt(int x, int y, int z) {
		int index = cellIndex(x, y, z);
		return index < 0 ? -1 : materialId[index];
	}

	/**
	 * Returns a copy in which air not connected to {@code start} is treated as
	 * solid. The RT grid is built from a bounding box plus margin; without this
	 * mask, rays can escape through a doorway into a neighbouring room and
	 * report walls that are not part of the detected room.
	 */
	public AcousticVoxelGrid connectedAirOnly(int startX, int startY,
											  int startZ) {
		int start = cellIndex(startX, startY, startZ);
		if (start < 0 || solid[start] != 0) {
			return this;
		}
		byte[] nextSolid = solid.clone();
		boolean[] visited = new boolean[nextSolid.length];
		int[] queue = new int[nextSolid.length];
		int head = 0;
		int tail = 0;
		queue[tail++] = start;
		visited[start] = true;
		int[] offsets = {-1, 1};
		while (head < tail) {
			int index = queue[head++];
			int x = index % sizeX;
			int yz = index / sizeX;
			int y = yz % sizeY;
			int z = yz / sizeY;
			for (int dx : offsets) {
				int nx = x + dx;
				int next = cellIndex(nx, y, z);
				if (next >= 0 && nextSolid[next] == 0 && !visited[next]) {
					visited[next] = true;
					queue[tail++] = next;
				}
			}
			for (int dy : offsets) {
				int ny = y + dy;
				int next = cellIndex(x, ny, z);
				if (next >= 0 && nextSolid[next] == 0 && !visited[next]) {
					visited[next] = true;
					queue[tail++] = next;
				}
			}
			for (int dz : offsets) {
				int nz = z + dz;
				int next = cellIndex(x, y, nz);
				if (next >= 0 && nextSolid[next] == 0 && !visited[next]) {
					visited[next] = true;
					queue[tail++] = next;
				}
			}
		}
		float[] nextReflect = reflect.clone();
		float[] nextScatter = scatter.clone();
		float[] nextHigh = high.clone();
		int[] nextMaterial = materialId.clone();
		boolean changed = false;
		for (int i = 0; i < nextSolid.length; i++) {
			if (nextSolid[i] == 0 && !visited[i]) {
				nextSolid[i] = 1;
				// This is a seal, not a real wall. A perfect reflector here
				// would create false late energy from the neighbouring room;
				// zero reflection makes the RT ray die on the first contact.
				nextReflect[i] = 0.0f;
				nextScatter[i] = 0.0f;
				nextHigh[i] = 0.0f;
				nextMaterial[i] = -1;
				changed = true;
			}
		}
		if (!changed) {
			return this;
		}
		return new AcousticVoxelGrid(sizeX, sizeY, sizeZ, originX, originY,
			originZ, nextSolid, nextReflect, nextScatter, nextHigh,
			nextMaterial, materials);
	}

	/** Builds a grid from precomputed arrays (tests and synthetic rooms). */
	public static AcousticVoxelGrid of(byte[] solid, float[] reflect,
									   float[] scatter, float[] high,
									   int[] materialId,
									   List<AcousticMaterial> materials,
									   int sizeX, int sizeY,
									   int sizeZ, float originX,
									   float originY, float originZ) {
		int cells = sizeX * sizeY * sizeZ;
		if (solid == null || reflect == null || scatter == null
			|| high == null || materialId == null || solid.length < cells
			|| reflect.length < cells || scatter.length < cells
			|| high.length < cells || materialId.length < cells) {
			throw new IllegalArgumentException("invalid voxel arrays");
		}
		return new AcousticVoxelGrid(sizeX, sizeY, sizeZ, originX, originY,
			originZ, solid, reflect, scatter, high, materialId, materials);
	}

	public static AcousticVoxelGrid from(BlockGetter level, int minX, int minY,
										 int minZ, int maxX, int maxY, int maxZ) {
		if (level == null) {
			throw new IllegalArgumentException("level");
		}
		int x0 = Math.min(minX, maxX);
		int y0 = Math.min(minY, maxY);
		int z0 = Math.min(minZ, maxZ);
		int x1 = Math.max(minX, maxX);
		int y1 = Math.max(minY, maxY);
		int z1 = Math.max(minZ, maxZ);
		int sizeX = x1 - x0 + 1;
		int sizeY = y1 - y0 + 1;
		int sizeZ = z1 - z0 + 1;
		long cells = (long) sizeX * sizeY * sizeZ;
		if (cells <= 0 || cells > MAX_CELLS) {
			throw new IllegalArgumentException("voxel grid too large: " + cells);
		}
		byte[] solid = new byte[(int) cells];
		float[] reflect = new float[(int) cells];
		float[] scatter = new float[(int) cells];
		float[] high = new float[(int) cells];
		int[] materialId = new int[(int) cells];
		java.util.Arrays.fill(materialId, -1);
		Map<String, Integer> materialIds = new HashMap<>();
		List<AcousticMaterial> materials = new ArrayList<>();
		BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
		for (int y = 0; y < sizeY; y++) {
			for (int z = 0; z < sizeZ; z++) {
				for (int x = 0; x < sizeX; x++) {
					cursor.set(x0 + x, y0 + y, z0 + z);
					int index = (z * sizeY + y) * sizeX + x;
					if (level instanceof net.minecraft.world.level.Level world
						&& !world.isLoaded(cursor)) {
						// An unloaded chunk must not become transparent air in
						// RT. Seal it like an unknown boundary.
						solid[index] = 1;
						reflect[index] = 0.0f;
						continue;
					}
					BlockState state = level.getBlockState(cursor);
					boolean fluid = !state.getFluidState().isEmpty();
					if (!fluid && (state.isAir()
						|| AcousticMaterials.isIgnoredObstacle(state))) {
						continue;
					}
					if (!fluid
						&& state.getCollisionShape(level, cursor).isEmpty()) {
						continue;
					}
					AcousticMaterial material = AcousticMaterials.forState(state);
					double absorption = material == null ? 0.5 : material.mid();
					double scattering = material == null ? 0.2
						: material.scatteringMid();
					float amplitude = (float) Math.sqrt(Math.max(0.0,
						Math.min(1.0, 1.0 - absorption)));
					solid[index] = 1;
					reflect[index] = Math.max(0.02f, Math.min(1.0f, amplitude));
					scatter[index] = (float) Math.max(0.0, Math.min(1.0,
						scattering));
					Integer mid = material == null ? null : materialIds.get(material.name());
					if (mid == null) {
						mid = materials.size();
						materialIds.put(material.name(), mid);
								materials.add(material);
						}
						materialId[index] = mid;
							high[index] = (float) Math.max(0.0, Math.min(1.0,
						material == null ? 0.5 : material.high()));
				}
			}
		}
		return new AcousticVoxelGrid(sizeX, sizeY, sizeZ,
			x0, y0, z0, solid, reflect, scatter, high, materialId, materials);
	}
}
