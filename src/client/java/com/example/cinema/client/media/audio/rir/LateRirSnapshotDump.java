package com.example.cinema.client.media.audio.rir;

import com.example.cinema.client.media.audio.dsp.MinimumPhaseFir;
import com.example.cinema.client.media.audio.ir.IrAcousticSnapshot;
import com.example.cinema.client.media.audio.playback.ReflectionSource;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Binary snapshot of the complete acoustic state needed to render the listener
 * IR offline: direct RIR, late matrix, low RIR, speaker layout and gains.
 *
 * <p>Written next to {@code taps.txt}/{@code profile.txt} by
 * {@code /cinema_ir dump}; {@link com.example.cinema.client.media.audio.ir
 * .IrAcousticSnapshot} is reconstructed by the offline test.
 */
public final class LateRirSnapshotDump {
	private static final int MAGIC = 0x43494E31; // CIN1
	private static final int MAGIC_V2 = 0x43494E32; // CIN2, adds matrix trim
	private static final int MAX_SAMPLE_RATE = 1_000_000;
	private static final int MAX_CHANNELS = 256;
	private static final int MAX_OUTPUTS = 256;
	private static final int MAX_SOURCES = 16_384;
	private static final int MAX_POSITIONS = 65_536;
	private static final int MAX_POSITION_COORDS = 64;
	private static final int MAX_INDEX_VALUES = 65_536;
	private static final int MAX_FRAMES = 4_000_000;
	private static final long MAX_TOTAL_FLOATS = 32_000_000L;

	private LateRirSnapshotDump() {
	}

	public static void write(IrAcousticSnapshot snapshot, Path directory)
		throws IOException {
		if (snapshot == null) {
			throw new IOException("snapshot must not be null");
		}
		validateSnapshot(snapshot);
		Path target = outputPath(directory, "snapshot.bin");
		Files.createDirectories(target.getParent());
		try (DataOutputStream out = new DataOutputStream(
			new BufferedOutputStream(Files.newOutputStream(target)))) {
			out.writeInt(MAGIC_V2);
			writeInts(out, snapshot.sourceChannels());
			writePositions(out, snapshot.positions());
			writeFloats(out, snapshot.gains());
			writeFloats(out, snapshot.occlusionGains());
			writeFloats(out, snapshot.lateSendGains());
			writeFloats(out, snapshot.delays());
			out.writeInt(snapshot.wetPointCount());
			writePositions(out, snapshot.wetPositions());
			writeInts(out, snapshot.wetLfeIndices());
			out.writeDouble(snapshot.wetGainDb());
			out.writeDouble(snapshot.lateMatrixGainDb());
			out.writeBoolean(snapshot.wetEnabled());
			out.writeBoolean(snapshot.limiterEnabled());
			out.writeFloat(snapshot.limiterCeilingDb());
			out.writeDouble(snapshot.limiterReleaseSeconds());
			out.writeFloat(snapshot.masterGain());
			out.writeBoolean(snapshot.masterMuted());
			writeSpatial(out, snapshot.directRir());
			writeMatrix(out, snapshot.lateMatrix());
			writeSpatial(out, snapshot.lowRir());
			out.writeInt(snapshot.lowGlobalShift());
			out.writeFloat(snapshot.lowGain());
			out.writeDouble(snapshot.r3CrossoverHz());
			out.writeBoolean(snapshot.r3LowEnabled());
		}
	}

	public static IrAcousticSnapshot read(Path file) throws IOException {
		if (file == null) {
			throw new IOException("snapshot dump path must not be null");
		}
		try (DataInputStream in = new DataInputStream(
			new BufferedInputStream(Files.newInputStream(file)))) {
			int magic = in.readInt();
			if (magic != MAGIC && magic != MAGIC_V2) {
				throw new IOException("not a Cinema RIR snapshot");
			}
			int[] sourceChannels = readInts(in, MAX_SOURCES,
				"sourceChannels");
			float[][] positions = readPositions(in, "positions");
			float[] gains = readFiniteFloats(in, MAX_SOURCES, "gains");
			float[] occlusion = readFiniteFloats(in, MAX_SOURCES,
				"occlusionGains");
			float[] lateSend = readFiniteFloats(in, MAX_SOURCES,
				"lateSendGains");
			float[] delays = readFiniteFloats(in, MAX_SOURCES, "delays");
			int wetCount = in.readInt();
			if (wetCount < 0 || wetCount > MAX_POSITIONS) {
				throw new IOException("invalid wetPointCount: " + wetCount);
			}
			float[][] wetPositions = readPositions(in, "wetPositions");
			if (wetCount > wetPositions.length) {
				throw new IOException("wetPointCount exceeds wetPositions");
			}
			int[] wetLfe = readInts(in, MAX_INDEX_VALUES,
				"wetLfeIndices");
			double wetGainDb = readFiniteDouble(in, "wetGainDb");
			double lateMatrixGainDb = magic == MAGIC ? 0.0
				: readFiniteDouble(in, "lateMatrixGainDb");
			boolean wetEnabled = in.readBoolean();
			boolean limiterEnabled = in.readBoolean();
			float limiterCeiling = readFiniteFloat(in, "limiterCeilingDb");
			double limiterRelease = readFiniteDouble(in,
				"limiterReleaseSeconds");
			float masterGain = readFiniteFloat(in, "masterGain");
			boolean masterMuted = in.readBoolean();
			SpatialRir direct = readSpatial(in);
			LegacyTapBaker.BakedMatrix matrix = readMatrix(in);
			SpatialRir low = readSpatial(in);
			int lowShift = in.readInt();
			float lowGain = readFiniteFloat(in, "lowGain");
			double crossover = readFiniteDouble(in, "r3CrossoverHz");
			boolean lowEnabled = in.readBoolean();
			return new IrAcousticSnapshot(sourceChannels, positions, gains,
				new MinimumPhaseFir[0], occlusion, lateSend, delays,
				List.<ReflectionSource>of(), wetCount, wetPositions, wetLfe,
				List.of(), 0.0, 0.0f, wetGainDb, lateMatrixGainDb,
				wetEnabled, limiterEnabled, limiterCeiling, limiterRelease,
				masterGain, masterMuted, direct, matrix, low, lowShift,
				lowGain, crossover, lowEnabled);
		}
	}

	private static void validateSnapshot(IrAcousticSnapshot snapshot)
		throws IOException {
		if (snapshot.sourceChannels().length > MAX_SOURCES) {
			throw new IOException("too many source channels");
		}
		validatePositions(snapshot.positions(), "positions");
		validateFiniteArray(snapshot.gains(), MAX_SOURCES, "gains");
		validateFiniteArray(snapshot.occlusionGains(), MAX_SOURCES,
			"occlusionGains");
		validateFiniteArray(snapshot.lateSendGains(), MAX_SOURCES,
			"lateSendGains");
		validateFiniteArray(snapshot.delays(), MAX_SOURCES, "delays");
		if (snapshot.wetPointCount() < 0
			|| snapshot.wetPointCount() > snapshot.wetPositions().length) {
			throw new IOException("invalid wetPointCount");
		}
		validatePositions(snapshot.wetPositions(), "wetPositions");
		if (snapshot.wetLfeIndices().length > MAX_INDEX_VALUES) {
			throw new IOException("too many wet LFE indices");
		}
		requireFinite(snapshot.wetGainDb(), "wetGainDb");
		requireFinite(snapshot.lateMatrixGainDb(), "lateMatrixGainDb");
		requireFinite(snapshot.limiterCeilingDb(), "limiterCeilingDb");
		requireFinite(snapshot.limiterReleaseSeconds(),
			"limiterReleaseSeconds");
		requireFinite(snapshot.masterGain(), "masterGain");
		requireFinite(snapshot.lowGain(), "lowGain");
		requireFinite(snapshot.r3CrossoverHz(), "r3CrossoverHz");
		validateSpatial(snapshot.directRir(), "directRir");
		validateMatrix(snapshot.lateMatrix());
		validateSpatial(snapshot.lowRir(), "lowRir");
	}

	private static void validateSpatial(SpatialRir rir, String label)
		throws IOException {
		if (rir == null) {
			return;
		}
		if (rir.sampleRate() <= 0 || rir.sampleRate() > MAX_SAMPLE_RATE) {
			throw new IOException("invalid " + label + " sample rate: "
				+ rir.sampleRate());
		}
		if (rir.channels() <= 0 || rir.channels() > MAX_CHANNELS) {
			throw new IOException("invalid " + label + " channel count: "
				+ rir.channels());
		}
		if (rir.frames() < 0 || rir.frames() > MAX_FRAMES) {
			throw new IOException("invalid " + label + " frame count: "
				+ rir.frames());
		}
		if ((long) rir.channels() * rir.frames() > MAX_TOTAL_FLOATS) {
			throw new IOException(label + " is too large");
		}
		for (float[] channel : rir.samples()) {
			for (float value : channel) {
				if (!Float.isFinite(value)) {
					throw new IOException("non-finite " + label
						+ " sample");
				}
			}
		}
	}

	private static void validateMatrix(LegacyTapBaker.BakedMatrix matrix)
		throws IOException {
		if (matrix == null) {
			return;
		}
		if (matrix.sampleRate() <= 0
			|| matrix.sampleRate() > MAX_SAMPLE_RATE) {
			throw new IOException("invalid matrix sample rate: "
				+ matrix.sampleRate());
		}
		if (matrix.outputChannels() <= 0
			|| matrix.outputChannels() > MAX_OUTPUTS) {
			throw new IOException("invalid matrix output count: "
				+ matrix.outputChannels());
		}
		if (matrix.frames() <= 0 || matrix.frames() > MAX_FRAMES) {
			throw new IOException("invalid matrix frame count: "
				+ matrix.frames());
		}
		if ((long) matrix.inputChannels() * matrix.outputChannels()
			* matrix.frames() > MAX_TOTAL_FLOATS) {
			throw new IOException("late matrix is too large");
		}
		for (int input = 0; input < matrix.inputChannels(); input++) {
			for (int output = 0; output < matrix.outputChannels();
				 output++) {
				for (int frame = 0; frame < matrix.frames(); frame++) {
					if (!Float.isFinite(matrix.sample(input, output,
						frame))) {
						throw new IOException(
							"non-finite late matrix sample");
					}
				}
			}
		}
	}

	private static void validatePositions(float[][] positions, String label)
		throws IOException {
		if (positions.length > MAX_POSITIONS) {
			throw new IOException("too many " + label);
		}
		for (float[] position : positions) {
			if (position == null
				|| position.length > MAX_POSITION_COORDS) {
				throw new IOException("invalid " + label + " row");
			}
			for (float value : position) {
				if (!Float.isFinite(value)) {
					throw new IOException("non-finite " + label + " value");
				}
			}
		}
	}

	private static void validateFiniteArray(float[] values, int max,
											String label) throws IOException {
		if (values.length > max) {
			throw new IOException("too many " + label);
		}
		for (float value : values) {
			if (!Float.isFinite(value)) {
				throw new IOException("non-finite " + label + " value");
			}
		}
	}

	private static Path outputPath(Path directory, String name)
		throws IOException {
		if (directory == null) {
			throw new IOException("snapshot dump directory must not be null");
		}
		Path root = directory.toAbsolutePath().normalize();
		Path target = root.resolve(name).normalize();
		if (!target.startsWith(root) || target.equals(root)) {
			throw new IOException("snapshot dump path escapes its directory");
		}
		return target;
	}

	private static void writeSpatial(DataOutputStream out, SpatialRir rir)
		throws IOException {
		out.writeBoolean(rir != null);
		if (rir == null) {
			return;
		}
		out.writeInt(rir.sampleRate());
		out.writeInt(rir.channels());
		out.writeInt(rir.frames());
		for (float[] channel : rir.samples()) {
			for (float value : channel) {
				out.writeFloat(value);
			}
		}
	}

	private static SpatialRir readSpatial(DataInputStream in)
		throws IOException {
		if (!in.readBoolean()) {
			return null;
		}
		int rate = in.readInt();
		int channels = in.readInt();
		int frames = in.readInt();
		validateShape(rate, channels, frames, false, "spatial RIR");
		float[][] samples = new float[channels][frames];
		for (int channel = 0; channel < channels; channel++) {
			for (int frame = 0; frame < frames; frame++) {
				samples[channel][frame] = readFiniteFloat(in,
					"spatial sample");
			}
		}
		return new SpatialRir(rate, channels, samples, 0.0, 0.0, 0L, 0L,
			"offline-dump");
	}

	private static void writeMatrix(DataOutputStream out,
									LegacyTapBaker.BakedMatrix matrix)
		throws IOException {
		out.writeBoolean(matrix != null);
		if (matrix == null) {
			return;
		}
		out.writeInt(matrix.sampleRate());
		out.writeInt(matrix.frames());
		out.writeInt(matrix.outputChannels());
		for (int input = 0; input < matrix.inputChannels(); input++) {
			for (float[] output : matrix.rirForInput(input)) {
				for (float value : output) {
					out.writeFloat(value);
				}
			}
		}
	}

	private static LegacyTapBaker.BakedMatrix readMatrix(DataInputStream in)
		throws IOException {
		if (!in.readBoolean()) {
			return null;
		}
		int rate = in.readInt();
		int frames = in.readInt();
		int outputs = in.readInt();
		validateShape(rate, outputs, frames, true, "late matrix");
		float[][][] samples = new float[LegacyTapBaker.INPUT_CHANNELS]
			[outputs][frames];
		for (int input = 0; input < LegacyTapBaker.INPUT_CHANNELS;
			 input++) {
			for (int output = 0; output < outputs; output++) {
				for (int frame = 0; frame < frames; frame++) {
					samples[input][output][frame] = readFiniteFloat(in,
						"matrix sample");
				}
			}
		}
		return LegacyTapBaker.BakedMatrix.of(rate, samples);
	}

	private static void validateShape(int rate, int channels, int frames,
									  boolean matrix, String label)
		throws IOException {
		if (rate <= 0 || rate > MAX_SAMPLE_RATE) {
			throw new IOException("invalid " + label + " sample rate: "
				+ rate);
		}
		int maxChannels = matrix ? MAX_OUTPUTS : MAX_CHANNELS;
		if (channels <= 0 || channels > maxChannels) {
			throw new IOException("invalid " + label + " channel count: "
				+ channels);
		}
		if (matrix ? (frames <= 0 || frames > MAX_FRAMES)
			: (frames < 0 || frames > MAX_FRAMES)) {
			throw new IOException("invalid " + label + " frame count: "
				+ frames);
		}
		long inputs = matrix ? LegacyTapBaker.INPUT_CHANNELS : 1L;
		if ((long) channels * frames * inputs > MAX_TOTAL_FLOATS) {
			throw new IOException(label + " is too large");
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

	private static void requireFinite(double value, String label)
		throws IOException {
		if (!Double.isFinite(value)) {
			throw new IOException("non-finite " + label);
		}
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

	private static int[] readInts(DataInputStream in, int max, String label)
		throws IOException {
		int length = readCount(in, max, label);
		int[] values = new int[length];
		for (int i = 0; i < length; i++) {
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

	private static float[] readFiniteFloats(DataInputStream in, int max,
											String label) throws IOException {
		int length = readCount(in, max, label);
		float[] values = new float[length];
		for (int i = 0; i < length; i++) {
			values[i] = readFiniteFloat(in, label);
		}
		return values;
	}

	private static void writePositions(DataOutputStream out,
									   float[][] positions)
		throws IOException {
		out.writeInt(positions == null ? 0 : positions.length);
		if (positions != null) {
			for (float[] position : positions) {
				out.writeInt(position == null ? 0 : position.length);
				if (position != null) {
					for (float value : position) {
						out.writeFloat(value);
					}
				}
			}
		}
	}

	private static float[][] readPositions(DataInputStream in, String label)
		throws IOException {
		int count = readCount(in, MAX_POSITIONS, label);
		float[][] positions = new float[count][];
		for (int i = 0; i < count; i++) {
			int length = readCount(in, MAX_POSITION_COORDS, label);
			float[] position = new float[length];
			for (int j = 0; j < length; j++) {
				position[j] = readFiniteFloat(in, label);
			}
			positions[i] = position;
		}
		return positions;
	}
}
