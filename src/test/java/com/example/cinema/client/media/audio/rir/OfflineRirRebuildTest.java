package com.example.cinema.client.media.audio.rir;

import com.example.cinema.client.media.audio.acousticfir.MaterialReflectionFilter;
import com.example.cinema.client.media.audio.dsp.Biquad;
import com.example.cinema.client.media.audio.dsp.CudaRayTracer;
import com.example.cinema.client.media.audio.dsp.RtLateFieldBins;
import com.example.cinema.client.media.audio.ir.IrAcousticSnapshot;
import com.example.cinema.client.media.audio.ir.IrWavWriter;
import com.example.cinema.client.media.audio.ir.LoopbackIrEngine;
import com.example.cinema.client.media.audio.reflection.LateReflectionBus;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Rebuilds the unified RIR from a {@link LateRirDebugDump} without Minecraft.
 *
 * <p>The dump is produced once in game with
 * {@code -Dcinema.audio.dumpRir=true}. After that, tail/bake changes can be
 * evaluated by rerunning this test and analyzing the two WAVs.
 */
class OfflineRirRebuildTest {
	@Test
	void rebuildsPreAndPostTailRirsFromDump() throws IOException {
		Path directory = Path.of("run", "cinema-ir", "debug", "latest");
		Path meta = directory.resolve("meta.txt");
		Assumptions.assumeTrue(Files.isRegularFile(meta),
			"no late RIR debug dump at " + directory);
		String[] metaParts = Files.readString(meta).trim().split("\\s+");
		int sampleRate = Integer.parseInt(metaParts[1]);
		int frames = Integer.parseInt(metaParts[2]);
		int outputChannels = Integer.parseInt(metaParts[3]);

		List<LateReflectionBus.Tap> taps = readTaps(
			directory.resolve("taps.txt"));
		LateTailProfile profile = readProfile(
			directory.resolve("profile.txt"));

		List<LateReflectionBus.Tap> diffuse = new ArrayList<>();
		List<LateReflectionBus.Tap> discrete = new ArrayList<>();
		for (LateReflectionBus.Tap tap : taps) {
			if (tap.key().startsWith("rt:")) {
				diffuse.add(tap);
			} else {
				discrete.add(tap);
			}
		}
		LegacyTapBaker.BakedMatrix pre = FastLateTapBaker.bake(discrete,
			sampleRate, frames, outputChannels, 0.12);
		LegacyTapBaker.BakedMatrix post = pre;
		if (profile != null && !diffuse.isEmpty()) {
			LegacyTapBaker.BakedMatrix diffuseMatrix =
				FastLateTapBaker.bake(diffuse, sampleRate, frames,
					outputChannels, 0.12);
			LegacyTapBaker.BakedMatrix tail = LateRirComposer.compose(
				diffuseMatrix, new LateRirComposer.Parameters(sampleRate,
					frames, 0.05, 0.05, 7_000.0, 0x5EEDL, profile));
			post = pre.plus(tail);
		}
		Path preFile = directory.resolve("offline-pre.wav");
		Path postFile = directory.resolve("offline-post.wav");
		IrWavWriter.write24(preFile, mono(pre), sampleRate);
		IrWavWriter.write24(postFile, mono(post), sampleRate);
		System.out.printf(Locale.ROOT,
			"[offline-rir] taps=%d pre=%s post=%s%n",
			taps.size(), preFile, postFile);
		Path snapshotFile = directory.resolve("snapshot.bin");
		if (Files.isRegularFile(snapshotFile)) {
			IrAcousticSnapshot snapshot = LateRirSnapshotDump.read(snapshotFile);
			renderFull(snapshot.withLateMatrix(pre),
				directory.resolve("offline-full-pre.wav"));
			renderFull(snapshot.withLateMatrix(post),
				directory.resolve("offline-full-post.wav"));
			Path rtInputFile = directory.resolve("rt-input.bin");
			if (Files.isRegularFile(rtInputFile)) {
				LateTailProfile rtProfile = solveOfflineEdr(rtInputFile);
				if (rtProfile != null) {
					LegacyTapBaker.BakedMatrix rtPost = postWithProfile(
						taps, rtProfile, sampleRate, frames, outputChannels);
					if (rtPost != null) {
						renderFull(snapshot.withLateMatrix(rtPost),
							directory.resolve("offline-full-rt.wav"));
					}
					for (double earlyDb : new double[]{6.0, 12.0}) {
						LegacyTapBaker.BakedMatrix boosted =
							boostEarly(taps, earlyDb, sampleRate, frames,
								outputChannels);
						if (boosted != null) {
							renderFull(snapshot.withLateMatrix(boosted),
								directory.resolve("offline-full-early"
									+ (int) earlyDb + ".wav"));
						}
					}
				}
			}
		}
	}

	private static LateTailProfile solveOfflineEdr(Path inputFile) {
		if (!CudaRayTracer.available()) {
			System.out.println("[offline-rir] CUDA RT unavailable");
			return null;
		}
		try {
			RtSolverDump.Input input = RtSolverDump.read(inputFile);
			CudaRayTracer tracer = new CudaRayTracer();
			try {
				tracer.upload(input.grid());
				float[] edr = new float[CudaRayTracer.EDR_VALUES];
				float offset = 0.0f;
				for (int pass = 0; pass < input.passes(); pass++) {
					CudaRayTracer.TraceResult result = tracer.traceWithEdr(
						input.listenerX(), input.listenerY(),
						input.listenerZ(), input.rays(), input.bounces(),
						input.maxDistanceMeters(), input.metersPerBlock(),
						input.speakers(), offset, input.minOrder(),
						CudaRayTracer.NORM_FOUR_PI_OVER_RAYS,
						input.airAlpha());
					for (int i = 0; i < edr.length; i++) {
						edr[i] += result.edr()[i];
					}
					offset = (offset + 0.6180339887498949f) % 1.0f;
				}
				return LateTailProfile.fromEdr(edr,
					CudaRayTracer.EDR_TIME_BINS,
					CudaRayTracer.EDR_BIN_SECONDS,
					RtLateFieldBins.CHANNELS, LateTailProfile.BANDS);
			} finally {
				tracer.close();
			}
		} catch (Throwable t) {
			System.out.printf(Locale.ROOT,
				"[offline-rir] offline RT failed: %s%n", t.toString());
			return null;
		}
	}

	private static LegacyTapBaker.BakedMatrix boostEarly(
		List<LateReflectionBus.Tap> taps, double gainDb, int sampleRate,
		int frames, int outputChannels) {
		double factor = Math.pow(10.0, gainDb / 20.0);
		List<LateReflectionBus.Tap> boosted = new ArrayList<>(taps.size());
		for (LateReflectionBus.Tap tap : taps) {
			if (tap.delaySeconds() < 0.060) {
				boosted.add(new LateReflectionBus.Tap(tap.channel(),
					tap.delaySeconds(), tap.gain() * factor,
					tap.dampingHz(), tap.direction(), tap.outputChannels(),
					tap.outputWeights(), tap.key(), tap.materialFilter(),
					tap.order(), tap.bands()));
			} else {
				boosted.add(tap);
			}
		}
		return FastLateTapBaker.bake(boosted, sampleRate, frames,
			outputChannels, 0.12);
	}

	private static LegacyTapBaker.BakedMatrix postWithProfile(
		List<LateReflectionBus.Tap> taps, LateTailProfile profile,
		int sampleRate, int frames, int outputChannels) {
		List<LateReflectionBus.Tap> diffuse = new ArrayList<>();
		List<LateReflectionBus.Tap> discrete = new ArrayList<>();
		for (LateReflectionBus.Tap tap : taps) {
			if (tap.key().startsWith("rt:")) {
				diffuse.add(tap);
			} else {
				discrete.add(tap);
			}
		}
		if (diffuse.isEmpty()) {
			return null;
		}
		LegacyTapBaker.BakedMatrix diffuseMatrix = FastLateTapBaker.bake(
			diffuse, sampleRate, frames, outputChannels, 0.12);
		LegacyTapBaker.BakedMatrix tail = LateRirComposer.compose(
			diffuseMatrix, new LateRirComposer.Parameters(sampleRate,
				frames, 0.05, 0.05, 7_000.0, 0x5EEDL, profile));
		return FastLateTapBaker.bake(discrete, sampleRate, frames,
			outputChannels, 0.12).plus(tail);
	}

	private static void renderFull(IrAcousticSnapshot snapshot, Path file) {
		try {
			LoopbackIrEngine.Result result =
				LoopbackIrEngine.render(snapshot, 5.0);
			IrWavWriter.write24(file, result.ir(), result.sampleRate());
			System.out.printf(Locale.ROOT,
				"[offline-rir] full=%s decay60=%.3f sources=%d%n",
				file, result.decay60Seconds(), result.sources());
		} catch (LoopbackIrEngine.UnavailableException e) {
			System.out.printf(Locale.ROOT,
				"[offline-rir] full render unavailable: %s%n", e.getMessage());
		} catch (IOException e) {
			System.out.printf(Locale.ROOT,
				"[offline-rir] full render write failed: %s%n", e.toString());
		}
	}

	private static float[] mono(LegacyTapBaker.BakedMatrix matrix) {
		float[] mono = new float[matrix.frames()];
		int pairs = 0;
		for (int input = 0; input < matrix.inputChannels(); input++) {
			for (float[] output : matrix.rirForInput(input)) {
				for (int frame = 0; frame < mono.length; frame++) {
					mono[frame] += output[frame];
				}
				pairs++;
			}
		}
		if (pairs > 0) {
			float scale = 1.0f / pairs;
			float peak = 1.0e-12f;
			for (int i = 0; i < mono.length; i++) {
				mono[i] *= scale;
				peak = Math.max(peak, Math.abs(mono[i]));
			}
			float normalize = 0.891f / peak;
			for (int i = 0; i < mono.length; i++) {
				mono[i] *= normalize;
			}
		}
		return mono;
	}

	private static List<LateReflectionBus.Tap> readTaps(Path file)
		throws IOException {
		List<LateReflectionBus.Tap> taps = new ArrayList<>();
		for (String line : Files.readAllLines(file)) {
			if (!line.startsWith("tap ")) {
				continue;
			}
			String[] parts = line.split("\\s+");
			int channel = Integer.parseInt(parts[1]);
			double delay = Double.parseDouble(parts[2]);
			double gain = Double.parseDouble(parts[3]);
			double damping = Double.parseDouble(parts[4]);
			float[] direction = {Float.parseFloat(parts[5]),
				Float.parseFloat(parts[6]), Float.parseFloat(parts[7])};
			int order = Integer.parseInt(parts[8]);
			String key = "-".equals(parts[9]) ? "" : parts[9];
			float[] bands = readBands(parts[10]);
			MaterialReflectionFilter filter = readFilter(parts[11]);
			String outputText = parts.length > 12 ? parts[12] : "";
			int[] channels = readOutputChannels(outputText);
			float[] weights = readOutputWeights(outputText);
			taps.add(new LateReflectionBus.Tap(channel, delay, gain, damping,
				direction, channels, weights, key, filter,
				order, bands));
		}
		return taps;
	}

	private static int[] readOutputChannels(String value) {
		if (value == null || value.isBlank()) {
			return new int[0];
		}
		String[] pairs = value.split(",");
		int[] channels = new int[pairs.length];
		for (int i = 0; i < pairs.length; i++) {
			channels[i] = Integer.parseInt(pairs[i].split(":")[0]);
		}
		return channels;
	}

	private static float[] readOutputWeights(String value) {
		if (value == null || value.isBlank()) {
			return new float[0];
		}
		String[] pairs = value.split(",");
		float[] weights = new float[pairs.length];
		for (int i = 0; i < pairs.length; i++) {
			weights[i] = Float.parseFloat(pairs[i].split(":")[1]);
		}
		return weights;
	}

	private static float[] readBands(String value) {
		if ("-".equals(value)) {
			return null;
		}
		String[] parts = value.split(",");
		float[] bands = new float[parts.length];
		for (int i = 0; i < parts.length; i++) {
			bands[i] = Float.parseFloat(parts[i]);
		}
		return bands;
	}

	private static MaterialReflectionFilter readFilter(String value) {
		if ("flat".equals(value)) {
			return MaterialReflectionFilter.FLAT;
		}
		Biquad low = null;
		Biquad peak = null;
		Biquad high = null;
		for (String section : value.split(";")) {
			int equals = section.indexOf('=');
			if (equals < 0) {
				continue;
			}
			String name = section.substring(0, equals);
			Biquad biquad = readBiquad(section.substring(equals + 1));
			switch (name) {
				case "low" -> low = biquad;
				case "peak" -> peak = biquad;
				case "high" -> high = biquad;
				default -> {
				}
			}
		}
		return new MaterialReflectionFilter(low, peak, high);
	}

	private static Biquad readBiquad(String value) {
		if ("-".equals(value)) {
			return null;
		}
		String[] parts = value.split(",");
		return new Biquad(Double.parseDouble(parts[0]),
			Double.parseDouble(parts[1]), Double.parseDouble(parts[2]),
			Double.parseDouble(parts[3]), Double.parseDouble(parts[4]));
	}

	private static LateTailProfile readProfile(Path file) throws IOException {
		List<String> lines = Files.readAllLines(file);
		if (lines.isEmpty() || lines.get(0).startsWith("profile none")) {
			return null;
		}
		String[] header = lines.get(0).split("\\s+");
		double binSeconds = Double.parseDouble(header[1]);
		int bins = Integer.parseInt(header[2]);
		int bands = Integer.parseInt(header[3]);
		int inputs = Integer.parseInt(header[4]);
		float[] edr = null;
		for (String line : lines) {
			if (!line.startsWith("edr ")) {
				continue;
			}
			String[] parts = line.split("\\s+");
			edr = new float[parts.length - 1];
			for (int i = 1; i < parts.length; i++) {
				edr[i - 1] = Float.parseFloat(parts[i]);
			}
		}
		if (edr == null) {
			return null;
		}
		return LateTailProfile.fromEdr(edr, bins, binSeconds, inputs, bands);
	}
}
