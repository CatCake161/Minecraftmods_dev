package com.example.cinema.client.media.audio.rir;

import com.example.cinema.client.media.audio.ir.IrAcousticSnapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.RecordComponent;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LateRirSnapshotDumpTest {
	private static final int MAGIC_V1 = 0x43494E31;
	private static final int MAGIC_V2 = 0x43494E32;
	private static final int RATE = 48_000;
	private static final int MAX_SOURCES = 16_384;
	private static final int MAX_POSITIONS = 65_536;
	private static final int MAX_INDEX_VALUES = 65_536;
	private static final long MAX_TOTAL_FLOATS = 32_000_000L;

	@Test
	void roundTripsSnapshotAndNormalizesOutputPath(@TempDir Path tempDir)
			throws IOException {
		IrAcousticSnapshot snapshot = validSnapshot();
		Path directory = tempDir.resolve("nested").resolve("..")
			.resolve("out");
		LateRirSnapshotDump.write(snapshot, directory);
		Path expected = tempDir.toAbsolutePath().normalize().resolve("out")
			.resolve("snapshot.bin");
		assertTrue(Files.exists(expected));
		IrAcousticSnapshot restored = LateRirSnapshotDump.read(expected);

		assertArrayEquals(snapshot.sourceChannels(),
			restored.sourceChannels());
		assertPositionsEquals(snapshot.positions(), restored.positions());
		assertArrayEquals(snapshot.gains(), restored.gains());
		assertArrayEquals(snapshot.occlusionGains(),
			restored.occlusionGains());
		assertArrayEquals(snapshot.lateSendGains(),
			restored.lateSendGains());
		assertArrayEquals(snapshot.delays(), restored.delays());
		assertEquals(snapshot.wetPointCount(), restored.wetPointCount());
		assertPositionsEquals(snapshot.wetPositions(),
			restored.wetPositions());
		assertArrayEquals(snapshot.wetLfeIndices(),
			restored.wetLfeIndices());
		assertEquals(snapshot.wetGainDb(), restored.wetGainDb());
		assertEquals(snapshot.lateMatrixGainDb(),
			restored.lateMatrixGainDb());
		assertEquals(snapshot.wetEnabled(), restored.wetEnabled());
		assertEquals(snapshot.limiterEnabled(), restored.limiterEnabled());
		assertEquals(snapshot.limiterCeilingDb(),
			restored.limiterCeilingDb());
		assertEquals(snapshot.limiterReleaseSeconds(),
			restored.limiterReleaseSeconds());
		assertEquals(snapshot.masterGain(), restored.masterGain());
		assertEquals(snapshot.masterMuted(), restored.masterMuted());
		assertEquals(snapshot.lowGlobalShift(), restored.lowGlobalShift());
		assertEquals(snapshot.lowGain(), restored.lowGain());
		assertEquals(snapshot.r3CrossoverHz(), restored.r3CrossoverHz());
		assertEquals(snapshot.r3LowEnabled(), restored.r3LowEnabled());
		assertEquals(0, restored.filters().length);
		assertTrue(restored.reflections().isEmpty());
		assertTrue(restored.lateTaps().isEmpty());
		assertEquals(0.0, restored.lateMaxDelaySeconds());
		assertEquals(0.0f, restored.lateMinGain());

		assertSpatialEquals(snapshot.directRir(), restored.directRir());
		assertSpatialEquals(snapshot.lowRir(), restored.lowRir());
		assertEquals("offline-dump", restored.directRir().solverId());
		assertEquals("offline-dump", restored.lowRir().solverId());
		LegacyTapBaker.BakedMatrix expectedMatrix = snapshot.lateMatrix();
		LegacyTapBaker.BakedMatrix actualMatrix = restored.lateMatrix();
		assertEquals(expectedMatrix.sampleRate(), actualMatrix.sampleRate());
		assertEquals(expectedMatrix.outputChannels(),
			actualMatrix.outputChannels());
		assertEquals(expectedMatrix.frames(), actualMatrix.frames());
		for (int input = 0; input < LegacyTapBaker.INPUT_CHANNELS; input++) {
			for (int output = 0; output < expectedMatrix.outputChannels();
				 output++) {
				for (int frame = 0; frame < expectedMatrix.frames();
					 frame++) {
					assertEquals(expectedMatrix.sample(input, output, frame),
						actualMatrix.sample(input, output, frame));
				}
			}
		}
	}

	@Test
	void rejectsNullArguments(@TempDir Path tempDir) {
		assertThrows(IOException.class,
			() -> LateRirSnapshotDump.write(null, tempDir));
		assertThrows(IOException.class,
			() -> LateRirSnapshotDump.write(validSnapshot(), null));
		assertThrows(IOException.class,
			() -> LateRirSnapshotDump.read(null));
		assertThrows(IOException.class,
			() -> LateRirSnapshotDump.read(
				tempDir.resolve("missing.bin")));
	}

	@Test
	void rejectsInvalidSnapshotContentOnWrite(@TempDir Path tempDir)
			throws IOException {
		IrAcousticSnapshot base = validSnapshot();
		assertWriteRejected(tempDir, withComponent(base, "sourceChannels",
			new int[MAX_SOURCES + 1]));
		assertWriteRejected(tempDir, withComponent(base, "positions",
			new float[][]{{Float.NaN, 0.0f, 0.0f}}));
		assertWriteRejected(tempDir, withComponent(base, "gains",
			new float[]{Float.POSITIVE_INFINITY}));
		assertWriteRejected(tempDir, withComponent(base, "occlusionGains",
			new float[]{Float.NaN}));
		assertWriteRejected(tempDir, withComponent(base, "lateSendGains",
			new float[]{Float.NEGATIVE_INFINITY}));
		assertWriteRejected(tempDir, withComponent(base, "delays",
			new float[]{Float.NaN}));
		assertWriteRejected(tempDir, withComponent(base, "wetPositions",
			new float[][]{{Float.NaN, 0.0f, 0.0f}}));
		assertWriteRejected(tempDir, withComponent(base, "wetLfeIndices",
			new int[MAX_INDEX_VALUES + 1]));
		assertWriteRejected(tempDir,
			withComponent(base, "wetGainDb", Double.NaN));
		assertWriteRejected(tempDir,
			withComponent(base, "lateMatrixGainDb",
				Double.POSITIVE_INFINITY));
		assertWriteRejected(tempDir,
			withComponent(base, "limiterCeilingDb", Float.NaN));
		assertWriteRejected(tempDir,
			withComponent(base, "limiterReleaseSeconds",
				Double.NEGATIVE_INFINITY));
		assertWriteRejected(tempDir,
			withComponent(base, "masterGain", Float.POSITIVE_INFINITY));
		assertWriteRejected(tempDir,
			withComponent(base, "lowGain", Float.NaN));
		assertWriteRejected(tempDir,
			withComponent(base, "r3CrossoverHz", Double.NaN));

		SpatialRir badSampleRate = new SpatialRir(1_000_001, 1,
			new float[1][0], 0.0, 0.0, 0L, 0L, "bad");
		assertWriteRejected(tempDir,
			withComponent(base, "directRir", badSampleRate));
		SpatialRir badChannels = new SpatialRir(RATE, 257,
			new float[257][0], 0.0, 0.0, 0L, 0L, "bad");
		assertWriteRejected(tempDir,
			withComponent(base, "lowRir", badChannels));
		assertWriteRejected(tempDir, base.withLowRir(new SpatialRir(RATE, 1,
			new float[][]{{Float.NaN}}, 0.0, 0.0, 0L, 0L, "bad")));
		SpatialRir badDirect = new SpatialRir(RATE, 1,
			new float[][]{{Float.NaN}}, 0.0, 0.0, 0L, 0L, "bad");
		assertWriteRejected(tempDir,
			withComponent(base, "directRir", badDirect));

		float[][][] samples = new float[LegacyTapBaker.INPUT_CHANNELS][1][1];
		samples[2][0][0] = Float.POSITIVE_INFINITY;
		assertWriteRejected(tempDir, base.withLateMatrix(
			LegacyTapBaker.BakedMatrix.of(RATE, samples)));
		float[][][] wide = new float[LegacyTapBaker.INPUT_CHANNELS][257][1];
		assertWriteRejected(tempDir, base.withLateMatrix(
			LegacyTapBaker.BakedMatrix.of(RATE, wide)));
	}

	@Test
	void readsLegacyV1WithoutLateMatrixGain(@TempDir Path tempDir)
			throws IOException {
		Path file = writeRaw(tempDir, "v1.bin", out -> {
			out.writeInt(MAGIC_V1);
			out.writeInt(0); // sourceChannels
			out.writeInt(0); // positions
			out.writeInt(0); // gains
			out.writeInt(0); // occlusionGains
			out.writeInt(0); // lateSendGains
			out.writeInt(0); // delays
			out.writeInt(0); // wetPointCount
			out.writeInt(0); // wetPositions
			out.writeInt(0); // wetLfeIndices
			out.writeDouble(-3.0); // wetGainDb
			// V1 omits lateMatrixGainDb.
			out.writeBoolean(true); // wetEnabled
			out.writeBoolean(false); // limiterEnabled
			out.writeFloat(-0.5f); // limiterCeilingDb
			out.writeDouble(0.08); // limiterReleaseSeconds
			out.writeFloat(1.0f); // masterGain
			out.writeBoolean(false); // masterMuted
			out.writeBoolean(true); // directRir present
			out.writeInt(RATE);
			out.writeInt(1);
			out.writeInt(2);
			out.writeFloat(0.25f);
			out.writeFloat(-0.5f);
			out.writeBoolean(false); // lateMatrix absent
			out.writeBoolean(false); // lowRir absent
			out.writeInt(0);
			out.writeFloat(1.0f);
			out.writeDouble(521.0);
			out.writeBoolean(false);
		});
		IrAcousticSnapshot restored = LateRirSnapshotDump.read(file);
		assertEquals(0.0, restored.lateMatrixGainDb());
		assertEquals(-3.0, restored.wetGainDb());
		assertEquals(-0.5f, restored.limiterCeilingDb());
		assertTrue(restored.wetEnabled());
		assertNull(restored.lateMatrix());
		assertNull(restored.lowRir());
		assertEquals(RATE, restored.directRir().sampleRate());
		assertEquals(1, restored.directRir().channels());
		assertEquals(2, restored.directRir().frames());
		assertEquals(0.25f, restored.directRir().samples()[0][0]);
		assertEquals(-0.5f, restored.directRir().samples()[0][1]);
	}

	@Test
	void rejectsMalformedRawCountsAndEarlyValues(@TempDir Path tempDir)
			throws IOException {
		assertRawRejected(tempDir, "bad-magic.bin",
			out -> out.writeInt(0));
		assertRawRejected(tempDir, "truncated.bin",
			out -> out.writeInt(MAGIC_V2));
		assertRawRejected(tempDir, "negative-sources.bin", out -> {
			out.writeInt(MAGIC_V2);
			out.writeInt(-1);
		});
		assertRawRejected(tempDir, "huge-sources.bin", out -> {
			out.writeInt(MAGIC_V2);
			out.writeInt(MAX_SOURCES + 1);
		});
		assertRawRejected(tempDir, "negative-positions.bin", out -> {
			out.writeInt(MAGIC_V2);
			out.writeInt(0);
			out.writeInt(-1);
		});
		assertRawRejected(tempDir, "huge-positions.bin", out -> {
			out.writeInt(MAGIC_V2);
			out.writeInt(0);
			out.writeInt(MAX_POSITIONS + 1);
		});
		assertRawRejected(tempDir, "wide-position-row.bin", out -> {
			out.writeInt(MAGIC_V2);
			out.writeInt(0);
			out.writeInt(1);
			out.writeInt(65);
		});
		assertRawRejected(tempDir, "nan-position.bin", out -> {
			out.writeInt(MAGIC_V2);
			out.writeInt(0);
			out.writeInt(1);
			out.writeInt(1);
			out.writeFloat(Float.NaN);
		});
		assertRawRejected(tempDir, "negative-gains.bin", out -> {
			out.writeInt(MAGIC_V2);
			out.writeInt(0);
			out.writeInt(0);
			out.writeInt(-1);
		});
		assertRawRejected(tempDir, "nan-gain.bin", out -> {
			out.writeInt(MAGIC_V2);
			out.writeInt(0);
			out.writeInt(0);
			out.writeInt(1);
			out.writeFloat(Float.NaN);
		});
		assertRawRejected(tempDir, "negative-occlusion.bin", out -> {
			out.writeInt(MAGIC_V2);
			out.writeInt(0);
			out.writeInt(0);
			out.writeInt(0);
			out.writeInt(-1);
		});
		assertRawRejected(tempDir, "huge-late-send.bin", out -> {
			out.writeInt(MAGIC_V2);
			out.writeInt(0);
			out.writeInt(0);
			out.writeInt(0);
			out.writeInt(0);
			out.writeInt(MAX_SOURCES + 1);
		});
		assertRawRejected(tempDir, "nan-delay.bin", out -> {
			out.writeInt(MAGIC_V2);
			out.writeInt(0);
			out.writeInt(0);
			out.writeInt(0);
			out.writeInt(0);
			out.writeInt(0);
			out.writeInt(1);
			out.writeFloat(Float.NaN);
		});
	}

	@Test
	void rejectsMalformedWetPointsAndScalars(@TempDir Path tempDir)
			throws IOException {
		assertRawRejected(tempDir, "negative-wet-count.bin", out -> {
			writeEmptyPrefixBeforeWetCount(out, MAGIC_V2);
			out.writeInt(-1);
		});
		assertRawRejected(tempDir, "huge-wet-count.bin", out -> {
			writeEmptyPrefixBeforeWetCount(out, MAGIC_V2);
			out.writeInt(MAX_POSITIONS + 1);
		});
		assertRawRejected(tempDir, "wet-count-exceeds-rows.bin", out -> {
			writeEmptyPrefixBeforeWetCount(out, MAGIC_V2);
			out.writeInt(2);
			out.writeInt(0);
		});
		assertRawRejected(tempDir, "wide-wet-position.bin", out -> {
			writeEmptyPrefixBeforeWetCount(out, MAGIC_V2);
			out.writeInt(1);
			out.writeInt(1);
			out.writeInt(65);
		});
		assertRawRejected(tempDir, "nan-wet-position.bin", out -> {
			writeEmptyPrefixBeforeWetCount(out, MAGIC_V2);
			out.writeInt(1);
			out.writeInt(1);
			out.writeInt(1);
			out.writeFloat(Float.NaN);
		});
		assertRawRejected(tempDir, "negative-wet-lfe.bin", out -> {
			writeEmptyPrefixBeforeWetCount(out, MAGIC_V2);
			out.writeInt(0);
			out.writeInt(0);
			out.writeInt(-1);
		});
		assertRawRejected(tempDir, "huge-wet-lfe.bin", out -> {
			writeEmptyPrefixBeforeWetCount(out, MAGIC_V2);
			out.writeInt(0);
			out.writeInt(0);
			out.writeInt(MAX_INDEX_VALUES + 1);
		});
		assertRawRejected(tempDir, "nan-wet-gain.bin", out -> {
			writeEmptyPrefixBeforeScalars(out, MAGIC_V2);
			out.writeDouble(Double.NaN);
		});
		assertRawRejected(tempDir, "infinite-matrix-gain.bin", out -> {
			writeEmptyPrefixBeforeScalars(out, MAGIC_V2);
			out.writeDouble(0.0);
			out.writeDouble(Double.POSITIVE_INFINITY);
		});
		assertRawRejected(tempDir, "nan-limiter-ceiling.bin", out -> {
			writeEmptyPrefixBeforeScalars(out, MAGIC_V2);
			out.writeDouble(0.0);
			out.writeDouble(0.0);
			out.writeBoolean(false);
			out.writeBoolean(false);
			out.writeFloat(Float.NaN);
		});
		assertRawRejected(tempDir, "infinite-master-gain.bin", out -> {
			writeEmptyPrefixBeforeScalars(out, MAGIC_V2);
			out.writeDouble(0.0);
			out.writeDouble(0.0);
			out.writeBoolean(false);
			out.writeBoolean(false);
			out.writeFloat(0.0f);
			out.writeDouble(0.08);
			out.writeFloat(Float.POSITIVE_INFINITY);
		});
	}

	@Test
	void rejectsMalformedRawSpatialAndMatrix(@TempDir Path tempDir)
			throws IOException {
		assertRawRejected(tempDir, "direct-zero-rate.bin", out -> {
			writeValidPrefixBeforeSpatial(out);
			out.writeBoolean(true);
			writeSpatialHeader(out, 0, 1, 0);
		});
		assertRawRejected(tempDir, "direct-huge-rate.bin", out -> {
			writeValidPrefixBeforeSpatial(out);
			out.writeBoolean(true);
			writeSpatialHeader(out, 1_000_001, 1, 0);
		});
		assertRawRejected(tempDir, "direct-zero-channels.bin", out -> {
			writeValidPrefixBeforeSpatial(out);
			out.writeBoolean(true);
			writeSpatialHeader(out, RATE, 0, 0);
		});
		assertRawRejected(tempDir, "direct-huge-channels.bin", out -> {
			writeValidPrefixBeforeSpatial(out);
			out.writeBoolean(true);
			writeSpatialHeader(out, RATE, 257, 0);
		});
		assertRawRejected(tempDir, "direct-negative-frames.bin", out -> {
			writeValidPrefixBeforeSpatial(out);
			out.writeBoolean(true);
			writeSpatialHeader(out, RATE, 1, -1);
		});
		assertRawRejected(tempDir, "direct-huge-frames.bin", out -> {
			writeValidPrefixBeforeSpatial(out);
			out.writeBoolean(true);
			writeSpatialHeader(out, RATE, 1, 4_000_001);
		});
		assertRawRejected(tempDir, "direct-too-many-floats.bin", out -> {
			writeValidPrefixBeforeSpatial(out);
			out.writeBoolean(true);
			writeSpatialHeader(out, RATE, 256,
				(int) (MAX_TOTAL_FLOATS / 256 + 1));
		});
		assertRawRejected(tempDir, "direct-nan-sample.bin", out -> {
			writeValidPrefixBeforeSpatial(out);
			out.writeBoolean(true);
			writeSpatialHeader(out, RATE, 1, 1);
			out.writeFloat(Float.NaN);
		});
		assertRawRejected(tempDir, "low-bad-channels.bin", out -> {
			writeValidPrefixBeforeSpatial(out);
			out.writeBoolean(false);
			out.writeBoolean(false);
			out.writeBoolean(true);
			writeSpatialHeader(out, RATE, 257, 0);
		});
		assertRawRejected(tempDir, "matrix-zero-rate.bin", out -> {
			writeValidPrefixBeforeSpatial(out);
			out.writeBoolean(false);
			out.writeBoolean(true);
			out.writeInt(0);
			out.writeInt(1);
			out.writeInt(1);
		});
		assertRawRejected(tempDir, "matrix-zero-frames.bin", out -> {
			writeValidPrefixBeforeSpatial(out);
			out.writeBoolean(false);
			out.writeBoolean(true);
			out.writeInt(RATE);
			out.writeInt(0);
			out.writeInt(1);
		});
		assertRawRejected(tempDir, "matrix-zero-outputs.bin", out -> {
			writeValidPrefixBeforeSpatial(out);
			out.writeBoolean(false);
			out.writeBoolean(true);
			out.writeInt(RATE);
			out.writeInt(1);
			out.writeInt(0);
		});
		assertRawRejected(tempDir, "matrix-huge-outputs.bin", out -> {
			writeValidPrefixBeforeSpatial(out);
			out.writeBoolean(false);
			out.writeBoolean(true);
			out.writeInt(RATE);
			out.writeInt(1);
			out.writeInt(257);
		});
		assertRawRejected(tempDir, "matrix-huge-frames.bin", out -> {
			writeValidPrefixBeforeSpatial(out);
			out.writeBoolean(false);
			out.writeBoolean(true);
			out.writeInt(RATE);
			out.writeInt(4_000_001);
			out.writeInt(1);
		});
		assertRawRejected(tempDir, "matrix-too-many-floats.bin", out -> {
			writeValidPrefixBeforeSpatial(out);
			out.writeBoolean(false);
			out.writeBoolean(true);
			out.writeInt(RATE);
			out.writeInt((int) (MAX_TOTAL_FLOATS / (6 * 256) + 1));
			out.writeInt(256);
		});
		assertRawRejected(tempDir, "matrix-nan-sample.bin", out -> {
			writeValidPrefixBeforeSpatial(out);
			out.writeBoolean(false);
			out.writeBoolean(true);
			out.writeInt(RATE);
			out.writeInt(1);
			out.writeInt(1);
			out.writeFloat(Float.NaN);
		});
		assertRawRejected(tempDir, "nan-low-gain.bin", out -> {
			writeValidPrefixBeforeSpatial(out);
			out.writeBoolean(false);
			out.writeBoolean(false);
			out.writeBoolean(false);
			out.writeInt(0);
			out.writeFloat(Float.NaN);
		});
		assertRawRejected(tempDir, "nan-crossover.bin", out -> {
			writeValidPrefixBeforeSpatial(out);
			out.writeBoolean(false);
			out.writeBoolean(false);
			out.writeBoolean(false);
			out.writeInt(0);
			out.writeFloat(1.0f);
			out.writeDouble(Double.NaN);
		});
	}

	private static IrAcousticSnapshot validSnapshot() {
		float[][] positions = {
			{0.5f, 1.0f, -2.0f},
			{1.5f, 1.0f, 2.5f}
		};
		float[][] wetPositions = {
			{-1.0f, 0.5f, 3.0f},
			{2.0f, 0.5f, -4.0f}
		};
		float[][] directSamples = {
			{0.5f, 0.25f, 0.0f},
			{0.125f, -0.25f, 0.375f}
		};
		SpatialRir direct = new SpatialRir(RATE, 2, directSamples,
			0.0, 0.001, 7L, 8L, "test");
		SpatialRir low = new SpatialRir(RATE, 1,
			new float[][]{{0.1f, -0.2f}}, 0.0, 0.0, 7L, 8L, "low");
		float[][][] matrixSamples =
			new float[LegacyTapBaker.INPUT_CHANNELS][2][3];
		for (int input = 0; input < LegacyTapBaker.INPUT_CHANNELS; input++) {
			for (int output = 0; output < 2; output++) {
				for (int frame = 0; frame < 3; frame++) {
					matrixSamples[input][output][frame] =
						input + output * 0.5f + frame * 0.25f;
				}
			}
		}
		LegacyTapBaker.BakedMatrix matrix =
			LegacyTapBaker.BakedMatrix.of(RATE, matrixSamples);
		return new IrAcousticSnapshot(new int[]{0, 2}, positions,
			new float[]{0.7f, 0.9f}, null,
			new float[]{1.0f, 0.5f}, new float[]{1.0f, 1.0f},
			new float[]{0.0073f, 0.0151f}, null, 1, wetPositions,
			new int[]{0, 3}, null, 0.25, 0.125f, -3.5, -1.25,
			true, true, -0.5f, 0.08, 0.75f, false, direct, matrix, low,
			3, 0.6f, 521.0, true);
	}

	private static IrAcousticSnapshot withComponent(IrAcousticSnapshot base,
			String name, Object value) {
		try {
			RecordComponent[] components =
				IrAcousticSnapshot.class.getRecordComponents();
			Class<?>[] types = new Class<?>[components.length];
			Object[] arguments = new Object[components.length];
			boolean found = false;
			for (int i = 0; i < components.length; i++) {
				types[i] = components[i].getType();
				if (components[i].getName().equals(name)) {
					arguments[i] = value;
					found = true;
				} else {
					arguments[i] = components[i].getAccessor().invoke(base);
				}
			}
			if (!found) {
				throw new IllegalArgumentException("unknown component: "
					+ name);
			}
			Constructor<IrAcousticSnapshot> constructor =
				IrAcousticSnapshot.class.getDeclaredConstructor(types);
			return constructor.newInstance(arguments);
		} catch (ReflectiveOperationException e) {
			throw new AssertionError(e);
		}
	}

	private static void assertWriteRejected(Path tempDir,
			IrAcousticSnapshot snapshot) {
		assertThrows(IOException.class,
			() -> LateRirSnapshotDump.write(snapshot, tempDir));
	}

	private static void assertPositionsEquals(float[][] expected,
			float[][] actual) {
		assertEquals(expected.length, actual.length);
		for (int i = 0; i < expected.length; i++) {
			assertArrayEquals(expected[i], actual[i]);
		}
	}

	private static void assertSpatialEquals(SpatialRir expected,
			SpatialRir actual) {
		assertEquals(expected.sampleRate(), actual.sampleRate());
		assertEquals(expected.channels(), actual.channels());
		assertEquals(expected.frames(), actual.frames());
		assertPositionsEquals(expected.samples(), actual.samples());
	}

	private static Path writeRaw(Path tempDir, String name,
			RawWriter writer) throws IOException {
		Path file = tempDir.resolve(name);
		try (DataOutputStream out = new DataOutputStream(
			new BufferedOutputStream(Files.newOutputStream(file)))) {
			writer.write(out);
		}
		return file;
	}

	private static void assertRawRejected(Path tempDir, String name,
			RawWriter writer) throws IOException {
		Path file = writeRaw(tempDir, name, writer);
		assertThrows(IOException.class,
			() -> LateRirSnapshotDump.read(file));
	}

	private static void writeEmptyPrefixBeforeWetCount(DataOutputStream out,
			int magic) throws IOException {
		out.writeInt(magic);
		out.writeInt(0); // sourceChannels
		out.writeInt(0); // positions
		out.writeInt(0); // gains
		out.writeInt(0); // occlusionGains
		out.writeInt(0); // lateSendGains
		out.writeInt(0); // delays
	}

	private static void writeEmptyPrefixBeforeScalars(DataOutputStream out,
			int magic) throws IOException {
		writeEmptyPrefixBeforeWetCount(out, magic);
		out.writeInt(0); // wetPointCount
		out.writeInt(0); // wetPositions
		out.writeInt(0); // wetLfeIndices
	}

	private static void writeValidPrefixBeforeSpatial(DataOutputStream out)
			throws IOException {
		writeEmptyPrefixBeforeScalars(out, MAGIC_V2);
		out.writeDouble(0.0); // wetGainDb
		out.writeDouble(0.0); // lateMatrixGainDb
		out.writeBoolean(false); // wetEnabled
		out.writeBoolean(false); // limiterEnabled
		out.writeFloat(0.0f); // limiterCeilingDb
		out.writeDouble(0.08); // limiterReleaseSeconds
		out.writeFloat(1.0f); // masterGain
		out.writeBoolean(false); // masterMuted
	}

	private static void writeSpatialHeader(DataOutputStream out, int rate,
			int channels, int frames) throws IOException {
		out.writeInt(rate);
		out.writeInt(channels);
		out.writeInt(frames);
	}

	@FunctionalInterface
	private interface RawWriter {
		void write(DataOutputStream out) throws IOException;
	}
}
