package com.example.cinema.client.media.audio.acoustics.truth;

import com.example.cinema.client.media.audio.acoustics.geometry.AcousticVoxelGrid;
import com.example.cinema.client.media.audio.acoustics.room.AcousticMaterial;
import com.example.cinema.client.media.audio.acoustics.scene.AcousticListener;
import com.example.cinema.client.media.audio.acoustics.scene.AcousticSpeaker;
import com.example.cinema.client.media.audio.speaker.SpeakerDataRegistry;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Immutable canonical acoustic scene snapshot.
 *
 * <p>The voxel grid and material table are the single source of geometry and
 * material truth for acoustics code. Playback and diagnostics derive their
 * scene analysis directly from this snapshot.
 *
 * <p>The snapshot has a deterministic content hash ({@link #fingerprint()}) and
 * a sorted material histogram so baseline comparisons and diagnostics are
 * reproducible across runs and rebuilds. All constructor paths copy the input
 * voxel arrays; callers must also treat {@link #grid()} as read-only.
 */
public final class AcousticSceneTruth {
	/** Bump when the fingerprint serialization changes. */
	public static final int SCHEMA_VERSION = 1;
	private static final int HASH_CHUNK = 1_024;

	private final long version;
	private final long gameTime;
	private final AcousticVoxelGrid grid;
	private final AcousticListener listener;
	private final List<AcousticSpeaker> speakers;
	private final int solidCells;
	private final Map<String, Integer> materialHistogram;
	private final String fingerprint;
	private volatile AcousticVoxelGrid connectedGrid;
	private volatile int connectedAirCells = -1;
	private volatile AcousticSceneAnalysis analysis;

	private AcousticSceneTruth(AcousticVoxelGrid grid, AcousticListener listener,
							   List<AcousticSpeaker> speakers, long version,
							   long gameTime) {
		this.grid = Objects.requireNonNull(grid, "grid");
		this.listener = Objects.requireNonNull(listener, "listener");
		this.version = version;
		this.gameTime = gameTime;
		List<AcousticSpeaker> clean = new ArrayList<>();
		if (speakers != null) {
			for (AcousticSpeaker speaker : speakers) {
				if (speaker != null) {
					clean.add(speaker);
				}
			}
		}
		this.speakers = List.copyOf(clean);
		validateGrid(grid);
		int solid = 0;
		for (int i = 0; i < cellCount(grid); i++) {
			if (grid.solid[i] != 0) {
				solid++;
			}
		}
		this.solidCells = solid;
		this.materialHistogram = buildMaterialHistogram(grid);
		this.fingerprint = computeFingerprint(grid, listener, this.speakers);
	}

	/**
	 * Creates a truth snapshot from caller-supplied arrays. The grid is copied
	 * so later mutation of the source grid cannot change this snapshot.
	 */
	public static AcousticSceneTruth fromGrid(AcousticVoxelGrid grid,
											  AcousticListener listener,
											  List<AcousticSpeaker> speakers,
											  long version, long gameTime) {
		Objects.requireNonNull(grid, "grid");
		return new AcousticSceneTruth(copyGrid(grid), listener, speakers,
			version, gameTime);
	}

	/** Trusted path for grids built exclusively by the truth builder. */
	static AcousticSceneTruth fromOwnedGrid(AcousticVoxelGrid grid,
											AcousticListener listener,
											List<AcousticSpeaker> speakers,
											long version, long gameTime) {
		return new AcousticSceneTruth(grid, listener, speakers, version,
			gameTime);
	}

	public long version() {
		return version;
	}

	public long gameTime() {
		return gameTime;
	}

	/** Read-only view of the canonical voxel grid; do not mutate its arrays. */
	public AcousticVoxelGrid grid() {
		return grid;
	}

	public AcousticListener listener() {
		return listener;
	}

	public List<AcousticSpeaker> speakers() {
		return speakers;
	}

	public int solidCells() {
		return solidCells;
	}

	public int airCells() {
		return cellCount(grid) - solidCells;
	}

	public double minX() {
		return grid.originX;
	}

	public double minY() {
		return grid.originY;
	}

	public double minZ() {
		return grid.originZ;
	}

	public double maxX() {
		return grid.originX + grid.sizeX;
	}

	public double maxY() {
		return grid.originY + grid.sizeY;
	}

	public double maxZ() {
		return grid.originZ + grid.sizeZ;
	}

	public boolean covers(Vec3 min, Vec3 max) {
		return min != null && max != null
			&& minX() <= min.x + 1.0e-6 && minY() <= min.y + 1.0e-6
			&& minZ() <= min.z + 1.0e-6
			&& maxX() >= max.x - 1.0e-6 && maxY() >= max.y - 1.0e-6
			&& maxZ() >= max.z - 1.0e-6;
	}

	/**
	 * Grid with air outside the listener-connected region sealed as absorbing
	 * solid cells. This is the canonical view RT and ARD consumers should use;
	 * the result is cached because it is derived only from immutable state.
	 */
	public AcousticVoxelGrid connectedGrid() {
		AcousticVoxelGrid result = connectedGrid;
		if (result == null) {
			int[] local = localCell(listener.eye());
			result = grid.connectedAirOnly(local[0], local[1], local[2]);
			connectedGrid = result;
		}
		return result;
	}

	public int connectedAirCells() {
		int result = connectedAirCells;
		if (result < 0) {
			AcousticVoxelGrid connected = connectedGrid();
			int air = 0;
			for (int i = 0; i < cellCount(connected); i++) {
				if (connected.solid[i] == 0) {
					air++;
				}
			}
			result = air;
			connectedAirCells = result;
		}
		return result;
	}

	public boolean listenerInsideGrid() {
		int[] local = localCell(listener.eye());
		return grid.cellIndex(local[0], local[1], local[2]) >= 0;
	}

	/** Cached acoustic metrics derived directly from this canonical truth. */
	public AcousticSceneAnalysis analysis() {
		AcousticSceneAnalysis result = analysis;
		if (result == null) {
			result = AcousticSceneAnalysis.from(this);
			analysis = result;
		}
		return result;
	}

	/** Deterministic SHA-256 fingerprint; version/gameTime are excluded. */
	public String fingerprint() {
		return fingerprint;
	}

	/** Sorted solid-cell count per material name. */
	public Map<String, Integer> materialHistogram() {
		return materialHistogram;
	}

	public List<String> summaryLines() {
		List<String> lines = new ArrayList<>();
		lines.add(String.format(Locale.ROOT,
			"fingerprint=%s schema=%d version=%d gameTime=%d",
			fingerprint, SCHEMA_VERSION, version, gameTime));
		lines.add(String.format(Locale.ROOT,
			"bounds=%dx%dx%d origin=(%.2f, %.2f, %.2f) cells=%d "
				+ "solid=%d air=%d connectedAir=%d listenerInside=%s",
			grid.sizeX, grid.sizeY, grid.sizeZ, grid.originX, grid.originY,
			grid.originZ, cellCount(grid), solidCells, airCells(),
			connectedAirCells(), listenerInsideGrid()));
		Vec3 eye = listener.eye();
		Vec3 look = listener.look();
		Vec3 up = listener.up();
		lines.add(String.format(Locale.ROOT,
			"listener eye=(%.3f, %.3f, %.3f) look=(%.3f, %.3f, %.3f) "
				+ "up=(%.3f, %.3f, %.3f)",
			eye.x, eye.y, eye.z, look.x, look.y, look.z, up.x, up.y, up.z));
		lines.add("materials=" + histogramLabel(materialHistogram));
		lines.add("speakers=" + speakers.size());
		return List.copyOf(lines);
	}

	private int[] localCell(Vec3 point) {
		return new int[]{
			(int) Math.floor(point.x - grid.originX),
			(int) Math.floor(point.y - grid.originY),
			(int) Math.floor(point.z - grid.originZ)
		};
	}

	private static String histogramLabel(Map<String, Integer> histogram) {
		if (histogram.isEmpty()) {
			return "none";
		}
		StringBuilder builder = new StringBuilder();
		for (Map.Entry<String, Integer> entry : histogram.entrySet()) {
			if (builder.length() > 0) {
				builder.append(", ");
			}
			builder.append(entry.getKey()).append('=')
				.append(entry.getValue());
		}
		return builder.toString();
	}

	private static int cellCount(AcousticVoxelGrid grid) {
		return grid.sizeX * grid.sizeY * grid.sizeZ;
	}

	private static void validateGrid(AcousticVoxelGrid grid) {
		if (grid.sizeX <= 0 || grid.sizeY <= 0 || grid.sizeZ <= 0) {
			throw new IllegalArgumentException("voxel grid dimensions must be positive");
		}
		long cells = (long) grid.sizeX * grid.sizeY * grid.sizeZ;
		if (cells <= 0 || cells > AcousticVoxelGrid.MAX_CELLS
			|| cells > Integer.MAX_VALUE) {
			throw new IllegalArgumentException("voxel grid has invalid cell count: " + cells);
		}
		int count = (int) cells;
		if (grid.solid == null || grid.solid.length < count
			|| grid.reflect == null || grid.reflect.length < count
			|| grid.scatter == null || grid.scatter.length < count
			|| grid.high == null || grid.high.length < count
			|| grid.materialId == null || grid.materialId.length < count) {
			throw new IllegalArgumentException("voxel grid arrays are incomplete");
		}
		if (!Float.isFinite(grid.originX) || !Float.isFinite(grid.originY)
			|| !Float.isFinite(grid.originZ)) {
			throw new IllegalArgumentException("voxel grid origin must be finite");
		}
		if (grid.materials == null) {
			throw new IllegalArgumentException("voxel grid materials are missing");
		}
	}

	private static AcousticVoxelGrid copyGrid(AcousticVoxelGrid grid) {
		validateGrid(grid);
		int count = cellCount(grid);
		return AcousticVoxelGrid.of(
			Arrays.copyOf(grid.solid, count),
			Arrays.copyOf(grid.reflect, count),
			Arrays.copyOf(grid.scatter, count),
			Arrays.copyOf(grid.high, count),
			Arrays.copyOf(grid.materialId, count),
			List.copyOf(grid.materials),
			grid.sizeX, grid.sizeY, grid.sizeZ,
			grid.originX, grid.originY, grid.originZ);
	}

	private static Map<String, Integer> buildMaterialHistogram(
		AcousticVoxelGrid grid) {
		Map<String, Integer> counts = new TreeMap<>();
		int count = cellCount(grid);
		for (int i = 0; i < count; i++) {
			if (grid.solid[i] == 0) {
				continue;
			}
			int id = grid.materialId[i];
			String name;
			if (id < 0 || id >= grid.materials.size()
				|| grid.materials.get(id) == null) {
				name = "<unassigned>";
			} else {
				AcousticMaterial material = grid.materials.get(id);
				name = material.name() == null ? "<null>" : material.name();
			}
			counts.merge(name, 1, Integer::sum);
		}
		return Collections.unmodifiableMap(counts);
	}

	private static String computeFingerprint(AcousticVoxelGrid grid,
											 AcousticListener listener,
											 List<AcousticSpeaker> speakers) {
		MessageDigest digest = sha256();
		ByteBuffer buffer = ByteBuffer.allocate(HASH_CHUNK * Float.BYTES)
			.order(ByteOrder.LITTLE_ENDIAN);
		updateString(digest, "cinema-acoustic-scene-truth");
		updateInt(digest, buffer, SCHEMA_VERSION);
		updateInt(digest, buffer, grid.sizeX);
		updateInt(digest, buffer, grid.sizeY);
		updateInt(digest, buffer, grid.sizeZ);
		updateFloat(digest, buffer, grid.originX);
		updateFloat(digest, buffer, grid.originY);
		updateFloat(digest, buffer, grid.originZ);
		int count = cellCount(grid);
		digest.update(grid.solid, 0, count);
		updateFloatArray(digest, buffer, grid.reflect, count);
		updateFloatArray(digest, buffer, grid.scatter, count);
		updateFloatArray(digest, buffer, grid.high, count);
		updateIntArray(digest, buffer, grid.materialId, count);
		updateInt(digest, buffer, grid.materials.size());
		for (AcousticMaterial material : grid.materials) {
			if (material == null) {
				updateString(digest, "<null>");
				continue;
			}
			updateString(digest, material.name());
			updateDouble(digest, buffer, material.low());
			updateDouble(digest, buffer, material.mid());
			updateDouble(digest, buffer, material.high());
			updateDouble(digest, buffer, material.scatteringLow());
			updateDouble(digest, buffer, material.scatteringMid());
			updateDouble(digest, buffer, material.scatteringHigh());
		}
		updateVec3(digest, buffer, listener.eye());
		updateVec3(digest, buffer, listener.look());
		updateVec3(digest, buffer, listener.up());
		List<AcousticSpeaker> ordered = new ArrayList<>(speakers);
		ordered.sort(Comparator
			.comparingLong((AcousticSpeaker speaker) ->
				speaker.blockPos() == null ? Long.MIN_VALUE
					: speaker.blockPos().asLong())
			.thenComparingInt(speaker -> speaker.role() == null ? -1
				: speaker.role().ordinal())
			.thenComparingInt(speaker -> speaker.type() == null ? -1
				: speaker.type().ordinal())
			.thenComparing(speaker -> speaker.profileId() == null
				? "" : speaker.profileId()));
		updateInt(digest, buffer, ordered.size());
		for (AcousticSpeaker speaker : ordered) {
			updateLong(digest, buffer,
				speaker.blockPos() == null ? Long.MIN_VALUE
					: speaker.blockPos().asLong());
			updateInt(digest, buffer, speaker.role() == null ? -1
				: speaker.role().ordinal());
			updateInt(digest, buffer, speaker.type() == null ? -1
				: speaker.type().ordinal());
			updateVec3(digest, buffer, speaker.position());
			updateVec3(digest, buffer, speaker.forward());
			updateFloat(digest, buffer, speaker.yawDegrees());
			updateDouble(digest, buffer, speaker.levelDb());
			updateString(digest, speaker.profileId());
			SpeakerDataRegistry.SpeakerSettings settings = speaker.settings();
			updateInt(digest, buffer, settings == null ? 0 : 1);
			if (settings != null) {
				updateString(digest, settings.profileId());
				updateDouble(digest, buffer, settings.lowHz());
				updateDouble(digest, buffer, settings.highHz());
				updateDouble(digest, buffer, settings.gainDb());
			}
		}
		return HexFormat.of().formatHex(digest.digest());
	}

	private static MessageDigest sha256() {
		try {
			return MessageDigest.getInstance("SHA-256");
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 unavailable", e);
		}
	}

	private static void updateString(MessageDigest digest, String value) {
		String text = value == null ? "" : value;
		byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
		digest.update((byte) (bytes.length >>> 24));
		digest.update((byte) (bytes.length >>> 16));
		digest.update((byte) (bytes.length >>> 8));
		digest.update((byte) bytes.length);
		digest.update(bytes);
	}

	private static void updateInt(MessageDigest digest, ByteBuffer buffer,
								  int value) {
		buffer.clear();
		buffer.putInt(value);
		buffer.flip();
		digest.update(buffer);
	}

	private static void updateLong(MessageDigest digest, ByteBuffer buffer,
								   long value) {
		buffer.clear();
		buffer.putLong(value);
		buffer.flip();
		digest.update(buffer);
	}

	private static void updateFloat(MessageDigest digest, ByteBuffer buffer,
									float value) {
		buffer.clear();
		buffer.putInt(Float.floatToIntBits(value));
		buffer.flip();
		digest.update(buffer);
	}

	private static void updateDouble(MessageDigest digest, ByteBuffer buffer,
									 double value) {
		buffer.clear();
		buffer.putLong(Double.doubleToLongBits(value));
		buffer.flip();
		digest.update(buffer);
	}

	private static void updateVec3(MessageDigest digest, ByteBuffer buffer,
								   Vec3 value) {
		if (value == null) {
			updateDouble(digest, buffer, Double.NaN);
			updateDouble(digest, buffer, Double.NaN);
			updateDouble(digest, buffer, Double.NaN);
			return;
		}
		updateDouble(digest, buffer, value.x);
		updateDouble(digest, buffer, value.y);
		updateDouble(digest, buffer, value.z);
	}

	private static void updateFloatArray(MessageDigest digest, ByteBuffer buffer,
										 float[] values, int count) {
		int chunk = buffer.capacity() / Float.BYTES;
		for (int offset = 0; offset < count; offset += chunk) {
			int n = Math.min(chunk, count - offset);
			buffer.clear();
			for (int i = 0; i < n; i++) {
				buffer.putInt(Float.floatToIntBits(values[offset + i]));
			}
			buffer.flip();
			digest.update(buffer);
		}
	}

	private static void updateIntArray(MessageDigest digest, ByteBuffer buffer,
									   int[] values, int count) {
		int chunk = buffer.capacity() / Integer.BYTES;
		for (int offset = 0; offset < count; offset += chunk) {
			int n = Math.min(chunk, count - offset);
			buffer.clear();
			for (int i = 0; i < n; i++) {
				buffer.putInt(values[offset + i]);
			}
			buffer.flip();
			digest.update(buffer);
		}
	}
}
