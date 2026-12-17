package com.example.cinema.client.media.ffmpeg;

import com.example.cinema.CinemaLog;
import com.example.cinema.client.config.CinemaClientConfig;
import net.fabricmc.loader.api.FabricLoader;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.concurrent.TimeUnit;
import java.util.List;

/**
 * Locates and probes the external FFmpeg installation.
 *
 * <p>FFmpeg is intentionally not bundled. The user is expected to download a
 * full build from gyan.dev and place it under the game's {@code mods} folder,
 * for example:
 *
 * <pre>
 *   mods/ffmpeg.exe
 *   mods/ffmpeg/bin/ffmpeg.exe
 *   mods/ffmpeg-full_build/bin/ffmpeg.exe
 * </pre>
 *
 * <p>An explicit path can be supplied in Mod Menu or with
 * {@code -Dcinema.ffmpeg.path=C:\path\to\ffmpeg.exe}. The launch property wins
 * over the saved setting.
 */
public final class Ffmpeg {
	public static final String INSTALL_HINT =
		"FFmpeg not found. Download ffmpeg-release-full.7z from https://www.gyan.dev/ffmpeg/builds/ "
			+ "and put ffmpeg.exe + ffprobe.exe under <game>/mods/ffmpeg/bin/ "
			+ "(or set the FFmpeg path in Mod Menu)";

	private static Path ffmpegPath;
	private static Path ffprobePath;
	private static String version;

	private Ffmpeg() {
	}

	public static synchronized Path ffmpeg() throws IOException {
		if (ffmpegPath == null) {
			ffmpegPath = locate("ffmpeg");
		}
		return ffmpegPath;
	}

	/** Clears cached locations after the configured path changes. */
	public static synchronized void invalidate() {
		ffmpegPath = null;
		ffprobePath = null;
		version = null;
	}

	public static synchronized Path ffprobe() throws IOException {
		if (ffprobePath == null) {
			Path ffmpeg = ffmpeg();
			Path sibling = ffmpeg.resolveSibling(isWindows() ? "ffprobe.exe" : "ffprobe");
			if (Files.isRegularFile(sibling)) {
				ffprobePath = sibling;
			} else {
				ffprobePath = locate("ffprobe");
			}
		}
		return ffprobePath;
	}

	public static synchronized String version() throws IOException {
		if (version == null) {
			String output = runCapture(List.of(ffmpeg().toString(), "-version"), 15);
			int newline = output.indexOf('\n');
			version = (newline >= 0 ? output.substring(0, newline) : output).trim();
		}
		return version;
	}

	private static Path locate(String binary) throws IOException {
		String baseName = isWindows() ? binary + ".exe" : binary;
		String explicit = CinemaClientConfig.ffmpegPathOverride();
		if (explicit == null) {
			explicit = CinemaClientConfig.get().ffmpegPath();
		}
		if (explicit != null && !explicit.isBlank()) {
			Path path = Path.of(explicit);
			if (Files.isDirectory(path)) {
				path = path.resolve(baseName);
			}
			if (Files.isRegularFile(path)) {
				return path.toAbsolutePath();
			}
			CinemaLog.warn(CinemaLog.MEDIA, "configured FFmpeg path does not contain {}; "
				+ "falling back to auto-detection", baseName);
		}

		Path gameDir = FabricLoader.getInstance().getGameDir();
		List<Path> candidates = new ArrayList<>();
		for (String root : List.of("mods", ".", "mods/cinema", "mods/ffmpeg", "mods/ffmpeg-full_build")) {
			Path dir = gameDir.resolve(root);
			candidates.add(dir.resolve(baseName));
			candidates.add(dir.resolve("bin").resolve(baseName));
		}
		for (Path candidate : candidates) {
			if (Files.isRegularFile(candidate)) {
				return candidate.toAbsolutePath();
			}
		}

		// Let users extract the gyan.dev archive as-is (ffmpeg-*-full_build/bin/...).
		Path mods = gameDir.resolve("mods");
		if (Files.isDirectory(mods)) {
			try (var stream = Files.walk(mods, 4)) {
				Path found = stream
					.filter(Files::isRegularFile)
					.filter(path -> path.getFileName().toString().equalsIgnoreCase(baseName))
					.findFirst()
					.orElse(null);
				if (found != null) {
					return found.toAbsolutePath();
				}
			}
		}
		throw new IOException(INSTALL_HINT);
	}

	static final int MAX_CAPTURE_BYTES = 256 * 1024;
	private static final String TRUNCATED_MARKER = "\n[output truncated]";

	static String runCapture(List<String> command, int timeoutSeconds) throws IOException {
		if (timeoutSeconds <= 0) {
			throw new IllegalArgumentException("timeoutSeconds must be positive");
		}
		Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
		long deadlineNanos = System.nanoTime()
			+ TimeUnit.SECONDS.toNanos(timeoutSeconds);
		BoundedCapture capture = new BoundedCapture(MAX_CAPTURE_BYTES);
		Thread drainer = new Thread(() -> drain(process.getInputStream(), capture),
			"cinema-ffmpeg-capture");
		drainer.setDaemon(true);
		drainer.start();
		try {
			long remaining = Math.max(0L, deadlineNanos - System.nanoTime());
			if (!process.waitFor(remaining, TimeUnit.NANOSECONDS)) {
				throw new IOException("FFmpeg command timed out: "
					+ String.join(" ", command));
			}
			long joinMillis = Math.max(1L,
				TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
			drainer.join(Math.min(joinMillis, 2_000L));
			if (drainer.isAlive()) {
				closeQuietly(process.getInputStream());
			}
			int exit = process.exitValue();
			if (exit != 0) {
				throw new IOException("FFmpeg command failed (" + exit + "): "
					+ String.join(" ", command) + "\n" + capture.text());
			}
			return capture.text();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IOException("FFmpeg command interrupted", e);
		} finally {
			if (process.isAlive()) {
				process.destroyForcibly();
				try {
					process.waitFor(1, TimeUnit.SECONDS);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			}
			closeQuietly(process.getInputStream());
			closeQuietly(process.getOutputStream());
			closeQuietly(process.getErrorStream());
		}
	}

	private static void drain(InputStream input, BoundedCapture capture) {
		byte[] buffer = new byte[8192];
		try (InputStream stream = input) {
			int read;
			while ((read = stream.read(buffer)) != -1) {
				capture.append(buffer, read);
			}
		} catch (IOException ignored) {
			// The process was stopped or timed out; keep what was captured.
		}
	}

	private static void closeQuietly(java.io.Closeable closeable) {
		try {
			closeable.close();
		} catch (IOException ignored) {
			// Nothing useful can be done while cleaning up a capture.
		}
	}

	private static final class BoundedCapture {
		private final ByteArrayOutputStream output = new ByteArrayOutputStream();
		private final int maxBytes;
		private boolean truncated;

		private BoundedCapture(int maxBytes) {
			this.maxBytes = maxBytes;
		}

		private synchronized void append(byte[] data, int length) {
			int remaining = maxBytes - output.size();
			if (remaining > 0) {
				output.write(data, 0, Math.min(remaining, length));
			}
			if (length > remaining) {
				truncated = true;
			}
		}

		private synchronized String text() {
			return output.toString(StandardCharsets.UTF_8)
				+ (truncated ? TRUNCATED_MARKER : "");
		}
	}

	public static VideoInfo probeVideo(Path file) throws IOException {
		VideoInfo info = probeVideoOrNull(file);
		if (info == null) {
			throw new IOException("FFprobe could not read video dimensions: " + file);
		}
		return info;
	}

	/**
	 * Returns {@code null} when the file has no video stream, which is normal for
	 * audio-only media. Files with a video stream keep the full metadata path.
	 */
	public static VideoInfo probeVideoOrNull(Path file) throws IOException {
		String output = runCapture(List.of(
			ffprobe().toString(),
			"-v", "error",
			"-select_streams", "v:0",
			"-show_entries", "stream=width,height,r_frame_rate,codec_name,pix_fmt,color_transfer,color_primaries,color_space",
			"-of", "default=noprint_wrappers=1",
			file.toString()), 30);

		int width = 0;
		int height = 0;
		double frameRate = 30.0;
		String codec = "unknown";
		String pixelFormat = "unknown";
		String transfer = "unknown";
		String primaries = "unknown";
		String space = "unknown";
		for (String line : output.split("\\R")) {
			int eq = line.indexOf('=');
			if (eq <= 0) {
				continue;
			}
			String key = line.substring(0, eq);
			String value = line.substring(eq + 1);
			switch (key) {
				case "width" -> width = parseInt(value, 0);
				case "height" -> height = parseInt(value, 0);
				case "r_frame_rate" -> frameRate = parseRational(value, 30.0);
				case "codec_name" -> codec = value;
				case "pix_fmt" -> pixelFormat = value;
				case "color_transfer" -> transfer = value;
				case "color_primaries" -> primaries = value;
				case "color_space" -> space = value;
				default -> {
				}
			}
		}
		if (width <= 0 || height <= 0) {
			return null;
		}
		return new VideoInfo(width, height, frameRate, codec, pixelFormat, transfer, primaries, space);
	}

	public static double probeDuration(Path file) throws IOException {
		String output = runCapture(List.of(
			ffprobe().toString(),
			"-v", "error",
			"-show_entries", "format=duration",
			"-of", "default=noprint_wrappers=1:nokey=1",
			file.toString()), 30);
		try {
			return Math.max(0.0, Double.parseDouble(output.trim()));
		} catch (NumberFormatException e) {
			return 0.0;
		}
	}

	public static AudioInfo probeAudio(Path file) throws IOException {
		String output = runCapture(List.of(
			ffprobe().toString(),
			"-v", "error",
			"-select_streams", "a:0",
			"-show_entries", "stream=codec_name,channels,sample_rate",
			"-of", "default=noprint_wrappers=1",
			file.toString()), 30);
		String codec = "unknown";
		int channels = 0;
		int sampleRate = 0;
		for (String line : output.split("\\R")) {
			int eq = line.indexOf('=');
			if (eq <= 0) {
				continue;
			}
			String key = line.substring(0, eq);
			String value = line.substring(eq + 1);
			switch (key) {
				case "codec_name" -> codec = value;
				case "channels" -> channels = parseInt(value, 0);
				case "sample_rate" -> sampleRate = parseInt(value, 0);
				default -> {
				}
			}
		}
		return channels > 0 ? new AudioInfo(codec, channels, sampleRate) : null;
	}

	private static int parseInt(String value, int fallback) {
		try {
			return Integer.parseInt(value.trim());
		} catch (NumberFormatException e) {
			return fallback;
		}
	}

	private static double parseRational(String value, double fallback) {
		try {
			int slash = value.indexOf('/');
			if (slash < 0) {
				return Double.parseDouble(value);
			}
			double numerator = Double.parseDouble(value.substring(0, slash));
			double denominator = Double.parseDouble(value.substring(slash + 1));
			return denominator == 0 ? fallback : numerator / denominator;
		} catch (NumberFormatException e) {
			return fallback;
		}
	}

	private static boolean isWindows() {
		return System.getProperty("os.name", "").toLowerCase().contains("win");
	}

	public record VideoInfo(int width, int height, double frameRate, String codec,
							String pixelFormat, String colorTransfer, String colorPrimaries,
							String colorSpace) {
		public boolean isHdr() {
			return "smpte2084".equalsIgnoreCase(colorTransfer)
				|| "arib-std-b67".equalsIgnoreCase(colorTransfer);
		}
	}

	public record AudioInfo(String codec, int channels, int sampleRate) {
	}
}
