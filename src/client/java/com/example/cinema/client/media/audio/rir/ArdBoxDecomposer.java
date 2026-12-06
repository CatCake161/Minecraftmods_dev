package com.example.cinema.client.media.audio.rir;

import java.util.ArrayList;
import java.util.List;

/**
 * Greedy axis-aligned decomposition of a connected air mask.
 *
 * <p>This is the CPU preprocessing stage of the multi-box ARD solver. The
 * mask is indexed {@code (z * ny + y) * nx + x}. The cover is disjoint and
 * complete; boxes thinner than the interface stencil are rejected so the
 * caller can fall back to the single detected box.
 */
public final class ArdBoxDecomposer {
	/** More boxes than this makes the per-step interface schedule too heavy. */
	public static final int MAX_BOXES = 32;
	private static final int[][] ORDERS = {
		{0, 1, 2}, {0, 2, 1}, {1, 0, 2},
		{1, 2, 0}, {2, 0, 1}, {2, 1, 0}
	};
	private static final int SEED_LIMIT = 64;

	private ArdBoxDecomposer() {
	}

	/** Returns {@code null} when the mask cannot be covered safely. */
	public static ArdBoxPlan decompose(boolean[] air, int nx, int ny, int nz,
									   int originX, int originY, int originZ,
									   int subCells, double blockMeters,
									   int minBoxBlocks) {
		if (air == null || air.length != nx * ny * nz
			|| nx <= 0 || ny <= 0 || nz <= 0) {
			throw new IllegalArgumentException("invalid air mask");
		}
		if (minBoxBlocks <= 0) {
			throw new IllegalArgumentException("minBoxBlocks must be positive");
		}
		boolean[] remaining = air.clone();
		List<ArdBoxPlan.Box> boxes = new ArrayList<>();
		while (true) {
			int[] seed = firstSeed(remaining, nx, ny, nz);
			if (seed == null) {
				break;
			}
			int[] best = null;
			int bestVolume = -1;
			int seen = 0;
			for (int z = seed[2]; z < nz && seen < SEED_LIMIT; z++) {
				for (int y = 0; y < ny && seen < SEED_LIMIT; y++) {
					for (int x = 0; x < nx && seen < SEED_LIMIT; x++) {
						if (!remaining[index(x, y, z, nx, ny)]) {
							continue;
						}
						seen++;
						for (int[] order : ORDERS) {
							int[] candidate = grow(x, y, z, remaining,
								nx, ny, nz, order);
							int volume = volume(candidate);
							if (volume > bestVolume) {
								best = candidate;
								bestVolume = volume;
							}
						}
					}
				}
			}
			if (best == null || bestVolume <= 0) {
				return null;
			}
			clear(remaining, best, nx, ny);
			boxes.add(new ArdBoxPlan.Box(originX + best[0],
				originY + best[2], originZ + best[4],
				originX + best[1], originY + best[3], originZ + best[5],
				List.of()));
			if (boxes.size() > MAX_BOXES) {
				return null;
			}
		}
		if (boxes.isEmpty()) {
			return null;
		}
		boxes = merge(boxes);
		for (ArdBoxPlan.Box box : boxes) {
			if (box.blocksX() < minBoxBlocks
				|| box.blocksY() < minBoxBlocks
				|| box.blocksZ() < minBoxBlocks) {
				return null;
			}
		}
		List<ArdBoxPlan.Interface> interfaces = interfaces(boxes);
		return new ArdBoxPlan(originX, originY, originZ, subCells,
			blockMeters, boxes, interfaces);
	}

	private static int[] firstSeed(boolean[] remaining, int nx, int ny, int nz) {
		for (int z = 0; z < nz; z++) {
			for (int y = 0; y < ny; y++) {
				for (int x = 0; x < nx; x++) {
					if (remaining[index(x, y, z, nx, ny)]) {
						return new int[]{x, y, z};
					}
				}
			}
		}
		return null;
	}

	private static int[] grow(int x, int y, int z, boolean[] remaining,
							  int nx, int ny, int nz, int[] order) {
		int[] lo = {x, y, z};
		int[] hi = {x, y, z};
		for (int axis : order) {
			while (canExpand(lo, hi, axis, 1, remaining, nx, ny, nz)) {
				hi[axis]++;
			}
			while (canExpand(lo, hi, axis, -1, remaining, nx, ny, nz)) {
				lo[axis]--;
			}
		}
		return new int[]{lo[0], hi[0], lo[1], hi[1], lo[2], hi[2]};
	}

	private static boolean canExpand(int[] lo, int[] hi, int axis, int step,
									 boolean[] remaining, int nx, int ny,
									 int nz) {
		int plane = step > 0 ? hi[axis] + 1 : lo[axis] - 1;
		int limit = axis == 0 ? nx : axis == 1 ? ny : nz;
		if (plane < 0 || plane >= limit) {
			return false;
		}
		int u = (axis + 1) % 3;
		int v = (axis + 2) % 3;
		for (int iu = lo[u]; iu <= hi[u]; iu++) {
			for (int iv = lo[v]; iv <= hi[v]; iv++) {
				int[] cell = {0, 0, 0};
				cell[axis] = plane;
				cell[u] = iu;
				cell[v] = iv;
				if (!remaining[index(cell[0], cell[1], cell[2], nx, ny)]) {
					return false;
				}
			}
		}
		return true;
	}

	private static int volume(int[] box) {
		return (box[1] - box[0] + 1) * (box[3] - box[2] + 1)
			* (box[5] - box[4] + 1);
	}

	private static void clear(boolean[] remaining, int[] box, int nx, int ny) {
		for (int z = box[4]; z <= box[5]; z++) {
			for (int y = box[2]; y <= box[3]; y++) {
				for (int x = box[0]; x <= box[1]; x++) {
					remaining[index(x, y, z, nx, ny)] = false;
				}
			}
		}
	}

	private static List<ArdBoxPlan.Box> merge(List<ArdBoxPlan.Box> boxes) {
		List<ArdBoxPlan.Box> current = new ArrayList<>(boxes);
		boolean changed = true;
		while (changed) {
			changed = false;
			for (int i = 0; i < current.size() && !changed; i++) {
				for (int j = i + 1; j < current.size(); j++) {
					ArdBoxPlan.Box merged = mergePair(current.get(i),
						current.get(j));
					if (merged == null) {
						continue;
					}
					current.set(i, merged);
					current.remove(j);
					changed = true;
					break;
				}
			}
		}
		return current;
	}

	private static ArdBoxPlan.Box mergePair(ArdBoxPlan.Box a,
											 ArdBoxPlan.Box b) {
		if (a.y0() == b.y0() && a.y1() == b.y1()
			&& a.z0() == b.z0() && a.z1() == b.z1()
			&& (a.x1() + 1 == b.x0() || b.x1() + 1 == a.x0())) {
			return new ArdBoxPlan.Box(Math.min(a.x0(), b.x0()), a.y0(),
				a.z0(), Math.max(a.x1(), b.x1()), a.y1(), a.z1(), List.of());
		}
		if (a.x0() == b.x0() && a.x1() == b.x1()
			&& a.z0() == b.z0() && a.z1() == b.z1()
			&& (a.y1() + 1 == b.y0() || b.y1() + 1 == a.y0())) {
			return new ArdBoxPlan.Box(a.x0(), Math.min(a.y0(), b.y0()),
				a.z0(), a.x1(), Math.max(a.y1(), b.y1()), a.z1(), List.of());
		}
		if (a.x0() == b.x0() && a.x1() == b.x1()
			&& a.y0() == b.y0() && a.y1() == b.y1()
			&& (a.z1() + 1 == b.z0() || b.z1() + 1 == a.z0())) {
			return new ArdBoxPlan.Box(a.x0(), a.y0(),
				Math.min(a.z0(), b.z0()), a.x1(), a.y1(),
				Math.max(a.z1(), b.z1()), List.of());
		}
		return null;
	}

	private static List<ArdBoxPlan.Interface> interfaces(
		List<ArdBoxPlan.Box> boxes) {
		List<ArdBoxPlan.Interface> result = new ArrayList<>();
		for (int i = 0; i < boxes.size(); i++) {
			for (int j = i + 1; j < boxes.size(); j++) {
				addInterface(result, i, j, boxes.get(i), boxes.get(j),
					ArdBoxPlan.Axis.X);
				addInterface(result, i, j, boxes.get(i), boxes.get(j),
					ArdBoxPlan.Axis.Y);
				addInterface(result, i, j, boxes.get(i), boxes.get(j),
					ArdBoxPlan.Axis.Z);
			}
		}
		return result;
	}

	private static void addInterface(List<ArdBoxPlan.Interface> target,
									 int i, int j, ArdBoxPlan.Box a,
									 ArdBoxPlan.Box b,
									 ArdBoxPlan.Axis axis) {
		switch (axis) {
			case X -> {
				if (a.x1() + 1 == b.x0() || b.x1() + 1 == a.x0()) {
					int r0 = Math.max(a.y0(), b.y0());
					int r1 = Math.min(a.y1(), b.y1());
					int s0 = Math.max(a.z0(), b.z0());
					int s1 = Math.min(a.z1(), b.z1());
					if (r1 >= r0 && s1 >= s0) {
						target.add(new ArdBoxPlan.Interface(i, j, axis,
							r0, r1, s0, s1));
					}
				}
			}
			case Y -> {
				if (a.y1() + 1 == b.y0() || b.y1() + 1 == a.y0()) {
					int r0 = Math.max(a.x0(), b.x0());
					int r1 = Math.min(a.x1(), b.x1());
					int s0 = Math.max(a.z0(), b.z0());
					int s1 = Math.min(a.z1(), b.z1());
					if (r1 >= r0 && s1 >= s0) {
						target.add(new ArdBoxPlan.Interface(i, j, axis,
							r0, r1, s0, s1));
					}
				}
			}
			case Z -> {
				if (a.z1() + 1 == b.z0() || b.z1() + 1 == a.z0()) {
					int r0 = Math.max(a.x0(), b.x0());
					int r1 = Math.min(a.x1(), b.x1());
					int s0 = Math.max(a.y0(), b.y0());
					int s1 = Math.min(a.y1(), b.y1());
					if (r1 >= r0 && s1 >= s0) {
						target.add(new ArdBoxPlan.Interface(i, j, axis,
							r0, r1, s0, s1));
					}
				}
			}
			default -> throw new IllegalStateException();
		}
	}

	private static int index(int x, int y, int z, int nx, int ny) {
		return (z * ny + y) * nx + x;
	}
}
