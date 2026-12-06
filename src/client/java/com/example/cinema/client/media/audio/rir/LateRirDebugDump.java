package com.example.cinema.client.media.audio.rir;

import com.example.cinema.CinemaLog;
import com.example.cinema.client.media.audio.acousticfir.MaterialReflectionFilter;
import com.example.cinema.client.media.audio.dsp.Biquad;
import com.example.cinema.client.media.audio.reflection.LateReflectionBus;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

/**
 * Debug dump of the exact tap list and EDR profile used by one late-RIR bake.
 *
 * <p>Triggered by {@code /cinema_ir dump}; writes
 * {@code run/cinema-ir/debug/latest} so an offline rebuild can run without
 * launching the game. Formats are line based and intentionally simple.
 */
public final class LateRirDebugDump {
	private static final DateTimeFormatter STAMP =
		DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

	private LateRirDebugDump() {
	}

	/**
	 * Writes the current tap list and EDR profile and returns the dump folder.
	 * Returns {@code null} when there is nothing to dump.
	 */
	public static Path dumpNow(List<LateReflectionBus.Tap> taps,
							   LateTailProfile profile, int sampleRate,
							   int frames, int outputChannels,
							   String label) {
		if (taps == null || taps.isEmpty()) {
			return null;
		}
		try {
			Path directory = FabricLoader.getInstance().getGameDir()
				.resolve("cinema-ir").resolve("debug").resolve("latest");
			Files.createDirectories(directory);
			writeMeta(directory.resolve("meta.txt"), sampleRate, frames,
				outputChannels, label);
			writeTaps(directory.resolve("taps.txt"), taps);
			writeProfile(directory.resolve("profile.txt"), profile);
			CinemaLog.info(CinemaLog.AUDIO,
				"late RIR debug dump ({}): {} taps -> {}",
				label == null ? "" : label, taps.size(), directory);
			return directory;
		} catch (IOException | RuntimeException e) {
			CinemaLog.warn(CinemaLog.AUDIO,
				"late RIR debug dump failed: {}", e.toString());
			return null;
		}
	}

	private static void writeMeta(Path file, int sampleRate, int frames,
								  int outputChannels, String label)
		throws IOException {
		Files.writeString(file, String.format(Locale.ROOT,
			"meta %d %d %d %s %s%n", sampleRate, frames, outputChannels,
			LocalDateTime.now().format(STAMP),
			label == null ? "-" : label.replace(' ', '_')),
			StandardCharsets.UTF_8);
	}

	private static void writeTaps(Path file,
								  List<LateReflectionBus.Tap> taps)
		throws IOException {
		StringBuilder text = new StringBuilder(taps.size() * 160);
		for (LateReflectionBus.Tap tap : taps) {
			if (tap == null) {
				continue;
			}
			StringBuilder outputs = new StringBuilder();
			int[] channels = tap.outputChannels();
			float[] weights = tap.outputWeights();
			int count = Math.min(channels.length, weights.length);
			for (int i = 0; i < count; i++) {
				if (i > 0) {
					outputs.append(',');
				}
				outputs.append(channels[i]).append(':')
					.append(weights[i]);
			}
			String bands = "-";
			if (tap.bands() != null) {
				StringBuilder values = new StringBuilder();
				for (int i = 0; i < tap.bands().length; i++) {
					if (i > 0) {
						values.append(',');
					}
					values.append(tap.bands()[i]);
				}
				bands = values.toString();
			}
			text.append("tap ").append(tap.channel()).append(' ')
				.append(tap.delaySeconds()).append(' ')
				.append(tap.gain()).append(' ')
				.append(tap.dampingHz()).append(' ')
				.append(tap.direction()[0]).append(' ')
				.append(tap.direction()[1]).append(' ')
				.append(tap.direction()[2]).append(' ')
				.append(tap.order()).append(' ')
				.append(tap.key().isEmpty() ? "-" : tap.key()).append(' ')
				.append(bands).append(' ')
				.append(filter(tap.materialFilter())).append(' ')
				.append(outputs).append('\n');
		}
		Files.writeString(file, text.toString(), StandardCharsets.UTF_8);
	}

	private static String filter(MaterialReflectionFilter filter) {
		if (filter == null || filter.isFlat()) {
			return "flat";
		}
		return "low=" + biquad(filter.low())
			+ ";peak=" + biquad(filter.peak())
			+ ";high=" + biquad(filter.high());
	}

	private static String biquad(Biquad section) {
		if (section == null) {
			return "-";
		}
		return section.b0() + "," + section.b1() + "," + section.b2()
			+ "," + section.a1() + "," + section.a2();
	}

	private static void writeProfile(Path file, LateTailProfile profile)
		throws IOException {
		if (profile == null) {
			Files.writeString(file, "profile none\n", StandardCharsets.UTF_8);
			return;
		}
		StringBuilder text = new StringBuilder();
		text.append("profile ").append(profile.binSeconds()).append(' ')
			.append(profile.bins()).append(' ').append(profile.bands())
			.append(' ').append(profile.inputs()).append('\n');
		text.append("edr");
		for (float value : profile.toEdr()) {
			text.append(' ').append(value);
		}
		text.append('\n');
		Files.writeString(file, text.toString(), StandardCharsets.UTF_8);
	}
}
