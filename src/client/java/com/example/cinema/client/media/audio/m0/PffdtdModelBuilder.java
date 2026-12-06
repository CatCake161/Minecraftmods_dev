package com.example.cinema.client.media.audio.m0;

import com.example.cinema.client.media.audio.acoustics.geometry.AcousticVoxelGrid;
import com.example.cinema.client.media.audio.acoustics.room.AcousticMaterial;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Converts a voxel snapshot into the triangle model consumed by PFFDTD.
 *
 * <p>PFFDTD voxelizes a closed-ish surface mesh. Minecraft geometry is
 * already a solid voxel grid, so the natural conversion is to emit one quad
 * for every solid/air interface and let PFFDTD do the fine staircasing. Quads
 * are oriented so the normal points into the air (the "active" side in the
 * PFFDTD model format). Vertices are shared per material to keep the JSON
 * small.
 *
 * <p>This class deliberately has no Minecraft dependency beyond
 * {@link AcousticVoxelGrid}; the exporter unit test builds synthetic grids
 * with {@link AcousticVoxelGrid#of}.
 */
public final class PffdtdModelBuilder {
	/** One source or receiver point in Minecraft block coordinates. */
	public record Point(double x, double y, double z, String name) {
	}

	/** Built model plus a few counters for the export summary. */
	public record Built(JsonObject json, int quads, int vertices,
						int roomAirCells, List<String> materials) {
	}

	/**
	 * Only faces of the air region connected to the listener are exported.
	 * Six-connected flood fill keeps coupled rooms/corridors, but drops
	 * exterior air, isolated cavities and neighbouring structures.
	 */
	private static final int[][] DIRECTIONS = {
		{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}
	};
	/**
	 * PFFDTD handles large meshes, but a runaway export (open terrain, huge
	 * cave) would generate a multi-hundred-MB JSON and stall the client.
	 */
	private static final int MAX_QUADS = 5_000_000;

	private PffdtdModelBuilder() {
	}

	public static Built build(AcousticVoxelGrid grid, double metersPerBlock,
							  List<Point> sources, List<Point> receivers) {
		if (grid == null) {
			throw new IllegalArgumentException("grid");
		}
		if (!(metersPerBlock > 0.0) || !Double.isFinite(metersPerBlock)) {
			throw new IllegalArgumentException("metersPerBlock");
		}
		Map<Integer, Mesh> meshes = new LinkedHashMap<>();
		for (int id = 0; id < grid.materials.size(); id++) {
			AcousticMaterial material = grid.materials.get(id);
			meshes.put(id, new Mesh(material == null || material.name().isBlank()
				? "material_" + id : material.name()));
		}
		int quads = 0;
		boolean[] roomAir = roomAirMask(grid, receivers);
		validateSources(grid, roomAir, sources);
		for (int z = 0; z < grid.sizeZ; z++) {
			for (int y = 0; y < grid.sizeY; y++) {
				for (int x = 0; x < grid.sizeX; x++) {
					int index = (z * grid.sizeY + y) * grid.sizeX + x;
					if (grid.solid[index] == 0 || grid.materialId[index] < 0) {
						continue;
					}
					Mesh mesh = meshes.get(grid.materialId[index]);
					if (mesh == null) {
						continue;
					}
					for (int[] dir : DIRECTIONS) {
						int nx = x + dir[0];
						int ny = y + dir[1];
						int nz = z + dir[2];
						if (!isRoomAir(roomAir, grid, nx, ny, nz)) {
							continue;
						}
						addFace(mesh, x, y, z, dir[0], dir[1], dir[2]);
						quads++;
						if (quads > MAX_QUADS) {
							throw new IllegalStateException(
								"model exceeds " + MAX_QUADS + " quads; "
									+ "shrink the export bounds or margin");
						}
					}
				}
			}
		}
		JsonObject root = new JsonObject();
		JsonObject matsHash = new JsonObject();
		List<String> names = new ArrayList<>();
		int vertices = 0;
		for (Mesh mesh : meshes.values()) {
			if (mesh.tris.isEmpty()) {
				continue;
			}
			JsonArray pts = new JsonArray();
			for (Vertex vertex : mesh.vertices) {
				JsonArray point = new JsonArray();
				point.add((grid.originX + vertex.x) * metersPerBlock);
				point.add((grid.originY + vertex.y) * metersPerBlock);
				point.add((grid.originZ + vertex.z) * metersPerBlock);
				pts.add(point);
			}
			JsonArray tris = new JsonArray();
			for (int[] triangle : mesh.tris) {
				JsonArray tri = new JsonArray();
				tri.add(triangle[0]);
				tri.add(triangle[1]);
				tri.add(triangle[2]);
				tris.add(tri);
			}
			JsonObject entry = new JsonObject();
			entry.add("pts", pts);
			entry.add("tris", tris);
			// PFFDTD's RoomGeo reads both fields. The triangle normal points
			// into the air, so the material is active on the front side only.
			JsonArray color = new JsonArray();
			color.add(0.70);
			color.add(0.70);
			color.add(0.70);
			entry.add("color", color);
			JsonArray sides = new JsonArray();
			for (int i = 0; i < mesh.tris.size(); i++) {
				sides.add(2);
			}
			entry.add("sides", sides);
			matsHash.add(mesh.name, entry);
			names.add(mesh.name);
			vertices += mesh.vertices.size();
		}
		root.add("mats_hash", matsHash);
		root.add("sources", points(sources, metersPerBlock));
		root.add("receivers", points(receivers, metersPerBlock));
		return new Built(root, quads, vertices, count(roomAir),
			List.copyOf(names));
	}

	private static JsonArray points(List<Point> points, double scale) {
		JsonArray array = new JsonArray();
		if (points == null) {
			return array;
		}
		for (Point point : points) {
			JsonObject entry = new JsonObject();
			JsonArray xyz = new JsonArray();
			xyz.add(point.x() * scale);
			xyz.add(point.y() * scale);
			xyz.add(point.z() * scale);
			entry.add("xyz", xyz);
			entry.addProperty("name", point.name() == null ? "" : point.name());
			array.add(entry);
		}
		return array;
	}

	private static boolean isRoomAir(boolean[] roomAir, AcousticVoxelGrid grid,
									 int x, int y, int z) {
		if (x < 0 || y < 0 || z < 0 || x >= grid.sizeX || y >= grid.sizeY
			|| z >= grid.sizeZ) {
			// Outside the captured box is treated as solid: the box is
			// deliberately grown past the walls, so this keeps the mesh closed
			// instead of opening the domain at the grid edge.
			return false;
		}
		return roomAir[(z * grid.sizeY + y) * grid.sizeX + x];
	}

	/**
	 * Six-connected air component that contains the listener. Coupled rooms,
	 * corridors and cavities reached through an air opening stay in the model;
	 * exterior air, isolated pockets and neighbouring structures are dropped.
	 */
	static boolean[] roomAirMask(AcousticVoxelGrid grid, List<Point> receivers) {
		if (receivers == null || receivers.isEmpty()) {
			throw new IllegalArgumentException("no listener point");
		}
		int cellCount = grid.sizeX * grid.sizeY * grid.sizeZ;
		boolean[] mask = new boolean[cellCount];
		int[] queue = new int[cellCount];
		int start = listenerCell(grid, receivers.get(0));
		int head = 0;
		int tail = 0;
		mask[start] = true;
		queue[tail++] = start;
		int plane = grid.sizeX * grid.sizeY;
		while (head < tail) {
			int index = queue[head++];
			int z = index / plane;
			int rest = index - z * plane;
			int y = rest / grid.sizeX;
			int x = rest - y * grid.sizeX;
			for (int[] dir : DIRECTIONS) {
				int nx = x + dir[0];
				int ny = y + dir[1];
				int nz = z + dir[2];
				if (nx < 0 || ny < 0 || nz < 0 || nx >= grid.sizeX
					|| ny >= grid.sizeY || nz >= grid.sizeZ) {
					continue;
				}
				int next = (nz * grid.sizeY + ny) * grid.sizeX + nx;
				if (mask[next] || grid.solid[next] != 0) {
					continue;
				}
				mask[next] = true;
				queue[tail++] = next;
			}
		}
		return mask;
	}

	/**
	 * Listener cell, or the nearest air cell when the eye is inside a block
	 * (seat, slab, etc.). Searching is bounded so a bad coordinate fails fast.
	 */
	private static int listenerCell(AcousticVoxelGrid grid, Point listener) {
		int x = (int) Math.floor(listener.x() - grid.originX);
		int y = (int) Math.floor(listener.y() - grid.originY);
		int z = (int) Math.floor(listener.z() - grid.originZ);
		int index = cellIndex(grid, x, y, z);
		if (index >= 0 && grid.solid[index] == 0) {
			return index;
		}
		int best = -1;
		double bestDistance = Double.MAX_VALUE;
		for (int radius = 1; radius <= 16; radius++) {
			for (int dz = -radius; dz <= radius; dz++) {
				for (int dy = -radius; dy <= radius; dy++) {
					for (int dx = -radius; dx <= radius; dx++) {
						if (Math.max(Math.abs(dx), Math.max(Math.abs(dy),
							Math.abs(dz))) != radius) {
							continue;
						}
						int candidate = cellIndex(grid, x + dx, y + dy, z + dz);
						if (candidate < 0 || grid.solid[candidate] != 0) {
							continue;
						}
						double distance = dx * dx + dy * dy + dz * dz;
						if (distance < bestDistance) {
							bestDistance = distance;
							best = candidate;
						}
					}
				}
			}
			if (best >= 0) {
				return best;
			}
		}
		throw new IllegalArgumentException(
			"listener is not inside the captured air volume");
	}

	private static int cellIndex(AcousticVoxelGrid grid, int x, int y, int z) {
		if (x < 0 || y < 0 || z < 0 || x >= grid.sizeX || y >= grid.sizeY
			|| z >= grid.sizeZ) {
			return -1;
		}
		return (z * grid.sizeY + y) * grid.sizeX + x;
	}

	private static void validateSources(AcousticVoxelGrid grid,
										boolean[] roomAir, List<Point> sources) {
		if (sources == null) {
			return;
		}
		for (Point source : sources) {
			int x = (int) Math.floor(source.x() - grid.originX);
			int y = (int) Math.floor(source.y() - grid.originY);
			int z = (int) Math.floor(source.z() - grid.originZ);
			int index = cellIndex(grid, x, y, z);
			if (index < 0 || !roomAir[index]) {
				throw new IllegalArgumentException("speaker '" + source.name()
					+ "' is outside the listener-connected air volume; "
					+ "increase margin or check the receiver wiring");
			}
		}
	}

	private static int count(boolean[] values) {
		int total = 0;
		for (boolean value : values) {
			if (value) {
				total++;
			}
		}
		return total;
	}

	/**
	 * Appends two triangles for one exposed face. The corner order is chosen
	 * so {@code (p1 - p0) x (p2 - p0)} points from the solid cell into the
	 * neighbouring air cell.
	 */
	private static void addFace(Mesh mesh, int x, int y, int z, int dx, int dy,
								int dz) {
		if (dx == 1) {
			quad(mesh, x + 1, y, z, x + 1, y + 1, z, x + 1, y + 1, z + 1,
				x + 1, y, z + 1);
		} else if (dx == -1) {
			quad(mesh, x, y, z, x, y, z + 1, x, y + 1, z + 1, x, y + 1, z);
		} else if (dy == 1) {
			quad(mesh, x, y + 1, z, x, y + 1, z + 1, x + 1, y + 1, z + 1,
				x + 1, y + 1, z);
		} else if (dy == -1) {
			quad(mesh, x, y, z, x + 1, y, z, x + 1, y, z + 1, x, y, z + 1);
		} else if (dz == 1) {
			quad(mesh, x, y, z + 1, x + 1, y, z + 1, x + 1, y + 1, z + 1,
				x, y + 1, z + 1);
		} else if (dz == -1) {
			quad(mesh, x, y, z, x, y + 1, z, x + 1, y + 1, z, x + 1, y, z);
		}
	}

	private static void quad(Mesh mesh, int x0, int y0, int z0, int x1, int y1,
							 int z1, int x2, int y2, int z2, int x3, int y3,
							 int z3) {
		int a = mesh.index(x0, y0, z0);
		int b = mesh.index(x1, y1, z1);
		int c = mesh.index(x2, y2, z2);
		int d = mesh.index(x3, y3, z3);
		mesh.tris.add(new int[]{a, b, c});
		mesh.tris.add(new int[]{a, c, d});
	}

	/** Vertex in integer block coordinates; converted to metres on export. */
	private record Vertex(int x, int y, int z) {
	}

	private static final class Mesh {
		private final String name;
		private final Map<Vertex, Integer> indices = new LinkedHashMap<>();
		private final List<Vertex> vertices = new ArrayList<>();
		private final List<int[]> tris = new ArrayList<>();

		private Mesh(String name) {
			this.name = name;
		}

		private int index(int x, int y, int z) {
			Vertex vertex = new Vertex(x, y, z);
			Integer index = indices.get(vertex);
			if (index != null) {
				return index;
			}
			int created = vertices.size();
			indices.put(vertex, created);
			vertices.add(vertex);
			return created;
		}
	}
}
