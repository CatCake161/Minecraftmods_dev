package com.example.cinema.client.media.audio.rir;

import com.example.cinema.client.media.audio.ir.IrAcousticSnapshot;
import com.example.cinema.client.media.audio.ir.IrWavWriter;
import com.example.cinema.client.media.audio.ir.LoopbackIrEngine;
import com.example.cinema.client.media.audio.dsp.Biquad;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * Offline A/B around the R3 crossover. Renders the current dump with the low
 * path on and off through the same loopback engine used by /cinema_ir, writes
 * the two WAVs, and prints the 400-700 Hz magnitudes. This is a diagnostic, not
 * a pass/fail measurement.
 */
class OfflineCrossoverProbeTest {
	@Test
	void probes521Crossover() throws Exception {
		Path directory = Path.of("run", "cinema-ir", "debug", "latest");
		Path snapshotFile = newestPairedSnapshot(directory);
		if (snapshotFile == null) {
			snapshotFile = directory.resolve("snapshot.bin");
		}
		Assumptions.assumeTrue(Files.isRegularFile(snapshotFile),
			"no RIR snapshot dump");
		IrAcousticSnapshot snapshot = LateRirSnapshotDump.read(snapshotFile);
		Assumptions.assumeTrue(snapshot.lowRir() != null,
			"snapshot has no R3 low RIR");
		for (double[] band : new double[][]{{80, 400}, {80, 521},
			{80, 700}, {400, 521}}) {
			LoopbackIrEngine.Levels levels =
				LoopbackIrEngine.bandLevels(snapshot, band[0], band[1]);
			double gain = levels.noLowRms()
				/ Math.max(levels.lowRms(), 1.0e-12);
			System.out.printf(Locale.ROOT,
				"[cal] %.0f-%.0f Hz noLow=%.6f low=%.6f"
					+ " gain=%.4f (%.2f dB)%n",
				band[0], band[1], levels.noLowRms(), levels.lowRms(),
				gain, 20.0 * Math.log10(gain));
		}
		LoopbackIrEngine.Result withLow =
			LoopbackIrEngine.render(snapshot, 5.0);
		LoopbackIrEngine.Result withoutLow =
			LoopbackIrEngine.render(snapshot.withLowEnabled(false), 5.0);
		SpatialRir low = snapshot.lowRir();
		float[][] negated = new float[low.channels()][];
		for (int c = 0; c < low.channels(); c++) {
			float[] source = low.samples()[c];
			negated[c] = new float[source.length];
			for (int i = 0; i < source.length; i++) {
				negated[c][i] = -source[i];
			}
		}
		SpatialRir negLow = new SpatialRir(low.sampleRate(), low.channels(),
			negated, 0.0, low.lengthSeconds(), 0L, 0L, "offline-neg");
		LoopbackIrEngine.Result negatedLow =
			LoopbackIrEngine.render(snapshot.withLowRir(negLow), 5.0);
		float[][] unitSamples = new float[low.channels()][];
		float unitScale = 1.0f / 0.004063109f;
		for (int c = 0; c < low.channels(); c++) {
			float[] source = low.samples()[c];
			unitSamples[c] = new float[source.length];
			for (int i = 0; i < source.length; i++) {
				unitSamples[c][i] = source[i] * unitScale;
			}
		}
		SpatialRir unitLow = new SpatialRir(low.sampleRate(), low.channels(),
			unitSamples, 0.0, low.lengthSeconds(), 0L, 0L, "offline-unit");
		LoopbackIrEngine.Result unitLowResult =
			LoopbackIrEngine.render(snapshot.withLowRir(unitLow), 5.0);
		Path lowFile = directory.resolve("offline-full-low.wav");
		Path noLowFile = directory.resolve("offline-full-nolow.wav");
		IrWavWriter.write24(lowFile, withLow.ir(), withLow.sampleRate());
		IrWavWriter.write24(noLowFile, withoutLow.ir(),
			withoutLow.sampleRate());
		Path negFile = directory.resolve("offline-full-low-neg.wav");
		IrWavWriter.write24(negFile, negatedLow.ir(),
			negatedLow.sampleRate());
		Path unitFile = directory.resolve("offline-full-low-unit.wav");
		IrWavWriter.write24(unitFile, unitLowResult.ir(),
			unitLowResult.sampleRate());
		double lowScale = rawScale(withLow);
		double negScale = rawScale(negatedLow);
		double unitScaleDb = rawScale(unitLowResult);
		double noLowScale = rawScale(withoutLow);
		float[] delta = new float[Math.min(withLow.ir().length,
			withoutLow.ir().length)];
		double deltaPeak = 1.0e-12;
		for (int i = 0; i < delta.length; i++) {
			delta[i] = (float) (withLow.ir()[i] * lowScale
				- withoutLow.ir()[i] * noLowScale);
			deltaPeak = Math.max(deltaPeak, Math.abs(delta[i]));
		}
		double deltaNorm = 0.891 / deltaPeak;
		for (int i = 0; i < delta.length; i++) {
			delta[i] *= (float) deltaNorm;
		}
		Path deltaFile = directory.resolve("offline-low-delta.wav");
		IrWavWriter.write24(deltaFile, delta, withLow.sampleRate());
		int rawLength = Math.min(withoutLow.ir().length,
			unitLowResult.ir().length);
		float[] noLowRaw = new float[rawLength];
		float[] unitRaw = new float[rawLength];
		float[] lowDelta = new float[rawLength];
		for (int i = 0; i < rawLength; i++) {
			noLowRaw[i] = (float) (withoutLow.ir()[i] * noLowScale);
			unitRaw[i] = (float) (unitLowResult.ir()[i] * unitScaleDb);
			lowDelta[i] = unitRaw[i] - noLowRaw[i];
		}
		System.out.printf(Locale.ROOT,
			"[crossover] low=%s noLow=%s delta=%s unit=%s neg=%s%n",
			lowFile, noLowFile, deltaFile, unitFile, negFile);
		for (double target : new double[]{0.1, 0.2, 0.3, 0.4, 0.5, 0.7}) {
			float[] synth = new float[rawLength];
			for (int i = 0; i < rawLength; i++) {
				synth[i] = (float) (noLowRaw[i] + target * lowDelta[i]);
			}
			System.out.printf(Locale.ROOT,
				"[crossover] target peak %.2f: 400=%.2f 500=%.2f"
					+ " 521=%.2f 550=%.2f 700=%.2f dB%n",
				target,
				bandDb(synth, 48_000, 400, 1.0),
				bandDb(synth, 48_000, 500, 1.0),
				bandDb(synth, 48_000, 521, 1.0),
				bandDb(synth, 48_000, 550, 1.0),
				bandDb(synth, 48_000, 700, 1.0));
			if (target == 0.1 || target == 0.2 || target == 0.3
				|| target == 0.4 || target == 0.5) {
				float peak = 1.0e-12f;
				for (float value : synth) {
					peak = Math.max(peak, Math.abs(value));
				}
				float norm = 0.891f / peak;
				for (int i = 0; i < synth.length; i++) {
					synth[i] *= norm;
				}
				IrWavWriter.write24(directory.resolve(String.format(
					Locale.ROOT, "offline-full-low-%03d.wav",
					(int) Math.round(target * 100))),
					synth, 48_000);
			}
		}
		double[] freqs = {400, 450, 500, 521, 550, 600, 650, 700};
		for (double freq : freqs) {
			double lowDb = bandDb(withLow.ir(), withLow.sampleRate(),
				freq, lowScale);
			double noLowDb = bandDb(withoutLow.ir(),
				withoutLow.sampleRate(), freq, noLowScale);
			double deltaDb = bandDb(delta, withLow.sampleRate(), freq,
				deltaNorm);
			double negDb = bandDb(negatedLow.ir(),
				negatedLow.sampleRate(), freq, negScale);
			double unitDb = bandDb(unitLowResult.ir(),
				unitLowResult.sampleRate(), freq, unitScaleDb);
			System.out.printf(Locale.ROOT,
				"[crossover] %5.0f Hz  low-on=%8.2f dB  low-off=%8.2f dB"
					+ "  low-neg=%8.2f dB  low-unit=%8.2f dB"
					+ "  delta=%8.2f dB%n",
				freq, lowDb, noLowDb, negDb, unitDb, deltaDb);
		}
	}

	private static double rawScale(LoopbackIrEngine.Result result) {
		// Result.ir() is normalized to -1 dBFS peak; undo that normalization
		// so low-on and low-off share one absolute reference.
		return Math.pow(10.0, result.preNormalizePeakDbfs() / 20.0)
			/ 0.8912509381337456;
	}

	private static double bandDb(float[] samples, int sampleRate,
								 double frequencyHz, double scale) {
		Biquad band = Biquad.bandPass(frequencyHz, 3.0, sampleRate);
		double state1 = 0.0;
		double state2 = 0.0;
		double energy = 0.0;
		int count = Math.min(samples.length, sampleRate * 3);
		for (int i = 0; i < count; i++) {
			double input = samples[i] * scale;
			double output = band.b0() * input + state1;
			state1 = band.b1() * input - band.a1() * output + state2;
			state2 = band.b2() * input - band.a2() * output;
			energy += output * output;
		}
		return 10.0 * Math.log10(Math.max(energy / Math.max(1, count),
			1.0e-24));
	}


	private static Path newestPairedSnapshot(Path latest) {
		Path debug = latest.getParent();
		if (debug == null || !Files.isDirectory(debug)) {
			return null;
		}
		try (java.util.stream.Stream<Path> stream = Files.list(debug)) {
			return stream
				.filter(path -> path.getFileName().toString()
					.startsWith("ir-export-"))
				.map(path -> path.resolve("snapshot.bin"))
				.filter(Files::isRegularFile)
				.max(java.util.Comparator.comparingLong(path -> {
					try {
						return Files.getLastModifiedTime(path).toMillis();
					} catch (java.io.IOException e) {
						return 0L;
					}
				}))
				.orElse(null);
		} catch (java.io.IOException e) {
			return null;
		}
	}

}
