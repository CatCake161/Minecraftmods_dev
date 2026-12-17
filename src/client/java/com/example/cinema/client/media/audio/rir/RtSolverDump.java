package com.example.cinema.client.media.audio.rir;

import com.example.cinema.client.media.audio.acoustics.geometry.AcousticVoxelGrid;
import com.example.cinema.client.media.audio.acoustics.room.AcousticMaterial;
import com.example.cinema.client.media.audio.dsp.CudaRayTracer;
import net.minecraft.world.phys.Vec3;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Dumps the CUDA RT solver input (voxel grid, listener, speakers, ray config)
 * so bounces/rays can be re-run offline without Minecraft.
 */
public final class RtSolverDump {
	private static final int MAGIC = 0x52543131; // RT11
	private static final int MAX_MATERIALS = 4_096;
	private static final int MAX_SPEAKERS = 4_096;
	private static final int MAX_RAYS = 1_000_000;
	private static final int MAX_BOUNCES = 64;
	private static final int MAX_PASSES = 1_024;
	private static final int MAX_MIN_ORDER = 64;
	private static final int MAX_AIR_ALPHA = 64;
	private static final long MAX_SLOTS = 8_000_000L;
	private static final int MAX_MATERIAL_NAME = 1_024;

	private RtSolverDump() {
	}

	public record Input(AcousticVoxelGrid grid, float listenerX,
						float listenerY, float listenerZ,
						List<CudaRayTracer.Speaker> speakers, int rays,
						int bounces, int passes, int minOrder,
						float maxDistanceMeters, float metersPerBlock,
						float[] airAlpha) {
		public Input {
			if (grid == null) {
				throw new IllegalArgumentException("grid must not be null");
			}
			validateGrid(grid);
			if (!Float.isFinite(listenerX) || !Float.isFinite(listenerY)
				|| !Float.isFinite(listenerZ)) {
				throw new IllegalArgumentException("listener must be finite");
			}
			if (speakers == null || speakers.size() > MAX_SPEAKERS) {
				throw new IllegalArgumentException("invalid speakers");
			}
			for (CudaRayTracer.Speaker speaker : speakers) {
				validateSpeaker(speaker);
			}
			validateConfig(rays, bounces, passes, minOrder,
				maxDistanceMeters, metersPerBlock);
			airAlpha = airAlpha == null ? new float[0] : airAlpha.clone();
			if (airAlpha.length > MAX_AIR_ALPHA) {
				throw new IllegalArgumentException("airAlpha too long");
			}
			for (float value : airAlpha) {
				if (!Float.isFinite(value)) {
					throw new IllegalArgumentException(
						"airAlpha must be finite");
				}
			}
			speakers = List.copyOf(speakers);
		}
	}

	public static void write(Path directory, AcousticVoxelGrid grid,
							 Vec3 listener, float[][] positions,
							 int[] channels, float[] gains, int rays,
							 int bounces, int passes, int minOrder,
							 float maxDistanceMeters, float metersPerBlock,
							 float[] airAlpha) throws IOException {
		if (grid == null || listener == null) {
			return;
		}
		Input input;
		try {
			if (!Double.isFinite(listener.x)
				|| !Double.isFinite(listener.y)
				|| !Double.isFinite(listener.z)) {
				throw new IllegalArgumentException(
					"listener must be finite");
			}
			float listenerX = (float) listener.x;
			float listenerY = (float) listener.y;
			float listenerZ = (float) listener.z;
			if (!Float.isFinite(listenerX) || !Float.isFinite(listenerY)
				|| !Float.isFinite(listenerZ)) {
				throw new IllegalArgumentException(
					"listener is outside float range");
			}
			int count = positions == null ? 0 : positions.length;
			if (count > MAX_SPEAKERS) {
				throw new IllegalArgumentException("too many speakers");
			}
			List<CudaRayTracer.Speaker> speakers =
				new ArrayList<>(count);
			for (int i = 0; i < count; i++) {
				float[] position = positions[i];
				float x = 0.0f;
				float y = 0.0f;
				float z = 0.0f;
				if (position != null) {
					if (position.length < 3) {
						throw new IllegalArgumentException(
							"speaker position needs 3 coordinates");
					}
					x = position[0];
					y = position[1];
					z = position[2];
				}
				int channel = channels != null && i < channels.length
					? channels[i] : i;
				float gain = gains != null && i < gains.length
					? gains[i] : 1.0f;
				speakers.add(new CudaRayTracer.Speaker(x, y, z,
					channel, gain));
			}
			input = new Input(grid, listenerX, listenerY, listenerZ,
				speakers, rays, bounces, passes, minOrder,
				maxDistanceMeters, metersPerBlock, airAlpha);
		} catch (IllegalArgumentException e) {
			throw new IOException("invalid RT solver dump input: "
				+ e.getMessage(), e);
		}
		Path target = outputPath(directory, "rt-input.bin");
		Files.createDirectories(target.getParent());
		try (DataOutputStream out = new DataOutputStream(
			new BufferedOutputStream(Files.newOutputStream(target)))) {
			out.writeInt(MAGIC);
			out.writeInt(grid.sizeX);
			out.writeInt(grid.sizeY);
			out.writeInt(grid.sizeZ);
			out.writeFloat(grid.originX);
			out.writeFloat(grid.originY);
			out.writeFloat(grid.originZ);
			writeBytes(out, grid.solid);
			writeFloats(out, grid.reflect);
			writeFloats(out, grid.scatter);
			writeFloats(out, grid.high);
			writeInts(out, grid.materialId);
			List<AcousticMaterial> materials = grid.materials == null
				? List.of() : grid.materials;
			out.writeInt(materials.size());
			for (AcousticMaterial material : materials) {
				out.writeUTF(material.name());
				out.writeDouble(material.low());
				out.writeDouble(material.mid());
				out.writeDouble(material.high());
				out.writeDouble(material.scatteringLow());
				out.writeDouble(material.scatteringMid());
				out.writeDouble(material.scatteringHigh());
			}
			out.writeFloat(input.listenerX());
			out.writeFloat(input.listenerY());
			out.writeFloat(input.listenerZ());
			out.writeInt(input.speakers().size());
			for (CudaRayTracer.Speaker speaker : input.speakers()) {
				out.writeFloat(speaker.x());
				out.writeFloat(speaker.y());
				out.writeFloat(speaker.z());
				out.writeInt(speaker.channel());
				out.writeFloat(speaker.gain());
			}
			out.writeInt(input.rays());
			out.writeInt(input.bounces());
			out.writeInt(input.passes());
			out.writeInt(input.minOrder());
			out.writeFloat(input.maxDistanceMeters());
			out.writeFloat(input.metersPerBlock());
			writeFloats(out, input.airAlpha());
		}
	}

	public static Input read(Path file) throws IOException {
		if (file == null) {
			throw new IOException("RT solver dump path must not be null");
		}
		try (DataInputStream in = new DataInputStream(
			new BufferedInputStream(Files.newInputStream(file)))) {
			if (in.readInt() != MAGIC) {
				throw new IOException("not a Cinema RT input dump");
			}
			int sizeX = in.readInt();
			int sizeY = in.readInt();
			int sizeZ = in.readInt();
			int cells;
			try {
				cells = gridCells(sizeX, sizeY, sizeZ);
			} catch (IllegalArgumentException e) {
				throw new IOException("invalid voxel grid dimensions", e);
			}
			float originX = readFiniteFloat(in, "originX");
			float originY = readFiniteFloat(in, "originY");
			float originZ = readFiniteFloat(in, "originZ");
			byte[] solid = readBytes(in, cells);
			float[] reflect = readFloats(in, cells, "reflect");
			float[] scatter = readFloats(in, cells, "scatter");
			float[] high = readFloats(in, cells, "high");
			int[] materialId = readInts(in, cells);
			int materialCount = readCount(in, MAX_MATERIALS, "materials");
			List<AcousticMaterial> materials =
				new ArrayList<>(materialCount);
			for (int i = 0; i < materialCount; i++) {
				String name = in.readUTF();
				if (name.isBlank() || name.length() > MAX_MATERIAL_NAME) {
					throw new IOException("invalid material name");
				}
				double low = readFiniteDouble(in, "material low");
				double mid = readFiniteDouble(in, "material mid");
				double highValue = readFiniteDouble(in, "material high");
				double scatterLow = readFiniteDouble(in,
					"material scattering low");
				double scatterMid = readFiniteDouble(in,
					"material scattering mid");
				double scatterHigh = readFiniteDouble(in,
					"material scattering high");
				materials.add(new AcousticMaterial(name, low, mid,
					highValue, scatterLow, scatterMid, scatterHigh));
			}
			AcousticVoxelGrid grid = AcousticVoxelGrid.of(solid, reflect,
				scatter, high, materialId, materials, sizeX, sizeY, sizeZ,
				originX, originY, originZ);
			float lx = readFiniteFloat(in, "listenerX");
			float ly = readFiniteFloat(in, "listenerY");
			float lz = readFiniteFloat(in, "listenerZ");
			int speakers = readCount(in, MAX_SPEAKERS, "speakers");
			List<CudaRayTracer.Speaker> speakerList =
				new ArrayList<>(speakers);
			for (int i = 0; i < speakers; i++) {
				float x = readFiniteFloat(in, "speaker x");
				float y = readFiniteFloat(in, "speaker y");
				float z = readFiniteFloat(in, "speaker z");
				int channel = in.readInt();
				float gain = readFiniteFloat(in, "speaker gain");
				speakerList.add(new CudaRayTracer.Speaker(x, y, z,
					channel, gain));
			}
			int rays = in.readInt();
			int bounces = in.readInt();
			int passes = in.readInt();
			int minOrder = in.readInt();
			float maxDistance = readFiniteFloat(in, "maxDistanceMeters");
			float metersPerBlock = readFiniteFloat(in, "metersPerBlock");
			float[] airAlpha = readFiniteFloats(in, MAX_AIR_ALPHA,
				"airAlpha");
			try {
				return new Input(grid, lx, ly, lz,
					List.copyOf(speakerList), rays, bounces, passes,
					minOrder, maxDistance, metersPerBlock, airAlpha);
			} catch (IllegalArgumentException e) {
				throw new IOException("invalid RT solver dump: "
					+ e.getMessage(), e);
			}
		}
	}

	private static Path outputPath(Path directory, String name)
		throws IOException {
		if (directory == null) {
			throw new IOException("dump directory must not be null");
		}
		Path root = directory.toAbsolutePath().normalize();
		Path target = root.resolve(name).normalize();
		if (!target.startsWith(root) || target.equals(root)) {
			throw new IOException("dump path escapes its directory");
		}
		return target;
	}

	private static void validateGrid(AcousticVoxelGrid grid) {
		int cells = gridCells(grid.sizeX, grid.sizeY, grid.sizeZ);
		if (grid.solid == null || grid.solid.length != cells
			|| grid.reflect == null || grid.reflect.length != cells
			|| grid.scatter == null || grid.scatter.length != cells
			|| grid.high == null || grid.high.length != cells
			|| grid.materialId == null || grid.materialId.length != cells) {
			throw new IllegalArgumentException(
				"voxel grid arrays must match cell count");
		}
		if (!Float.isFinite(grid.originX) || !Float.isFinite(grid.originY)
			|| !Float.isFinite(grid.originZ)) {
			throw new IllegalArgumentException("voxel origin must be finite");
		}
		for (float value : grid.reflect) {
			if (!Float.isFinite(value)) {
				throw new IllegalArgumentException(
					"voxel reflect must be finite");
			}
		}
		for (float value : grid.scatter) {
			if (!Float.isFinite(value)) {
				throw new IllegalArgumentException(
					"voxel scatter must be finite");
			}
		}
		for (float value : grid.high) {
			if (!Float.isFinite(value)) {
				throw new IllegalArgumentException(
					"voxel high must be finite");
			}
		}
		List<AcousticMaterial> materials = grid.materials == null
			? List.of() : grid.materials;
		if (materials.size() > MAX_MATERIALS) {
			throw new IllegalArgumentException("too many materials");
		}
		for (AcousticMaterial material : materials) {
			if (material == null) {
				throw new IllegalArgumentException(
					"material must not be null");
			}
			String name = material.name();
			if (name == null || name.isBlank()
				|| name.length() > MAX_MATERIAL_NAME) {
				throw new IllegalArgumentException("invalid material name");
			}
			if (!Double.isFinite(material.low())
				|| !Double.isFinite(material.mid())
				|| !Double.isFinite(material.high())
				|| !Double.isFinite(material.scatteringLow())
				|| !Double.isFinite(material.scatteringMid())
				|| !Double.isFinite(material.scatteringHigh())) {
				throw new IllegalArgumentException(
					"material coefficients must be finite");
			}
		}
	}

	private static int gridCells(int sizeX, int sizeY, int sizeZ) {
		if (sizeX <= 0 || sizeY <= 0 || sizeZ <= 0) {
			throw new IllegalArgumentException("invalid grid dimensions");
		}
		long cells = (long) sizeX * sizeY * sizeZ;
		if (cells > AcousticVoxelGrid.MAX_CELLS) {
			throw new IllegalArgumentException("voxel grid too large: "
				+ cells);
		}
		return (int) cells;
	}

	private static void validateSpeaker(CudaRayTracer.Speaker speaker) {
		if (speaker == null) {
			throw new IllegalArgumentException("speaker must not be null");
		}
		if (!Float.isFinite(speaker.x()) || !Float.isFinite(speaker.y())
			|| !Float.isFinite(speaker.z())
			|| !Float.isFinite(speaker.gain())) {
			throw new IllegalArgumentException(
				"speaker coordinates/gain must be finite");
		}
	}

	private static void validateConfig(int rays, int bounces, int passes,
									   int minOrder, float maxDistanceMeters,
									   float metersPerBlock) {
		if (rays <= 0 || rays > MAX_RAYS) {
			throw new IllegalArgumentException("invalid rays: " + rays);
		}
		if (bounces <= 0 || bounces > MAX_BOUNCES) {
			throw new IllegalArgumentException("invalid bounces: " + bounces);
		}
		if (passes <= 0 || passes > MAX_PASSES) {
			throw new IllegalArgumentException("invalid passes: " + passes);
		}
		if (minOrder < 0 || minOrder > MAX_MIN_ORDER) {
			throw new IllegalArgumentException("invalid minOrder: "
				+ minOrder);
		}
		if ((long) rays * bounces > MAX_SLOTS) {
			throw new IllegalArgumentException("too many ray slots");
		}
		if (!Float.isFinite(maxDistanceMeters)
			|| !(maxDistanceMeters > 0.0f)) {
			throw new IllegalArgumentException(
				"maxDistanceMeters must be positive and finite");
		}
		if (!Float.isFinite(metersPerBlock) || !(metersPerBlock > 0.0f)) {
			throw new IllegalArgumentException(
				"metersPerBlock must be positive and finite");
		}
	}

	private static int readCount(DataInputStream in, int max, String label)
		throws IOException {
		int count = in.readInt();
		if (count < 0 || count > max) {
			throw new IOException("invalid " + label + " count: " + count);
		}
		return count;
	}

	private static float readFiniteFloat(DataInputStream in, String label)
		throws IOException {
		float value = in.readFloat();
		if (!Float.isFinite(value)) {
			throw new IOException("non-finite " + label);
		}
		return value;
	}

	private static double readFiniteDouble(DataInputStream in, String label)
		throws IOException {
		double value = in.readDouble();
		if (!Double.isFinite(value)) {
			throw new IOException("non-finite " + label);
		}
		return value;
	}

	private static void writeBytes(DataOutputStream out, byte[] values)
		throws IOException {
		out.writeInt(values == null ? 0 : values.length);
		if (values != null) {
			out.write(values);
		}
	}

	private static byte[] readBytes(DataInputStream in, int expected)
		throws IOException {
		int count = in.readInt();
		if (count != expected) {
			throw new IOException("invalid byte array length: " + count);
		}
		byte[] values = new byte[count];
		in.readFully(values);
		return values;
	}

	private static void writeInts(DataOutputStream out, int[] values)
		throws IOException {
		out.writeInt(values == null ? 0 : values.length);
		if (values != null) {
			for (int value : values) {
				out.writeInt(value);
			}
		}
	}

	private static int[] readInts(DataInputStream in, int expected)
		throws IOException {
		int count = in.readInt();
		if (count != expected) {
			throw new IOException("invalid int array length: " + count);
		}
		int[] values = new int[count];
		for (int i = 0; i < count; i++) {
			values[i] = in.readInt();
		}
		return values;
	}

	private static void writeFloats(DataOutputStream out, float[] values)
		throws IOException {
		out.writeInt(values == null ? 0 : values.length);
		if (values != null) {
			for (float value : values) {
				out.writeFloat(value);
			}
		}
	}

	private static float[] readFloats(DataInputStream in, int expected,
									  String label) throws IOException {
		int count = in.readInt();
		if (count != expected) {
			throw new IOException("invalid " + label + " array length: "
				+ count);
		}
		float[] values = new float[count];
		for (int i = 0; i < count; i++) {
			values[i] = readFiniteFloat(in, label);
		}
		return values;
	}

	private static float[] readFiniteFloats(DataInputStream in, int max,
											String label) throws IOException {
		int count = readCount(in, max, label);
		float[] values = new float[count];
		for (int i = 0; i < count; i++) {
			values[i] = readFiniteFloat(in, label);
		}
		return values;
	}
}
