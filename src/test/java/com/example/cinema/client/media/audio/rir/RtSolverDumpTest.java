package com.example.cinema.client.media.audio.rir;

import com.example.cinema.client.media.audio.acoustics.geometry.AcousticVoxelGrid;
import com.example.cinema.client.media.audio.acoustics.room.AcousticMaterial;
import com.example.cinema.client.media.audio.dsp.CudaRayTracer;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RtSolverDumpTest {
	private static final int MAGIC = 0x52543131;

	@TempDir
	Path tempDir;

	@Test
	void roundTripsGridSpeakersAndConfig() throws Exception {
		AcousticVoxelGrid grid = sampleGrid();
		Path dir = tempDir.resolve("dumps");
		float[][] positions = {
			{13.0f, 3.0f, 5.0f},
			{14.0f, 3.0f, 6.0f},
			{15.0f, 3.0f, 7.0f}
		};
		int[] channels = {0, 2, 4};
		float[] gains = {0.8f, 0.5f, 0.25f};
		float[] airAlpha = {0.02f, 0.03f, 0.04f};
		RtSolverDump.write(dir, grid, new Vec3(12.0, 1.5, 4.25),
			positions, channels, gains, 32, 4, 2, 3, 20.0f, 0.5f,
			airAlpha);

		RtSolverDump.Input input =
			RtSolverDump.read(dir.resolve("rt-input.bin"));
		assertEquals(12.0f, input.listenerX());
		assertEquals(1.5f, input.listenerY());
		assertEquals(4.25f, input.listenerZ());
		assertEquals(32, input.rays());
		assertEquals(4, input.bounces());
		assertEquals(2, input.passes());
		assertEquals(3, input.minOrder());
		assertEquals(20.0f, input.maxDistanceMeters());
		assertEquals(0.5f, input.metersPerBlock());
		assertArrayEquals(airAlpha, input.airAlpha());
		assertEquals(3, input.speakers().size());
		for (int i = 0; i < positions.length; i++) {
			CudaRayTracer.Speaker speaker = input.speakers().get(i);
			assertEquals(positions[i][0], speaker.x());
			assertEquals(positions[i][1], speaker.y());
			assertEquals(positions[i][2], speaker.z());
			assertEquals(channels[i], speaker.channel());
			assertEquals(gains[i], speaker.gain());
		}

		AcousticVoxelGrid readGrid = input.grid();
		assertEquals(2, readGrid.sizeX);
		assertEquals(2, readGrid.sizeY);
		assertEquals(2, readGrid.sizeZ);
		assertEquals(10.5f, readGrid.originX);
		assertEquals(-2.25f, readGrid.originY);
		assertEquals(3.75f, readGrid.originZ);
		assertArrayEquals(grid.solid, readGrid.solid);
		assertArrayEquals(grid.reflect, readGrid.reflect);
		assertArrayEquals(grid.scatter, readGrid.scatter);
		assertArrayEquals(grid.high, readGrid.high);
		assertArrayEquals(grid.materialId, readGrid.materialId);
		assertEquals(1, readGrid.materials.size());
		AcousticMaterial material = readGrid.materials.get(0);
		assertEquals("wood", material.name());
		assertEquals(0.1, material.low());
		assertEquals(0.2, material.mid());
		assertEquals(0.3, material.high());
		assertEquals(0.4, material.scatteringLow());
		assertEquals(0.5, material.scatteringMid());
		assertEquals(0.6, material.scatteringHigh());
	}

	@Test
	void roundTripsMissingOptionalDataAndNormalizesOutputPath()
		throws Exception {
		Path dir = tempDir.resolve("nested").resolve("..").resolve("out");
		RtSolverDump.write(dir, unitGrid(), new Vec3(1.0, 2.0, 3.0),
			null, null, null, 8, 2, 1, 0, 10.0f, 1.0f, null);
		Path target = tempDir.resolve("out").resolve("rt-input.bin");
		assertTrue(Files.exists(target));
		RtSolverDump.Input input = RtSolverDump.read(target);
		assertEquals(0, input.speakers().size());
		assertEquals(0, input.airAlpha().length);
		assertArrayEquals(new byte[]{1}, input.grid().solid);
		assertArrayEquals(new float[]{0.5f}, input.grid().reflect);
		assertArrayEquals(new float[]{0.2f}, input.grid().scatter);
		assertArrayEquals(new float[]{0.4f}, input.grid().high);
		assertArrayEquals(new int[]{-1}, input.grid().materialId);

		Path skipped = tempDir.resolve("skipped");
		RtSolverDump.write(skipped, null, Vec3.ZERO, null, null, null,
			8, 2, 1, 0, 10.0f, 1.0f, null);
		RtSolverDump.write(skipped, unitGrid(), null, null, null, null,
			8, 2, 1, 0, 10.0f, 1.0f, null);
		assertTrue(Files.notExists(skipped.resolve("rt-input.bin")));
	}

	@Test
	void inputRejectsInvalidGridMaterialSpeakerAndConfig() {
		AcousticVoxelGrid grid = unitGrid();
		AcousticMaterial material = validMaterial();
		List<CudaRayTracer.Speaker> speakers = validSpeakers();
		assertThrows(IllegalArgumentException.class,
			() -> new RtSolverDump.Input(null, 0, 0, 0, speakers,
				8, 2, 1, 0, 10.0f, 1.0f, null));
		AcousticVoxelGrid longArrays = AcousticVoxelGrid.of(
			new byte[2], new float[2], new float[2], new float[2],
			new int[2], List.of(), 1, 1, 1, 0, 0, 0);
		assertThrows(IllegalArgumentException.class,
			() -> newInput(longArrays, speakers, 8, 2, 1, 0, 10, 1, null));
		assertThrows(IllegalArgumentException.class,
			() -> newInput(gridWith(Float.NaN, 0, 0, 0, List.of()),
				speakers, 8, 2, 1, 0, 10, 1, null));
		assertThrows(IllegalArgumentException.class,
			() -> newInput(gridWith(0, Float.POSITIVE_INFINITY, 0, 0,
				List.of()), speakers, 8, 2, 1, 0, 10, 1, null));
		assertThrows(IllegalArgumentException.class,
			() -> newInput(gridWith(0, 0, Float.NaN, 0, List.of()),
				speakers, 8, 2, 1, 0, 10, 1, null));
		assertThrows(IllegalArgumentException.class,
			() -> newInput(gridWith(0, 0, 0, Float.NaN, List.of()),
				speakers, 8, 2, 1, 0, 10, 1, null));
		assertThrows(IllegalArgumentException.class,
			() -> newInput(gridWith(0, 0, 0, 0,
				Arrays.asList((AcousticMaterial) null)), speakers,
				8, 2, 1, 0, 10, 1, null));
		assertThrows(IllegalArgumentException.class,
			() -> newInput(gridWith(0, 0, 0, 0,
				List.of(new AcousticMaterial("  ", 0.1, 0.2, 0.3, 0.4))),
				speakers, 8, 2, 1, 0, 10, 1, null));
		assertThrows(IllegalArgumentException.class,
			() -> newInput(gridWith(0, 0, 0, 0,
				Collections.nCopies(4_097, material)), speakers,
				8, 2, 1, 0, 10, 1, null));

		assertThrows(IllegalArgumentException.class,
			() -> new RtSolverDump.Input(grid, Float.NaN, 0, 0, speakers,
				8, 2, 1, 0, 10.0f, 1.0f, null));
		assertThrows(IllegalArgumentException.class,
			() -> newInput(grid, null, 8, 2, 1, 0, 10, 1, null));
		assertThrows(IllegalArgumentException.class,
			() -> newInput(grid,
				Arrays.asList((CudaRayTracer.Speaker) null),
				8, 2, 1, 0, 10, 1, null));
		assertThrows(IllegalArgumentException.class,
			() -> newInput(grid, Collections.nCopies(4_097,
				speakers.get(0)), 8, 2, 1, 0, 10, 1, null));
		assertThrows(IllegalArgumentException.class,
			() -> newInput(grid, List.of(new CudaRayTracer.Speaker(
				Float.NaN, 0, 0, 0, 1.0f)), 8, 2, 1, 0, 10, 1, null));
		assertThrows(IllegalArgumentException.class,
			() -> newInput(grid, List.of(new CudaRayTracer.Speaker(
				0, 0, 0, 0, Float.POSITIVE_INFINITY)),
				8, 2, 1, 0, 10, 1, null));

		int[] badRays = {0, -1, 1_000_001};
		for (int rays : badRays) {
			assertThrows(IllegalArgumentException.class,
				() -> newInput(grid, speakers, rays, 2, 1, 0, 10, 1,
					null));
		}
		int[] badBounces = {0, 65};
		for (int bounces : badBounces) {
			assertThrows(IllegalArgumentException.class,
				() -> newInput(grid, speakers, 8, bounces, 1, 0, 10, 1,
					null));
		}
		int[] badPasses = {0, 1_025};
		for (int passes : badPasses) {
			assertThrows(IllegalArgumentException.class,
				() -> newInput(grid, speakers, 8, 2, passes, 0, 10, 1,
					null));
		}
		int[] badOrders = {-1, 65};
		for (int order : badOrders) {
			assertThrows(IllegalArgumentException.class,
				() -> newInput(grid, speakers, 8, 2, 1, order, 10, 1,
					null));
		}
		assertThrows(IllegalArgumentException.class,
			() -> newInput(grid, speakers, 8, 2, 1, 0, 0, 1, null));
		assertThrows(IllegalArgumentException.class,
			() -> newInput(grid, speakers, 8, 2, 1, 0, Float.NaN, 1,
				null));
		assertThrows(IllegalArgumentException.class,
			() -> newInput(grid, speakers, 8, 2, 1, 0, 10, 0, null));
		assertThrows(IllegalArgumentException.class,
			() -> newInput(grid, speakers, 8, 2, 1, 0, 10,
				Float.POSITIVE_INFINITY, null));
		assertThrows(IllegalArgumentException.class,
			() -> newInput(grid, speakers, 1_000_000, 9, 1, 0, 10, 1,
				null));
		assertThrows(IllegalArgumentException.class,
			() -> newInput(grid, speakers, 8, 2, 1, 0, 10, 1,
				new float[65]));
		assertThrows(IllegalArgumentException.class,
			() -> newInput(grid, speakers, 8, 2, 1, 0, 10, 1,
				new float[]{Float.NaN}));

		float[] air = {0.1f};
		RtSolverDump.Input valid = newInput(grid, speakers, 8, 2, 1, 0,
			10, 1, air);
		air[0] = 0.9f;
		assertEquals(0.1f, valid.airAlpha()[0]);
	}

	@Test
	void writeRejectsInvalidInputsAsIOException() {
		AcousticVoxelGrid grid = unitGrid();
		Vec3 listener = new Vec3(1.0, 2.0, 3.0);
		assertThrows(IOException.class, () -> RtSolverDump.write(null,
			grid, listener, null, null, null, 8, 2, 1, 0, 10, 1, null));
		assertThrows(IOException.class, () -> RtSolverDump.write(tempDir,
			gridWith(Float.NaN, 0, 0, 0, List.of()), listener,
			null, null, null, 8, 2, 1, 0, 10, 1, null));
		assertThrows(IOException.class, () -> RtSolverDump.write(tempDir,
			gridWith(0, Float.POSITIVE_INFINITY, 0, 0, List.of()),
			listener, null, null, null, 8, 2, 1, 0, 10, 1, null));
		assertThrows(IOException.class, () -> RtSolverDump.write(tempDir,
			gridWith(0, 0, Float.NaN, 0, List.of()), listener,
			null, null, null, 8, 2, 1, 0, 10, 1, null));
		assertThrows(IOException.class, () -> RtSolverDump.write(tempDir,
			grid, new Vec3(Double.NaN, 0, 0), null, null, null,
			8, 2, 1, 0, 10, 1, null));
		assertThrows(IOException.class, () -> RtSolverDump.write(tempDir,
			grid, new Vec3(1.0e300, 0, 0), null, null, null,
			8, 2, 1, 0, 10, 1, null));
		assertThrows(IOException.class, () -> RtSolverDump.write(tempDir,
			grid, listener, new float[][]{{1, 2}}, null, null,
			8, 2, 1, 0, 10, 1, null));
		assertThrows(IOException.class, () -> RtSolverDump.write(tempDir,
			grid, listener, new float[][]{{Float.NaN, 0, 0}}, null, null,
			8, 2, 1, 0, 10, 1, null));
		assertThrows(IOException.class, () -> RtSolverDump.write(tempDir,
			grid, listener, new float[4_097][], null, null,
			8, 2, 1, 0, 10, 1, null));
		assertThrows(IOException.class, () -> RtSolverDump.write(tempDir,
			grid, listener, null, null, null, 0, 2, 1, 0, 10, 1, null));
		assertThrows(IOException.class, () -> RtSolverDump.write(tempDir,
			grid, listener, null, null, null, 8, 2, 1, 0, 10, 1,
			new float[]{Float.NaN}));
		assertThrows(IOException.class, () -> RtSolverDump.write(tempDir,
			grid, listener, null, null, null, 8, 2, 1, 0, 10, 1,
			new float[65]));
	}

	@Test
	void readRejectsUnknownTruncatedAndMalformedGrid() throws Exception {
		assertThrows(IOException.class, () -> RtSolverDump.read(null));
		assertThrows(IOException.class, () -> RtSolverDump.read(
			tempDir.resolve("missing.bin")));
		assertThrows(IOException.class, () -> RtSolverDump.read(
			raw("truncated.bin", out -> out.write(new byte[]{1, 2, 3}))));
		assertThrows(IOException.class, () -> RtSolverDump.read(
			raw("bad-magic.bin", out -> out.writeInt(0x12345678))));
		assertThrows(IOException.class, () -> RtSolverDump.read(
			raw("zero-dim.bin", out -> writeHeader(out, 0, 1, 1))));
		assertThrows(IOException.class, () -> RtSolverDump.read(
			raw("huge-grid.bin", out -> writeHeader(out, 2_000, 2_000,
				2_000))));
		assertThrows(IOException.class, () -> RtSolverDump.read(
			raw("negative-solid.bin", out -> {
				writeHeader(out, 1, 1, 1);
				out.writeFloat(0); out.writeFloat(0); out.writeFloat(0);
				out.writeInt(-1);
			})));
		assertThrows(IOException.class, () -> RtSolverDump.read(
			raw("short-solid.bin", out -> {
				writeHeader(out, 1, 1, 1);
				out.writeFloat(0); out.writeFloat(0); out.writeFloat(0);
				out.writeInt(0);
			})));
		assertThrows(IOException.class, () -> RtSolverDump.read(
			raw("nan-origin.bin", out -> {
				writeHeader(out, 1, 1, 1);
				out.writeFloat(Float.NaN);
			})));
		assertThrows(IOException.class, () -> RtSolverDump.read(
			raw("nan-reflect.bin",
				out -> writeRawGridArrays(out, Float.NaN))));
		assertThrows(IOException.class, () -> RtSolverDump.read(
			raw("inf-scatter.bin", out -> {
				writeHeader(out, 1, 1, 1);
				out.writeFloat(0); out.writeFloat(0); out.writeFloat(0);
				out.writeInt(1); out.write((byte) 0);
				out.writeInt(1); out.writeFloat(0);
				out.writeInt(1); out.writeFloat(Float.POSITIVE_INFINITY);
			})));
	}

	@Test
	void readRejectsMalformedMaterialsListenerSpeakersAndConfig()
		throws Exception {
		assertThrows(IOException.class, () -> RtSolverDump.read(
			raw("negative-materials.bin", out -> {
				writeRawGridArrays(out, 0);
				out.writeInt(-1);
			})));
		assertThrows(IOException.class, () -> RtSolverDump.read(
			raw("many-materials.bin", out -> {
				writeRawGridArrays(out, 0);
				out.writeInt(4_097);
			})));
		assertThrows(IOException.class, () -> RtSolverDump.read(
			raw("blank-material.bin", out -> {
				writeRawGridArrays(out, 0);
				out.writeInt(1);
				out.writeUTF("  ");
			})));
		assertThrows(IOException.class, () -> RtSolverDump.read(
			raw("nan-material.bin", out -> {
				writeRawGridArrays(out, 0);
				out.writeInt(1);
				out.writeUTF("wall");
				out.writeDouble(Double.NaN);
			})));
		assertThrows(IOException.class, () -> RtSolverDump.read(
			raw("nan-listener.bin", out -> {
				writeRawGridArrays(out, 0);
				out.writeInt(0);
				out.writeFloat(Float.NaN);
			})));
		assertThrows(IOException.class, () -> RtSolverDump.read(
			raw("negative-speakers.bin", out -> {
				writeRawThroughListener(out);
				out.writeInt(-1);
			})));
		assertThrows(IOException.class, () -> RtSolverDump.read(
			raw("nan-speaker.bin", out -> {
				writeRawThroughListener(out);
				out.writeInt(1);
				out.writeFloat(0); out.writeFloat(0); out.writeFloat(0);
				out.writeInt(0);
				out.writeFloat(Float.NaN);
			})));
		assertThrows(IOException.class, () -> RtSolverDump.read(
			raw("invalid-rays.bin", out -> {
				writeRawConfig(out, 0, 2, 1, 10, 1, 0);
			})));
		assertThrows(IOException.class, () -> RtSolverDump.read(
			raw("slot-overflow.bin", out -> {
				writeRawConfig(out, 1_000_000, 9, 1, 10, 1, 0);
			})));
		assertThrows(IOException.class, () -> RtSolverDump.read(
			raw("negative-air.bin", out -> {
				writeRawConfig(out, 8, 2, 1, 10, 1, -1);
			})));
		assertThrows(IOException.class, () -> RtSolverDump.read(
			raw("many-air.bin", out -> {
				writeRawConfig(out, 8, 2, 1, 10, 1, 65);
			})));
		assertThrows(IOException.class, () -> RtSolverDump.read(
			raw("nan-air.bin", out -> {
				writeRawThroughSpeakers(out);
				writeRawConfigFields(out, 8, 2, 1, 10, 1);
				out.writeInt(1);
				out.writeFloat(Float.NaN);
			})));
	}

	private static void writeHeader(DataOutputStream out, int sizeX,
									int sizeY, int sizeZ) throws IOException {
		out.writeInt(MAGIC);
		out.writeInt(sizeX);
		out.writeInt(sizeY);
		out.writeInt(sizeZ);
	}

	private static void writeRawGridArrays(DataOutputStream out,
										   float reflectValue)
		throws IOException {
		writeHeader(out, 1, 1, 1);
		out.writeFloat(0.0f);
		out.writeFloat(0.0f);
		out.writeFloat(0.0f);
		out.writeInt(1);
		out.write((byte) 0);
		out.writeInt(1);
		out.writeFloat(reflectValue);
		out.writeInt(1);
		out.writeFloat(0.0f);
		out.writeInt(1);
		out.writeFloat(0.0f);
		out.writeInt(1);
		out.writeInt(-1);
	}

	private static void writeRawThroughListener(DataOutputStream out)
		throws IOException {
		writeRawGridArrays(out, 0.0f);
		out.writeInt(0);
		out.writeFloat(0.0f);
		out.writeFloat(0.0f);
		out.writeFloat(0.0f);
	}

	private static void writeRawThroughSpeakers(DataOutputStream out)
		throws IOException {
		writeRawThroughListener(out);
		out.writeInt(0);
	}

	private static void writeRawConfig(DataOutputStream out, int rays,
									   int bounces, int passes,
									   float maxDistance, float metersPerBlock,
									   int airCount) throws IOException {
		writeRawThroughSpeakers(out);
		writeRawConfigFields(out, rays, bounces, passes, maxDistance,
			metersPerBlock);
		out.writeInt(airCount);
	}

	private static void writeRawConfigFields(DataOutputStream out, int rays,
											 int bounces, int passes,
											 float maxDistance,
											 float metersPerBlock)
		throws IOException {
		out.writeInt(rays);
		out.writeInt(bounces);
		out.writeInt(passes);
		out.writeInt(0);
		out.writeFloat(maxDistance);
		out.writeFloat(metersPerBlock);
	}

	private Path raw(String name, RawWriter writer) throws IOException {
		Path file = tempDir.resolve(name);
		try (DataOutputStream out = new DataOutputStream(
			Files.newOutputStream(file))) {
			writer.write(out);
		}
		return file;
	}

	@FunctionalInterface
	private interface RawWriter {
		void write(DataOutputStream out) throws IOException;
	}

	private static AcousticMaterial validMaterial() {
		return new AcousticMaterial("wood", 0.1, 0.2, 0.3, 0.4, 0.5, 0.6);
	}

	private static AcousticVoxelGrid unitGrid() {
		return gridWith(0.5f, 0.2f, 0.4f, 0.0f,
			List.of(validMaterial()));
	}

	private static AcousticVoxelGrid sampleGrid() {
		byte[] solid = {1, 0, 0, 0, 0, 0, 0, 0};
		float[] reflect = {0.8f, 0, 0, 0, 0, 0, 0, 0};
		float[] scatter = {0.3f, 0, 0, 0, 0, 0, 0, 0};
		float[] high = {0.6f, 0, 0, 0, 0, 0, 0, 0};
		int[] materialId = {0, -1, -1, -1, -1, -1, -1, -1};
		return AcousticVoxelGrid.of(solid, reflect, scatter, high,
			materialId, List.of(validMaterial()), 2, 2, 2,
			10.5f, -2.25f, 3.75f);
	}

	private static AcousticVoxelGrid gridWith(float reflect, float scatter,
											  float high, float originX,
											  List<AcousticMaterial> materials) {
		return AcousticVoxelGrid.of(new byte[]{1},
			new float[]{reflect}, new float[]{scatter}, new float[]{high},
			new int[]{-1}, materials, 1, 1, 1, originX, 0.0f, 0.0f);
	}

	private static List<CudaRayTracer.Speaker> validSpeakers() {
		return List.of(new CudaRayTracer.Speaker(1.0f, 2.0f, 3.0f,
			0, 0.8f));
	}

	private static RtSolverDump.Input newInput(AcousticVoxelGrid grid,
											   List<CudaRayTracer.Speaker> speakers,
											   int rays, int bounces,
											   int passes, int minOrder,
											   float maxDistance,
											   float metersPerBlock,
											   float[] airAlpha) {
		return new RtSolverDump.Input(grid, 1.0f, 2.0f, 3.0f, speakers,
			rays, bounces, passes, minOrder, maxDistance, metersPerBlock,
			airAlpha);
	}
}
