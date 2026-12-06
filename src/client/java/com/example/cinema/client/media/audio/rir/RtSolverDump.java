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

	private RtSolverDump() {
	}

	public record Input(AcousticVoxelGrid grid, float listenerX,
						float listenerY, float listenerZ,
						List<CudaRayTracer.Speaker> speakers, int rays,
						int bounces, int passes, int minOrder,
						float maxDistanceMeters, float metersPerBlock,
						float[] airAlpha) {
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
		Files.createDirectories(directory);
		try (DataOutputStream out = new DataOutputStream(
			new BufferedOutputStream(Files.newOutputStream(
				directory.resolve("rt-input.bin"))))) {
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
			out.writeFloat((float) listener.x);
			out.writeFloat((float) listener.y);
			out.writeFloat((float) listener.z);
			int count = positions == null ? 0 : positions.length;
			out.writeInt(count);
			for (int i = 0; i < count; i++) {
				float[] position = positions[i];
				out.writeFloat(position == null ? 0.0f : position[0]);
				out.writeFloat(position == null ? 0.0f : position[1]);
				out.writeFloat(position == null ? 0.0f : position[2]);
				out.writeInt(channels != null && i < channels.length
					? channels[i] : i);
				out.writeFloat(gains != null && i < gains.length
					? gains[i] : 1.0f);
			}
			out.writeInt(rays);
			out.writeInt(bounces);
			out.writeInt(passes);
			out.writeInt(minOrder);
			out.writeFloat(maxDistanceMeters);
			out.writeFloat(metersPerBlock);
			writeFloats(out, airAlpha);
		}
	}

	public static Input read(Path file) throws IOException {
		try (DataInputStream in = new DataInputStream(
			new BufferedInputStream(Files.newInputStream(file)))) {
			if (in.readInt() != MAGIC) {
				throw new IOException("not a Cinema RT input dump");
			}
			int sizeX = in.readInt();
			int sizeY = in.readInt();
			int sizeZ = in.readInt();
			float originX = in.readFloat();
			float originY = in.readFloat();
			float originZ = in.readFloat();
			byte[] solid = readBytes(in);
			float[] reflect = readFloats(in);
			float[] scatter = readFloats(in);
			float[] high = readFloats(in);
			int[] materialId = readInts(in);
			int materialCount = in.readInt();
			List<AcousticMaterial> materials = new ArrayList<>(materialCount);
			for (int i = 0; i < materialCount; i++) {
				materials.add(new AcousticMaterial(in.readUTF(), in.readDouble(),
					in.readDouble(), in.readDouble(), in.readDouble(),
					in.readDouble(), in.readDouble()));
			}
			AcousticVoxelGrid grid = AcousticVoxelGrid.of(solid, reflect,
				scatter, high, materialId, materials, sizeX, sizeY, sizeZ,
				originX, originY, originZ);
			float lx = in.readFloat();
			float ly = in.readFloat();
			float lz = in.readFloat();
			int speakers = in.readInt();
			List<CudaRayTracer.Speaker> speakerList =
				new ArrayList<>(speakers);
			for (int i = 0; i < speakers; i++) {
				speakerList.add(new CudaRayTracer.Speaker(in.readFloat(),
					in.readFloat(), in.readFloat(), in.readInt(),
					in.readFloat()));
			}
			int rays = in.readInt();
			int bounces = in.readInt();
			int passes = in.readInt();
			int minOrder = in.readInt();
			float maxDistance = in.readFloat();
			float metersPerBlock = in.readFloat();
			float[] airAlpha = readFloats(in);
			return new Input(grid, lx, ly, lz, List.copyOf(speakerList),
				rays, bounces, passes, minOrder, maxDistance, metersPerBlock,
				airAlpha);
		}
	}

	private static void writeBytes(DataOutputStream out, byte[] values)
		throws IOException {
		out.writeInt(values == null ? 0 : values.length);
		if (values != null) {
			out.write(values);
		}
	}

	private static byte[] readBytes(DataInputStream in) throws IOException {
		byte[] values = new byte[in.readInt()];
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

	private static int[] readInts(DataInputStream in) throws IOException {
		int[] values = new int[in.readInt()];
		for (int i = 0; i < values.length; i++) {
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

	private static float[] readFloats(DataInputStream in) throws IOException {
		float[] values = new float[in.readInt()];
		for (int i = 0; i < values.length; i++) {
			values[i] = in.readFloat();
		}
		return values;
	}
}
