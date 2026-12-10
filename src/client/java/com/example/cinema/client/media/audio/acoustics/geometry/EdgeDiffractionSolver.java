package com.example.cinema.client.media.audio.acoustics.geometry;

/**
 * Practical single-edge diffraction approximation on the acoustic voxel grid.
 *
 * <p>This is deliberately not a full BTMS/UTD edge integral. When the direct
 * source-to-listener segment is blocked, the solver finds the first blocking
 * cell, samples nearby air cells that touch a solid cell (the candidate
 * corners/edges of the obstacle), and keeps the shortest visible
 * source -> edge -> listener path. The excess path length feeds Maekawa's
 * single-knife-edge attenuation
 * {@code 10 log10(3 + 20 N)} with {@code N = 2 delta f / c}.
 *
 * <p>The result is an ordinary early tap: it carries its own delay, direction
 * and gain and is never folded into the diffuse late bins. A caller can
 * therefore switch diffraction on or off and trim its level independently.
 */
public final class EdgeDiffractionSolver {
	/** Broadband reference frequency for the scalar Maekawa attenuation. */
	public static final double REFERENCE_HZ = 1_000.0;
	/** The 3 dB rule is only defined for a positive path difference. */
	public static final double MIN_EXCESS_METERS = 0.01;
	/** Air cells within this radius of the first blocker are candidates. */
	private static final int SEARCH_RADIUS = 2;

	private EdgeDiffractionSolver() {
	}

	/** One diffracted early path. */
	public record Path(double edgeX, double edgeY, double edgeZ,
					   double pathMeters, double directMeters,
					   double excessMeters, double attenuationDb,
					   float dirX, float dirY, float dirZ) {
	}

	/**
	 * Returns the strongest single-edge path around the first blocker, or
	 * {@code null} when the direct segment is clear or no edge is visible from
	 * both ends.
	 *
	 * @param metersPerBlock world-to-metre scale (the grid is in blocks)
	 * @param speedOfSound   metres per second, only used to document the model
	 */
	public static Path solve(AcousticVoxelGrid grid,
							 double sourceX, double sourceY, double sourceZ,
							 double listenerX, double listenerY,
							 double listenerZ,
							 double metersPerBlock, double speedOfSound) {
		if (grid == null || grid.solid == null || metersPerBlock <= 0.0) {
			return null;
		}
		double direct = distance(sourceX, sourceY, sourceZ,
			listenerX, listenerY, listenerZ);
		if (direct < 1.0e-6) {
			return null;
		}
		int[] blocker = firstSolid(grid, sourceX, sourceY, sourceZ,
			listenerX, listenerY, listenerZ);
		if (blocker == null) {
			return null;
		}
		double bestPath = Double.POSITIVE_INFINITY;
		double bestX = 0.0;
		double bestY = 0.0;
		double bestZ = 0.0;
		double bestExcess = 0.0;
		for (int dz = -SEARCH_RADIUS; dz <= SEARCH_RADIUS; dz++) {
			for (int dy = -SEARCH_RADIUS; dy <= SEARCH_RADIUS; dy++) {
				for (int dx = -SEARCH_RADIUS; dx <= SEARCH_RADIUS; dx++) {
					int x = blocker[0] + dx;
					int y = blocker[1] + dy;
					int z = blocker[2] + dz;
					if (!isAir(grid, x, y, z)
						|| !touchesSolid(grid, x, y, z)) {
						continue;
					}
					double px = grid.originX + x + 0.5;
					double py = grid.originY + y + 0.5;
					double pz = grid.originZ + z + 0.5;
					if (!segmentClear(grid, sourceX, sourceY, sourceZ,
						px, py, pz)
						|| !segmentClear(grid, px, py, pz, listenerX,
							listenerY, listenerZ)) {
						continue;
					}
					double path = distance(sourceX, sourceY, sourceZ,
						px, py, pz) + distance(px, py, pz, listenerX,
						listenerY, listenerZ);
					if (path < bestPath) {
						bestPath = path;
						bestX = px;
						bestY = py;
						bestZ = pz;
						bestExcess = path - direct;
					}
				}
			}
		}
		if (!Double.isFinite(bestPath)
			|| bestExcess * metersPerBlock < MIN_EXCESS_METERS) {
			return null;
		}
		double lambda = Math.max(1.0e-3, speedOfSound / REFERENCE_HZ);
		double excessMeters = bestExcess * metersPerBlock;
		double fresnel = 2.0 * excessMeters / lambda;
		double attenuationDb = 10.0 * Math.log10(3.0
			+ 20.0 * Math.max(0.0, fresnel));
		double length = distance(bestX, bestY, bestZ, listenerX, listenerY,
			listenerZ);
		if (!(length > 1.0e-6)) {
			return null;
		}
		return new Path(bestX, bestY, bestZ, bestPath * metersPerBlock,
			direct * metersPerBlock, excessMeters, attenuationDb,
			(float) ((bestX - listenerX) / length),
			(float) ((bestY - listenerY) / length),
			(float) ((bestZ - listenerZ) / length));
	}

	private static boolean isAir(AcousticVoxelGrid grid, int x, int y,
								 int z) {
		return x >= 0 && y >= 0 && z >= 0 && x < grid.sizeX
			&& y < grid.sizeY && z < grid.sizeZ
			&& grid.solid[grid.cellIndex(x, y, z)] == 0;
	}

	private static boolean touchesSolid(AcousticVoxelGrid grid, int x, int y,
										int z) {
		for (int dz = -1; dz <= 1; dz++) {
			for (int dy = -1; dy <= 1; dy++) {
				for (int dx = -1; dx <= 1; dx++) {
					if (dx == 0 && dy == 0 && dz == 0) {
						continue;
					}
					int nx = x + dx;
					int ny = y + dy;
					int nz = z + dz;
					if (nx >= 0 && ny >= 0 && nz >= 0 && nx < grid.sizeX
						&& ny < grid.sizeY && nz < grid.sizeZ
						&& grid.solid[grid.cellIndex(nx, ny, nz)] != 0) {
						return true;
					}
				}
			}
		}
		return false;
	}

	/**
	 * Amanatides-Woo voxel walk. Returns the first solid cell in grid
	 * coordinates, or null when the segment stays in air.
	 */
	private static int[] firstSolid(AcousticVoxelGrid grid,
									double ax, double ay, double az,
									double bx, double by, double bz) {
		double x0 = ax - grid.originX;
		double y0 = ay - grid.originY;
		double z0 = az - grid.originZ;
		double x1 = bx - grid.originX;
		double y1 = by - grid.originY;
		double z1 = bz - grid.originZ;
		double vx = x1 - x0;
		double vy = y1 - y0;
		double vz = z1 - z0;
		double length = Math.sqrt(vx * vx + vy * vy + vz * vz);
		if (length < 1.0e-6) {
			return null;
		}
		double dx = vx / length;
		double dy = vy / length;
		double dz = vz / length;
		int ix = (int) Math.floor(x0);
		int iy = (int) Math.floor(y0);
		int iz = (int) Math.floor(z0);
		if (ix < 0 || iy < 0 || iz < 0 || ix >= grid.sizeX
			|| iy >= grid.sizeY || iz >= grid.sizeZ) {
			return null;
		}
		if (grid.solid[grid.cellIndex(ix, iy, iz)] != 0) {
			return new int[]{ix, iy, iz};
		}
		int stepX = dx > 0.0 ? 1 : -1;
		int stepY = dy > 0.0 ? 1 : -1;
		int stepZ = dz > 0.0 ? 1 : -1;
		double tDeltaX = Math.abs(dx) < 1.0e-9 ? Double.POSITIVE_INFINITY
			: Math.abs(1.0 / dx);
		double tDeltaY = Math.abs(dy) < 1.0e-9 ? Double.POSITIVE_INFINITY
			: Math.abs(1.0 / dy);
		double tDeltaZ = Math.abs(dz) < 1.0e-9 ? Double.POSITIVE_INFINITY
			: Math.abs(1.0 / dz);
		double tMaxX = Math.abs(dx) < 1.0e-9 ? Double.POSITIVE_INFINITY
			: (dx > 0.0 ? ix + 1.0 - x0 : x0 - ix) / Math.abs(dx);
		double tMaxY = Math.abs(dy) < 1.0e-9 ? Double.POSITIVE_INFINITY
			: (dy > 0.0 ? iy + 1.0 - y0 : y0 - iy) / Math.abs(dy);
		double tMaxZ = Math.abs(dz) < 1.0e-9 ? Double.POSITIVE_INFINITY
			: (dz > 0.0 ? iz + 1.0 - z0 : z0 - iz) / Math.abs(dz);
		for (int guard = 0; guard < 16_384; guard++) {
			double t;
			if (tMaxX <= tMaxY && tMaxX <= tMaxZ) {
				ix += stepX;
				t = tMaxX;
				tMaxX += tDeltaX;
			} else if (tMaxY <= tMaxZ) {
				iy += stepY;
				t = tMaxY;
				tMaxY += tDeltaY;
			} else {
				iz += stepZ;
				t = tMaxZ;
				tMaxZ += tDeltaZ;
			}
			if (t > length) {
				return null;
			}
			if (ix < 0 || iy < 0 || iz < 0 || ix >= grid.sizeX
				|| iy >= grid.sizeY || iz >= grid.sizeZ) {
				return null;
			}
			if (grid.solid[grid.cellIndex(ix, iy, iz)] != 0) {
				return new int[]{ix, iy, iz};
			}
		}
		return null;
	}

	/** True when the full segment is in air (endpoint cells inclusive). */
	private static boolean segmentClear(AcousticVoxelGrid grid,
										double ax, double ay, double az,
										double bx, double by, double bz) {
		return firstSolid(grid, ax, ay, az, bx, by, bz) == null;
	}

	private static double distance(double ax, double ay, double az,
								   double bx, double by, double bz) {
		double dx = bx - ax;
		double dy = by - ay;
		double dz = bz - az;
		return Math.sqrt(dx * dx + dy * dy + dz * dz);
	}
}
