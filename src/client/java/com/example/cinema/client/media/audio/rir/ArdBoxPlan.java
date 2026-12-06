package com.example.cinema.client.media.audio.rir;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Axis-aligned box decomposition for the GPU multi-box ARD solver.
 *
 * <p>Box bounds are inclusive block cells. {@code subCells} is the number of
 * solver cells per block on the shared ARD grid, so every box boundary and
 * interface is an integer solver-cell boundary. Wall fractions are ordered
 * {@code x-, x+, y-, y+, z-, z+}; an empty map means an open interface face
 * with zero wall admittance.
 */
public record ArdBoxPlan(int originX, int originY, int originZ,
						 int subCells, double blockMeters,
						 List<Box> boxes, List<Interface> interfaces) {
	public enum Axis {
		X,
		Y,
		Z
	}

	public record Box(int x0, int y0, int z0, int x1, int y1, int z1,
					  List<Map<String, Double>> walls) {
		public Box {
			if (x1 < x0 || y1 < y0 || z1 < z0) {
				throw new IllegalArgumentException("empty box");
			}
			walls = normalizeWalls(walls);
		}

		public int blocksX() {
			return x1 - x0 + 1;
		}

		public int blocksY() {
			return y1 - y0 + 1;
		}

		public int blocksZ() {
			return z1 - z0 + 1;
		}

		public Box withWalls(List<Map<String, Double>> nextWalls) {
			return new Box(x0, y0, z0, x1, y1, z1, nextWalls);
		}
	}

	/** Partial/full face between two boxes; r/s are inclusive block ranges. */
	public record Interface(int a, int b, Axis axis,
							int r0, int r1, int s0, int s1) {
		public Interface {
			if (a == b || a < 0 || b < 0) {
				throw new IllegalArgumentException("invalid interface boxes");
			}
			if (r1 < r0 || s1 < s0) {
				throw new IllegalArgumentException("empty interface");
			}
		}
	}

	public ArdBoxPlan {
		if (subCells <= 0) {
			throw new IllegalArgumentException("subCells must be positive");
		}
		if (!(blockMeters > 0.0)) {
			throw new IllegalArgumentException("blockMeters must be positive");
		}
		boxes = boxes == null ? List.of() : List.copyOf(boxes);
		interfaces = interfaces == null ? List.of() : List.copyOf(interfaces);
	}

	public double dxMeters() {
		return blockMeters / subCells;
	}

	public int boxCount() {
		return boxes.size();
	}

	public int interfaceCount() {
		return interfaces.size();
	}

	/** Block-cell lookup, or {@code -1} when the cell is outside every box. */
	public int boxAt(int x, int y, int z) {
		for (int i = 0; i < boxes.size(); i++) {
			Box box = boxes.get(i);
			if (x >= box.x0() && x <= box.x1()
				&& y >= box.y0() && y <= box.y1()
				&& z >= box.z0() && z <= box.z1()) {
				return i;
			}
		}
		return -1;
	}

	public static List<Map<String, Double>> normalizeWalls(
		List<Map<String, Double>> walls) {
		if (walls == null || walls.isEmpty()) {
			return List.of();
		}
		List<Map<String, Double>> copy = new ArrayList<>(6);
		for (int i = 0; i < 6; i++) {
			Map<String, Double> wall = i < walls.size() ? walls.get(i) : null;
			copy.add(wall == null ? Map.of() : Map.copyOf(wall));
		}
		return List.copyOf(copy);
	}
}
