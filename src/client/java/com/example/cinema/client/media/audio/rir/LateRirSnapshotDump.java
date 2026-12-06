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

	private LateRirSnapshotDump() {
	}

	public static void write(IrAcousticSnapshot snapshot, Path directory)
		throws IOException {
		Files.createDirectories(directory);
		try (DataOutputStream out = new DataOutputStream(
			new BufferedOutputStream(Files.newOutputStream(
				directory.resolve("snapshot.bin"))))) {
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
		try (DataInputStream in = new DataInputStream(
			new BufferedInputStream(Files.newInputStream(file)))) {
			int magic = in.readInt();
			if (magic != MAGIC && magic != MAGIC_V2) {
				throw new IOException("not a Cinema RIR snapshot");
			}
			int[] sourceChannels = readInts(in);
			float[][] positions = readPositions(in);
			float[] gains = readFloats(in);
			float[] occlusion = readFloats(in);
			float[] lateSend = readFloats(in);
			float[] delays = readFloats(in);
			int wetCount = in.readInt();
			float[][] wetPositions = readPositions(in);
			int[] wetLfe = readInts(in);
			double wetGainDb = in.readDouble();
			double lateMatrixGainDb = magic == MAGIC ? 0.0 : in.readDouble();
			boolean wetEnabled = in.readBoolean();
			boolean limiterEnabled = in.readBoolean();
			float limiterCeiling = in.readFloat();
			double limiterRelease = in.readDouble();
			float masterGain = in.readFloat();
			boolean masterMuted = in.readBoolean();
			SpatialRir direct = readSpatial(in);
			LegacyTapBaker.BakedMatrix matrix = readMatrix(in);
			SpatialRir low = readSpatial(in);
			int lowShift = in.readInt();
			float lowGain = in.readFloat();
			double crossover = in.readDouble();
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
		float[][] samples = new float[channels][frames];
		for (int channel = 0; channel < channels; channel++) {
			for (int frame = 0; frame < frames; frame++) {
				samples[channel][frame] = in.readFloat();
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
		float[][][] samples = new float[LegacyTapBaker.INPUT_CHANNELS]
			[outputs][frames];
		for (int input = 0; input < LegacyTapBaker.INPUT_CHANNELS; input++) {
			for (int output = 0; output < outputs; output++) {
				for (int frame = 0; frame < frames; frame++) {
					samples[input][output][frame] = in.readFloat();
				}
			}
		}
		return LegacyTapBaker.BakedMatrix.of(rate, samples);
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
		int length = in.readInt();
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

	private static float[] readFloats(DataInputStream in) throws IOException {
		int length = in.readInt();
		float[] values = new float[length];
		for (int i = 0; i < length; i++) {
			values[i] = in.readFloat();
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

	private static float[][] readPositions(DataInputStream in)
		throws IOException {
		int count = in.readInt();
		float[][] positions = new float[count][];
		for (int i = 0; i < count; i++) {
			int length = in.readInt();
			positions[i] = new float[length];
			for (int j = 0; j < length; j++) {
				positions[i][j] = in.readFloat();
			}
		}
		return positions;
	}
}
