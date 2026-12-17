package com.example.cinema.client.media.audio.acoustics.truth;

import com.example.cinema.client.media.audio.acoustics.geometry.AcousticVoxelGrid;
import com.example.cinema.client.media.audio.acoustics.room.AcousticMaterial;
import com.example.cinema.client.media.audio.acoustics.room.AcousticMaterials;
import com.example.cinema.client.media.audio.acoustics.scene.AcousticListener;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Synthetic canonical truth grids for pure acoustics tests. */
public final class SyntheticSceneTruth {
	private SyntheticSceneTruth() {
	}

	/** A box of connected air with default boundary materials. */
	public static AcousticSceneTruth airBox(int sizeX, int sizeY, int sizeZ,
											Vec3 origin, Vec3 eye,
											long version, long gameTime) {
		int cells = sizeX * sizeY * sizeZ;
		byte[] solid = new byte[cells];
		float[] reflect = new float[cells];
		float[] scatter = new float[cells];
		float[] high = new float[cells];
		int[] materialId = new int[cells];
		Arrays.fill(materialId, -1);
		AcousticVoxelGrid grid = AcousticVoxelGrid.of(solid, reflect, scatter,
			high, materialId, List.of(), sizeX, sizeY, sizeZ,
			(float) origin.x, (float) origin.y, (float) origin.z);
		return AcousticSceneTruth.fromGrid(grid, listener(eye), List.of(),
			version, gameTime);
	}

	/** A box whose outer shell is one solid material; interior is air. */
	public static AcousticSceneTruth shellBox(int sizeX, int sizeY, int sizeZ,
											  Vec3 origin, Vec3 eye,
											  AcousticMaterial shell,
											  long version, long gameTime) {
		int cells = sizeX * sizeY * sizeZ;
		byte[] solid = new byte[cells];
		float[] reflect = new float[cells];
		float[] scatter = new float[cells];
		float[] high = new float[cells];
		int[] materialId = new int[cells];
		Arrays.fill(materialId, -1);
		for (int z = 0; z < sizeZ; z++) {
			for (int y = 0; y < sizeY; y++) {
				for (int x = 0; x < sizeX; x++) {
					if (!outer(x, y, z, sizeX, sizeY, sizeZ)) {
						continue;
					}
					int index = index(x, y, z, sizeX, sizeY);
					solid[index] = 1;
					materialId[index] = 0;
					reflect[index] = (float) Math.sqrt(Math.max(0.0,
						1.0 - shell.mid()));
					scatter[index] = (float) shell.scatteringMid();
					high[index] = (float) shell.high();
				}
			}
		}
		AcousticVoxelGrid grid = AcousticVoxelGrid.of(solid, reflect, scatter,
			high, materialId, List.of(shell), sizeX, sizeY, sizeZ,
			(float) origin.x, (float) origin.y, (float) origin.z);
		return AcousticSceneTruth.fromGrid(grid, listener(eye), List.of(),
			version, gameTime);
	}

	/**
	 * A solid shell with deterministic per-wall material fractions keyed by
	 * wall index 0..5 in x-, x+, y-, y+, z-, z+ order.
	 */
	public static AcousticSceneTruth shellBox(int sizeX, int sizeY, int sizeZ,
											  Vec3 origin, Vec3 eye,
											  Map<Integer, Map<String, Double>> walls,
											  long version, long gameTime) {
		int cells = sizeX * sizeY * sizeZ;
		int[] wallAt = new int[cells];
		int[] posAt = new int[cells];
		Arrays.fill(wallAt, -1);
		int[] counts = new int[6];
		for (int z = 0; z < sizeZ; z++) {
			for (int y = 0; y < sizeY; y++) {
				for (int x = 0; x < sizeX; x++) {
					if (!outer(x, y, z, sizeX, sizeY, sizeZ)) {
						continue;
					}
					int wall = wallOf(x, y, z, sizeX, sizeY, sizeZ);
					int index = index(x, y, z, sizeX, sizeY);
					wallAt[index] = wall;
					posAt[index] = counts[wall]++;
				}
			}
		}
		Map<String, AcousticMaterial> materialsByName = new LinkedHashMap<>();
		AcousticMaterial[][] sequence = new AcousticMaterial[6][];
		for (int wall = 0; wall < 6; wall++) {
			Map<String, Double> fractions = walls == null ? null
				: walls.get(wall);
			if (fractions == null || fractions.isEmpty()) {
				AcousticMaterial fallback = AcousticMaterials.defaultMaterial();
				materialsByName.putIfAbsent(fallback.name(), fallback);
				sequence[wall] = new AcousticMaterial[counts[wall]];
				Arrays.fill(sequence[wall], fallback);
				continue;
			}
			sequence[wall] = wallSequence(fractions, counts[wall],
				materialsByName);
		}
		List<AcousticMaterial> materials = new ArrayList<>(materialsByName.values());
		Map<String, Integer> ids = new LinkedHashMap<>();
		for (int i = 0; i < materials.size(); i++) {
			ids.put(materials.get(i).name(), i);
		}
		byte[] solid = new byte[cells];
		float[] reflect = new float[cells];
		float[] scatter = new float[cells];
		float[] high = new float[cells];
		int[] materialId = new int[cells];
		Arrays.fill(materialId, -1);
		for (int i = 0; i < cells; i++) {
			int wall = wallAt[i];
			if (wall < 0) {
				continue;
			}
			AcousticMaterial material = sequence[wall][posAt[i]];
			solid[i] = 1;
			materialId[i] = ids.get(material.name());
			reflect[i] = (float) Math.sqrt(Math.max(0.0,
				1.0 - material.mid()));
			scatter[i] = (float) material.scatteringMid();
			high[i] = (float) material.high();
		}
		AcousticVoxelGrid grid = AcousticVoxelGrid.of(solid, reflect, scatter,
			high, materialId, List.copyOf(materials), sizeX, sizeY, sizeZ,
			(float) origin.x, (float) origin.y, (float) origin.z);
		return AcousticSceneTruth.fromGrid(grid, listener(eye), List.of(),
			version, gameTime);
	}

	private static AcousticMaterial[] wallSequence(
		Map<String, Double> fractions, int count,
		Map<String, AcousticMaterial> materialsByName) {
		List<Map.Entry<String, Double>> entries =
			new ArrayList<>(fractions.entrySet());
		int[] counts = new int[entries.size()];
		double[] remainders = new double[entries.size()];
		int total = 0;
		for (int i = 0; i < entries.size(); i++) {
			double exact = Math.max(0.0, entries.get(i).getValue()) * count;
			counts[i] = (int) Math.floor(exact);
			remainders[i] = exact - counts[i];
			total += counts[i];
		}
		while (total < count) {
			int best = 0;
			for (int i = 1; i < entries.size(); i++) {
				if (remainders[i] > remainders[best]) {
					best = i;
				}
			}
			counts[best]++;
			remainders[best] = -1.0;
			total++;
		}
		AcousticMaterial[] result = new AcousticMaterial[count];
		int cursor = 0;
		for (int i = 0; i < entries.size(); i++) {
			AcousticMaterial material = materialFor(entries.get(i).getKey(),
				materialsByName);
			for (int n = 0; n < counts[i] && cursor < count; n++) {
				result[cursor++] = material;
			}
		}
		AcousticMaterial fallback = AcousticMaterials.defaultMaterial();
		while (cursor < count) {
			result[cursor++] = fallback;
		}
		return result;
	}

	private static AcousticMaterial materialFor(String name,
												Map<String, AcousticMaterial> materialsByName) {
		AcousticMaterial existing = materialsByName.get(name);
		if (existing != null) {
			return existing;
		}
		AcousticMaterial material;
		Map<String, AcousticMaterial> defaults =
			AcousticMaterials.defaultsSnapshot();
		AcousticMaterial known = defaults.get(name);
		if (known != null) {
			material = known;
		} else {
			material = new AcousticMaterial(name, 0.1, 0.1, 0.1, 0.0);
		}
		materialsByName.put(name, material);
		return material;
	}

	private static AcousticListener listener(Vec3 eye) {
		return new AcousticListener(eye, new Vec3(0.0, 0.0, -1.0),
			new Vec3(0.0, 1.0, 0.0));
	}

	private static boolean outer(int x, int y, int z, int sizeX, int sizeY,
								 int sizeZ) {
		return x == 0 || x == sizeX - 1 || y == 0 || y == sizeY - 1
			|| z == 0 || z == sizeZ - 1;
	}

	private static int wallOf(int x, int y, int z, int sizeX, int sizeY,
							  int sizeZ) {
		if (x == 0) {
			return 0;
		}
		if (x == sizeX - 1) {
			return 1;
		}
		if (y == 0) {
			return 2;
		}
		if (y == sizeY - 1) {
			return 3;
		}
		if (z == 0) {
			return 4;
		}
		return 5;
	}

	private static int index(int x, int y, int z, int sizeX, int sizeY) {
		return (z * sizeY + y) * sizeX + x;
	}
}
