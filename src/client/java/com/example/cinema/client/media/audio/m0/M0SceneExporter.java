package com.example.cinema.client.media.audio.m0;

import com.example.cinema.CinemaLog;
import com.example.cinema.block.entity.SpeakerRole;
import com.example.cinema.client.media.AvReceiverPlayback;
import com.example.cinema.client.media.AvReceiverPlaybackManager;
import com.example.cinema.client.media.audio.AcousticScale;
import com.example.cinema.client.media.audio.acoustics.geometry.AcousticVoxelGrid;
import com.example.cinema.client.media.audio.acoustics.room.AcousticMaterial;
import com.example.cinema.client.media.audio.acoustics.room.AcousticRoom;
import com.example.cinema.client.media.audio.acoustics.scene.AcousticScene;
import com.example.cinema.client.media.audio.acoustics.scene.AcousticSpeaker;
import com.example.cinema.client.media.audio.acoustics.scene.RoomAcousticSnapshot;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.phys.Vec3;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * M0 export: captures the current client room as a reproducible bundle for
 * the PFFDTD validation run.
 *
 * <p>Output lives under {@code <game>/cinema-m0/<name>-<stamp>/}:
 * <ul>
 *     <li>{@code voxels.bin} - raw voxel snapshot (material ids, scale);</li>
 *     <li>{@code scene.json} - listener, speakers, room, material table;</li>
 *     <li>{@code pffdtd/model.json} - triangle model in PFFDTD's export schema;</li>
 *     <li>{@code pffdtd/materials.json} - 11-octave absorption for the fitter;</li>
 *     <li>{@code README.txt} - how to run the offline chain.</li>
 * </ul>
 *
 * <p>This is diagnostic-only. It never touches the audio engine, and it does
 * not change any runtime state beyond the normal acoustic scene refresh.
 */
public final class M0SceneExporter {
	/** Same order PFFDTD's {@code fit_to_Sabs_oct_11} expects. */
	public static final double[] OCTAVE_CENTRES_HZ = {
		16.0, 31.5, 63.0, 125.0, 250.0, 500.0, 1_000.0, 2_000.0,
		4_000.0, 8_000.0, 16_000.0
	};
	/**
	 * The mod's three bands are documented as low = 125/250 Hz, mid = 500/1k,
	 * high = 2k/4k. The 11-octave expansion keeps that mapping and
	 * extrapolates the edge bands to 16 Hz and 16 kHz.
	 */
	private static final int LOW_BANDS = 5;
	private static final int MID_BANDS = 2;
	private static final int HIGH_BANDS = 4;
	private static final int MAX_NAME_LENGTH = 40;
	/**
	 * Temporary M0 workaround: only speakers within this distance of the active
	 * receiver belong to the exported room. RoomDetector scans 48 m and can pick
	 * up another cinema; the real fix is multi-plane room detection.
	 */
	private static final double SPEAKER_CLUSTER_RADIUS = 32.0;
	private static final DateTimeFormatter STAMP =
		DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

	private M0SceneExporter() {
	}

	public record Result(Path directory, int sizeX, int sizeY, int sizeZ,
						 int solidCells, int quads, int vertices,
						 int speakers, List<String> materials) {
	}

	public static Result export(Minecraft client, String name, int margin)
		throws IOException {
		if (client == null || client.level == null || client.player == null) {
			throw new IOException("no client world/player");
		}
		long start = System.nanoTime();
		RoomAcousticSnapshot snapshot = AcousticScene.refresh(client);
		if (snapshot == null) {
			throw new IOException("room detection returned no snapshot");
		}
		ClientLevel level = client.level;
		Vec3 eye = snapshot.listener().eye();
		AvReceiverPlayback playback = nearestPlayback(eye);
		Vec3 anchor = playback == null
			? eye : Vec3.atCenterOf(playback.receiverPos());
		List<AcousticSpeaker> speakers = new ArrayList<>();
		for (AcousticSpeaker speaker : snapshot.speakers()) {
			if (speaker.role() != SpeakerRole.NONE
				&& speaker.position().distanceToSqr(anchor)
				<= SPEAKER_CLUSTER_RADIUS * SPEAKER_CLUSTER_RADIUS) {
				speakers.add(speaker);
			}
		}
		speakers.sort(Comparator.comparingInt(speaker -> speaker.role().ordinal()));
		if (speakers.isEmpty()) {
			throw new IOException("no speakers assigned to the receiver; "
				+ "wire at least one speaker before exporting");
		}
		int[] bounds = bounds(snapshot, level, margin, speakers);
		long cells = (long) (bounds[3] - bounds[0] + 1)
			* (bounds[4] - bounds[1] + 1) * (bounds[5] - bounds[2] + 1);
		if (cells <= 0 || cells > AcousticVoxelGrid.MAX_CELLS) {
			throw new IOException("voxel box too large: " + cells + " cells ("
				+ (bounds[3] - bounds[0] + 1) + "x"
				+ (bounds[4] - bounds[1] + 1) + "x"
				+ (bounds[5] - bounds[2] + 1)
				+ "); reduce margin or select a smaller room");
		}
		AcousticVoxelGrid grid = AcousticVoxelGrid.from(level, bounds[0],
			bounds[1], bounds[2], bounds[3], bounds[4], bounds[5]);
		int screenCells = screenCellCount(grid);
		grid = openScreens(grid);
		int solid = 0;
		for (byte value : grid.solid) {
			if (value != 0) {
				solid++;
			}
		}
		double scale = AcousticScale.metersPerBlock();
		List<PffdtdModelBuilder.Point> sources = new ArrayList<>();
		for (AcousticSpeaker speaker : speakers) {
			sources.add(new PffdtdModelBuilder.Point(speaker.position().x,
				speaker.position().y, speaker.position().z,
				speaker.role().label()));
		}
		List<PffdtdModelBuilder.Point> receivers = List.of(
			new PffdtdModelBuilder.Point(eye.x, eye.y, eye.z, "listener"));
		PffdtdModelBuilder.Built model =
			PffdtdModelBuilder.build(grid, scale, sources, receivers);
		if (model.quads() == 0) {
			throw new IOException("no solid/air interfaces inside the voxel box; "
				+ "increase margin or stand inside the room");
		}
		if (snapshot.room() == null || !snapshot.room().valid()) {
			CinemaLog.warn(CinemaLog.ACOUSTICS,
				"m0 export: room detection is invalid ({}); the export uses "
					+ "listener/speaker bounds only",
				snapshot.room() == null ? "no room"
					: snapshot.room().fallbackReason());
		}

		Path directory = createDirectory(name);
		Files.createDirectories(directory.resolve("pffdtd"));
		writeVoxels(directory.resolve("voxels.bin"), grid, scale);
		writeScene(directory.resolve("scene.json"), snapshot, grid, bounds,
			margin, scale, speakers, model.materials());
		Files.writeString(directory.resolve("pffdtd").resolve("model.json"),
			pretty(model.json()), StandardCharsets.UTF_8);
		Files.writeString(directory.resolve("pffdtd").resolve("materials.json"),
			pretty(materialsJson(grid)), StandardCharsets.UTF_8);
		Files.writeString(directory.resolve("README.txt"), readme(),
			StandardCharsets.UTF_8);
		CinemaLog.info(CinemaLog.ACOUSTICS,
			"m0 export: cells={}x{}x{} solid={} quads={} vertices={} "
				+ "airCells={} screenCells={} speakers={} materials={} "
				+ "elapsed={} ms dir={}",
			grid.sizeX, grid.sizeY, grid.sizeZ, solid, model.quads(),
			model.vertices(), model.roomAirCells(), screenCells,
			speakers.size(), model.materials().size(),
			(System.nanoTime() - start) / 1_000_000L, directory);
		return new Result(directory, grid.sizeX, grid.sizeY, grid.sizeZ, solid,
			model.quads(), model.vertices(), speakers.size(),
			model.materials());
	}

	/**
	 * Inclusive voxel bounds around the listener and the receiver-local
	 * speakers. The detected room box is deliberately not used: multi-plane
	 * rooms make that box unstable (see ROOM-DETECTION-MULTIPLANE.md). M0 uses
	 * the voxel snapshot as geometry truth and only needs enough margin to
	 * include the walls around the listener/speakers.
	 */
	static int[] bounds(RoomAcousticSnapshot snapshot, ClientLevel level,
						int margin, List<AcousticSpeaker> speakers) {
		int safeMargin = Math.max(0, Math.min(32, margin));
		Vec3 eye = snapshot.listener().eye();
		double minX = eye.x;
		double maxX = eye.x;
		double minY = eye.y;
		double maxY = eye.y;
		double minZ = eye.z;
		double maxZ = eye.z;
		for (AcousticSpeaker speaker : speakers) {
			if (speaker.role() == SpeakerRole.NONE) {
				continue;
			}
			Vec3 position = speaker.position();
			minX = Math.min(minX, position.x);
			maxX = Math.max(maxX, position.x);
			minY = Math.min(minY, position.y);
			maxY = Math.max(maxY, position.y);
			minZ = Math.min(minZ, position.z);
			maxZ = Math.max(maxZ, position.z);
		}
		int x0 = (int) Math.floor(minX) - safeMargin;
		int x1 = (int) Math.ceil(maxX) + safeMargin;
		int z0 = (int) Math.floor(minZ) - safeMargin;
		int z1 = (int) Math.ceil(maxZ) + safeMargin;
		int y0 = Math.max(level.getMinBuildHeight(),
			(int) Math.floor(minY) - safeMargin);
		int y1 = Math.min(level.getMaxBuildHeight() - 1,
			(int) Math.ceil(maxY) + safeMargin);
		if (x1 < x0 || y1 < y0 || z1 < z0) {
			throw new IllegalArgumentException("empty voxel box");
		}
		return new int[]{x0, y0, z0, x1, y1, z1};
	}

	private static AvReceiverPlayback nearestPlayback(Vec3 eye) {
		List<AvReceiverPlayback> playbacks = AvReceiverPlaybackManager.playbacks();
		AvReceiverPlayback best = null;
		double bestDistance = Double.MAX_VALUE;
		for (AvReceiverPlayback playback : playbacks) {
			if (playback == null) {
				continue;
			}
			double distance = Vec3.atCenterOf(playback.receiverPos())
				.distanceToSqr(eye);
			if (distance < bestDistance) {
				bestDistance = distance;
				best = playback;
			}
		}
		return best;
	}

	private static Path createDirectory(String name) throws IOException {
		String safe = name == null ? "" : name.replaceAll("[^A-Za-z0-9_-]", "_");
		if (safe.isBlank()) {
			safe = "room";
		}
		if (safe.length() > MAX_NAME_LENGTH) {
			safe = safe.substring(0, MAX_NAME_LENGTH);
		}
		Path root = FabricLoader.getInstance().getGameDir().resolve("cinema-m0");
		Files.createDirectories(root);
		Path directory = root.resolve(safe + "-"
			+ LocalDateTime.now().format(STAMP));
		int suffix = 2;
		while (Files.exists(directory)) {
			directory = root.resolve(safe + "-"
				+ LocalDateTime.now().format(STAMP) + "-" + suffix);
			suffix++;
		}
		return directory;
	}

	/**
	 * M0 treats the projection screen as acoustically transparent so front
	 * speakers placed behind it connect to the room air. The screen surface is
	 * therefore removed from the wave model; the current engine already treats
	 * it as transparent for the direct path.
	 */
	static AcousticVoxelGrid openScreens(AcousticVoxelGrid grid) {
		boolean[] screens = new boolean[grid.materials.size()];
		boolean any = false;
		for (int id = 0; id < grid.materials.size(); id++) {
			AcousticMaterial material = grid.materials.get(id);
			if (material != null && "screen".equalsIgnoreCase(material.name())) {
				screens[id] = true;
				any = true;
			}
		}
		if (!any) {
			return grid;
		}
		byte[] solid = grid.solid.clone();
		float[] reflect = grid.reflect.clone();
		float[] scatter = grid.scatter.clone();
		float[] high = grid.high.clone();
		int[] materialId = grid.materialId.clone();
		for (int index = 0; index < materialId.length; index++) {
			int id = materialId[index];
			if (id < 0 || id >= screens.length || !screens[id]) {
				continue;
			}
			solid[index] = 0;
			reflect[index] = 0.0f;
			scatter[index] = 0.0f;
			high[index] = 0.0f;
			materialId[index] = -1;
		}
		return AcousticVoxelGrid.of(solid, reflect, scatter, high, materialId,
			grid.materials, grid.sizeX, grid.sizeY, grid.sizeZ,
			grid.originX, grid.originY, grid.originZ);
	}

	static int screenCellCount(AcousticVoxelGrid grid) {
		int count = 0;
		for (int id : grid.materialId) {
			if (id >= 0 && id < grid.materials.size()) {
				AcousticMaterial material = grid.materials.get(id);
				if (material != null
					&& "screen".equalsIgnoreCase(material.name())) {
					count++;
				}
			}
		}
		return count;
	}

	static void writeVoxels(Path file, AcousticVoxelGrid grid,
							double scale) throws IOException {
		try (DataOutputStream out = new DataOutputStream(
			new BufferedOutputStream(Files.newOutputStream(file)))) {
			out.writeBytes("CM0V");
			out.writeInt(1);
			out.writeInt(grid.sizeX);
			out.writeInt(grid.sizeY);
			out.writeInt(grid.sizeZ);
			out.writeInt(Math.round(grid.originX));
			out.writeInt(Math.round(grid.originY));
			out.writeInt(Math.round(grid.originZ));
			out.writeFloat((float) scale);
			out.writeInt(grid.materials.size());
			for (int id = 0; id < grid.materials.size(); id++) {
				AcousticMaterial material = grid.materials.get(id);
				byte[] bytes = (material == null ? "material_" + id
					: material.name()).getBytes(StandardCharsets.UTF_8);
				out.writeShort(bytes.length);
				out.write(bytes);
			}
			// int16 per cell: -1 air, otherwise index into the material list.
			for (int id : grid.materialId) {
				out.writeShort(id);
			}
		}
	}

	private static void writeScene(Path file, RoomAcousticSnapshot snapshot,
								   AcousticVoxelGrid grid, int[] bounds,
								   int margin, double scale,
								   List<AcousticSpeaker> speakers,
								   List<String> usedMaterials) throws IOException {
		JsonObject root = new JsonObject();
		root.addProperty("format", "cinema-m0-scene/1");
		root.addProperty("created", LocalDateTime.now().toString());
		root.addProperty("metersPerBlock", scale);
		JsonObject gridJson = new JsonObject();
		JsonArray size = new JsonArray();
		size.add(grid.sizeX);
		size.add(grid.sizeY);
		size.add(grid.sizeZ);
		gridJson.add("size", size);
		JsonArray origin = new JsonArray();
		origin.add(bounds[0]);
		origin.add(bounds[1]);
		origin.add(bounds[2]);
		gridJson.add("originBlocks", origin);
		gridJson.addProperty("margin", margin);
		gridJson.addProperty("cellOrder", "index = (z * sizeY + y) * sizeX + x");
		root.add("grid", gridJson);

		JsonObject listener = new JsonObject();
		listener.add("eyeBlocks", vec(snapshot.listener().eye()));
		listener.add("look", vec(snapshot.listener().look()));
		listener.add("up", vec(snapshot.listener().up()));
		root.add("listener", listener);

		AcousticRoom room = snapshot.room();
		JsonObject roomJson = new JsonObject();
		roomJson.addProperty("valid", room != null && room.valid());
		if (room != null) {
			roomJson.addProperty("fallbackReason", room.fallbackReason());
			if (room.min() != null && room.max() != null) {
				roomJson.add("minBlocks", vec(room.min()));
				roomJson.add("maxBlocks", vec(room.max()));
			}
			roomJson.addProperty("rt60LowSeconds", room.rt60LowMeters());
			roomJson.addProperty("rt60MidSeconds", room.rt60MidMeters());
			roomJson.addProperty("rt60HighSeconds", room.rt60HighMeters());
			roomJson.addProperty("schroederHz", room.schroederHz());
			roomJson.addProperty("fillComplete", room.fillComplete());
		}
		root.add("room", roomJson);

		JsonArray speakerArray = new JsonArray();
		for (AcousticSpeaker speaker : speakers) {
			JsonObject entry = new JsonObject();
			entry.addProperty("role", speaker.role().label());
			entry.addProperty("channel", speaker.role().ordinal() - 1);
			entry.addProperty("type", speaker.type().id());
			entry.add("positionBlocks", vec(speaker.position()));
			entry.add("forward", vec(speaker.forward()));
			entry.addProperty("yawDegrees", speaker.yawDegrees());
			entry.addProperty("levelDb", speaker.levelDb());
			entry.addProperty("profileId", speaker.profileId());
			speakerArray.add(entry);
		}
		root.add("speakers", speakerArray);

		JsonArray materialArray = new JsonArray();
		for (AcousticMaterial material : grid.materials) {
			JsonObject entry = new JsonObject();
			String name = material == null ? "material" : material.name();
			entry.addProperty("name", name);
			entry.addProperty("low", material == null ? 0.0 : material.low());
			entry.addProperty("mid", material == null ? 0.0 : material.mid());
			entry.addProperty("high", material == null ? 0.0 : material.high());
			JsonArray scattering = new JsonArray();
			scattering.add(material == null ? 0.0 : material.scatteringLow());
			scattering.add(material == null ? 0.0 : material.scatteringMid());
			scattering.add(material == null ? 0.0 : material.scatteringHigh());
			entry.add("scattering", scattering);
			entry.addProperty("usedInMesh", usedMaterials.contains(name));
			materialArray.add(entry);
		}
		root.add("materials", materialArray);
		root.addProperty("voxels", "voxels.bin");
		root.addProperty("pffdtdModel", "pffdtd/model.json");
		Files.writeString(file, pretty(root), StandardCharsets.UTF_8);
	}

	private static JsonObject materialsJson(AcousticVoxelGrid grid) {
		JsonObject root = new JsonObject();
		root.addProperty("note",
			"11 octave-band Sabine absorption derived from the mod's "
				+ "low/mid/high bands (low <=250 Hz, mid 500-1k, high >=2k).");
		JsonArray frequencies = new JsonArray();
		for (double frequency : OCTAVE_CENTRES_HZ) {
			frequencies.add(frequency);
		}
		root.add("frequenciesHz", frequencies);
		JsonObject materials = new JsonObject();
		for (AcousticMaterial material : grid.materials) {
			if (material == null) {
				continue;
			}
			JsonObject entry = new JsonObject();
			JsonArray absorption = new JsonArray();
			for (double value : absorption11(material)) {
				absorption.add(value);
			}
			entry.add("absorption11", absorption);
			entry.addProperty("low", material.low());
			entry.addProperty("mid", material.mid());
			entry.addProperty("high", material.high());
			materials.add(material.name(), entry);
		}
		root.add("materials", materials);
		return root;
	}

	static double[] absorption11(AcousticMaterial material) {
		double low = material == null ? 0.0 : material.low();
		double mid = material == null ? 0.0 : material.mid();
		double high = material == null ? 0.0 : material.high();
		double[] values = new double[OCTAVE_CENTRES_HZ.length];
		for (int i = 0; i < values.length; i++) {
			if (i < LOW_BANDS) {
				values[i] = low;
			} else if (i < LOW_BANDS + MID_BANDS) {
				values[i] = mid;
			} else {
				values[i] = high;
			}
		}
		if (LOW_BANDS + MID_BANDS + HIGH_BANDS != values.length) {
			throw new IllegalStateException("band split does not fill 11 bands");
		}
		return values;
	}

	private static JsonArray vec(Vec3 value) {
		JsonArray array = new JsonArray();
		array.add(value.x);
		array.add(value.y);
		array.add(value.z);
		return array;
	}

	private static String pretty(JsonObject json) {
		return new GsonBuilder().setPrettyPrinting().create().toJson(json);
	}

	private static String readme() {
		return String.join("\n",
			"Cinema M0 bundle",
			"================",
			"",
			"This folder is a read-only capture of one Minecraft room for the",
			"offline PFFDTD validation described in",
			"docs/acoustics/stages/M0-PFFDTD-VALIDATION.md.",
			"",
			"  voxels.bin          raw voxel grid (CM0V v1)",
			"  scene.json          listener, speakers, room, 3-band materials",
			"  pffdtd/model.json   triangle model in PFFDTD's export schema",
			"  pffdtd/materials.json  11-octave absorption for the material fitter",
			"",
			"Next steps (run on the Linux/CUDA machine that has PFFDTD):",
			"",
			"  python3 tools/m0/m0_pffdtd.py --bundle <this folder> \\",
			"      --pffdtd <PFFDTD checkout> --fmax 800 --ppw 5 --duration 2.5",
			"",
			"  # then run the engine binary printed by the script, for example",
			"  # <PFFDTD>/c_cuda/fdtd_main_gpu_single.x",
			"",
			"  python3 tools/m0/assemble.py --bundle <this folder> \\",
			"      --fdtd <this folder>/sim/src1/R001_out_normalised.wav \\",
			"      --measured <game>/cinema-ir/ir-YYYYMMDD-HHMMSS.wav \\",
			"      --fc 800 --out <this folder>/hybrid",
			"",
			"All coordinates in scene.json are Minecraft blocks; model.json and",
			"the material exchange use metres (metersPerBlock is in scene.json).",
			"");
	}
}
