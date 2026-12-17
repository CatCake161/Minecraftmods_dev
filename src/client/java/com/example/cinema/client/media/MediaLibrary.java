package com.example.cinema.client.media;

import com.example.cinema.CinemaLog;
import com.example.cinema.client.media.ffmpeg.Ffmpeg;
import com.example.cinema.media.MediaKey;
import net.minecraft.client.Minecraft;

import java.io.InputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Client-side access to the media libraries.
 *
 * <p>The default library is {@code <game>/cinema/media/}. Additional folders
 * are registered through {@link LibraryRegistry} and exposed as
 * {@code lib/<id>/<relative>} keys. Absolute paths never leave the client.
 */
public final class MediaLibrary {
	private static final int HASH_BUFFER_BYTES = 1024 * 1024;
	private static final long FULL_HASH_LIMIT_BYTES = 64L * 1024 * 1024;
	private static final int FINGERPRINT_SAMPLE_BYTES = 4 * 1024 * 1024;
	private static final String EXTERNAL_PREFIX = "lib/";
	private static final String RESERVED_DEFAULT_DIRECTORY = "lib";
	static final int MAX_LIST_ENTRIES = 250;
	private static final Set<String> VIDEO_EXTENSIONS = Set.of(
		"mp4", "mkv", "webm", "mov", "m4v", "avi", "ts", "m2ts");

	private MediaLibrary() {
	}

	public static Path root() {
		return LibraryRegistry.defaultRoot();
	}

	/**
	 * Resolves a command argument or a media key to a local file. Accepted
	 * forms: a key relative to the default library, a {@code lib/<id>/...}
	 * key, or an absolute path inside a registered library.
	 */
	public static Path resolve(String raw) throws IOException {
		if (raw == null || raw.isBlank()) {
			throw new IOException("Media path is empty");
		}
		String value = raw.trim().replace('\\', '/');
		if (value.startsWith(EXTERNAL_PREFIX)) {
			return resolveKey(value);
		}
		try {
			Path input = Path.of(value);
			if (input.isAbsolute()) {
				Path absolute = input.toAbsolutePath().normalize();
				LibraryRegistry.Library library = LibraryRegistry.findByPath(absolute);
				if (library == null) {
					throw new IOException("Media is outside the registered libraries; add its folder in Settings");
				}
				return resolveKey(keyFor(absolute));
			}
		} catch (InvalidPathException e) {
			throw new IOException("Invalid media path");
		}
		return resolveKey(value);
	}

	private static Path resolveKey(String key) throws IOException {
		LibraryRegistry.Key parsed = LibraryRegistry.parseKey(key);
		if (parsed == null || parsed.library() == null) {
			throw new IOException("Unknown media library");
		}
		return resolveLibraryPath(parsed.library(), parsed.relative(), key);
	}

	static Path resolveLibraryPath(LibraryRegistry.Library library, String relativeRaw,
								   String shownKey) throws IOException {
		if (library == null) {
			throw new IOException("Unknown media library");
		}
		String relative = MediaKey.normalize(relativeRaw);
		if (relative == null) {
			throw new IOException("Invalid media key");
		}
		if (LibraryRegistry.DEFAULT_ID.equals(library.id())
			&& isReservedDefaultPath(relative)) {
			throw new IOException("Invalid media key");
		}
		Path root = library.root().toAbsolutePath().normalize();
		Path file = root.resolve(relative).normalize();
		if (!file.startsWith(root)) {
			throw new IOException("Media key escapes the library");
		}
		if (!Files.isRegularFile(file)) {
			throw new IOException("Media file not found: " + displayKey(shownKey));
		}
		ensureContained(root, file, "Media key escapes the library");
		return file;
	}

	public static String keyFor(Path file) throws IOException {
		Path absolute = file.toAbsolutePath().normalize();
		LibraryRegistry.Library library = LibraryRegistry.findByPath(absolute);
		if (library == null) {
			throw new IOException("Media is outside the registered libraries");
		}
		return libraryKey(library, absolute);
	}

	static String libraryKey(LibraryRegistry.Library library, Path file) throws IOException {
		if (library == null) {
			throw new IOException("Unknown media library");
		}
		Path root = library.root().toAbsolutePath().normalize();
		Path absolute = file.toAbsolutePath().normalize();
		if (!absolute.startsWith(root)) {
			throw new IOException("Media is outside the registered libraries");
		}
		ensureContained(root, absolute, "Media path escapes the library");
		String relative = root.relativize(absolute).toString().replace('\\', '/');
		if (MediaKey.normalize(relative) == null) {
			throw new IOException("Invalid media path");
		}
		if (LibraryRegistry.DEFAULT_ID.equals(library.id())
			&& isReservedDefaultPath(relative)) {
			throw new IOException("Media is in a reserved library path");
		}
		return LibraryRegistry.DEFAULT_ID.equals(library.id())
			? relative
			: EXTERNAL_PREFIX + library.id() + "/" + relative;
	}

	/** Lists directories, video files and audio-only files in one library folder. */
	public static List<Entry> list(String libraryId, String folder) throws IOException {
		LibraryRegistry.Library library = LibraryRegistry.findById(libraryId);
		if (library == null) {
			throw new IOException("Unknown media library");
		}
		return listLibrary(library, folder);
	}

	static List<Entry> listLibrary(LibraryRegistry.Library library, String folder)
		throws IOException {
		if (library == null) {
			throw new IOException("Unknown media library");
		}
		String normalizedFolder = folder == null ? "" : folder.trim();
		if (!normalizedFolder.isEmpty()) {
			String key = MediaKey.normalize(normalizedFolder);
			if (key == null) {
				throw new IOException("Invalid media folder");
			}
			normalizedFolder = key;
		}
		String folderKey = normalizedFolder;
		if (LibraryRegistry.DEFAULT_ID.equals(library.id()) && !folderKey.isEmpty()
			&& isReservedDefaultPath(folderKey)) {
			throw new IOException("Media folder not found: " + folderKey);
		}
		Path root = library.root().toAbsolutePath().normalize();
		Path directory = folderKey.isEmpty() ? root : root.resolve(folderKey).normalize();
		if (!directory.startsWith(root)) {
			throw new IOException("Media folder escapes the library");
		}
		if (!Files.isDirectory(directory)) {
			throw new IOException("Media folder not found: " + folderKey);
		}
		ensureContained(root, directory, "Media folder escapes the library");
		List<Entry> entries = new ArrayList<>();
		try (Stream<Path> stream = Files.list(directory)) {
			List<Path> candidates = stream
				.filter(path -> isListable(root, library, folderKey, path))
				.sorted(Comparator.comparing(
					path -> path.getFileName().toString().toLowerCase(Locale.ROOT)))
				.limit(MAX_LIST_ENTRIES)
				.toList();
			for (Path path : candidates) {
				String name = path.getFileName().toString();
				String relative = folderKey.isEmpty() ? name : folderKey + "/" + name;
				String key = LibraryRegistry.DEFAULT_ID.equals(library.id())
					? relative
					: EXTERNAL_PREFIX + library.id() + "/" + relative;
				if (Files.isDirectory(path)) {
					entries.add(new Entry(key, name, library.id(), relative, true, 0L));
				} else if (isMediaFile(name) && Files.isRegularFile(path)) {
					try {
						entries.add(new Entry(key, name, library.id(), folderKey, false,
							Files.size(path)));
					} catch (IOException ignored) {
						// Skip files that disappeared during the scan.
					}
				}
			}
		}
		entries.sort(Comparator
			.comparing(Entry::directory).reversed()
			.thenComparing(entry -> entry.name().toLowerCase(Locale.ROOT)));
		return entries;
	}

	private static boolean isListable(Path root, LibraryRegistry.Library library,
									  String folderKey, Path path) {
		Path fileName = path.getFileName();
		if (fileName == null) {
			return false;
		}
		String name = fileName.toString();
		if (name.isEmpty() || name.startsWith(".") || name.equalsIgnoreCase("desktop.ini")) {
			return false;
		}
		String relative = folderKey.isEmpty() ? name : folderKey + "/" + name;
		if (MediaKey.normalize(relative) == null) {
			return false;
		}
		if (LibraryRegistry.DEFAULT_ID.equals(library.id()) && folderKey.isEmpty()
			&& isReservedDefaultPath(relative)) {
			return false;
		}
		try {
			ensureContained(root, path, "Media path escapes the library");
		} catch (IOException e) {
			return false;
		}
		return Files.isDirectory(path)
			|| (Files.isRegularFile(path) && isMediaFile(name));
	}

	private static boolean isReservedDefaultPath(String relative) {
		int slash = relative.indexOf('/');
		String first = slash < 0 ? relative : relative.substring(0, slash);
		return RESERVED_DEFAULT_DIRECTORY.equalsIgnoreCase(first);
	}

	private static void ensureContained(Path root, Path candidate, String message)
		throws IOException {
		Path normalizedRoot = root.toAbsolutePath().normalize();
		Path normalizedCandidate = candidate.toAbsolutePath().normalize();
		if (!normalizedCandidate.startsWith(normalizedRoot)) {
			throw new IOException(message);
		}
		Path realRoot;
		try {
			realRoot = normalizedRoot.toRealPath();
		} catch (IOException e) {
			throw new IOException(message, e);
		}
		Path probe = normalizedCandidate;
		Deque<Path> missing = new ArrayDeque<>();
		while (probe != null && !Files.exists(probe)) {
			Path name = probe.getFileName();
			if (name != null) {
				missing.addFirst(name);
			}
			probe = probe.getParent();
		}
		if (probe == null) {
			throw new IOException(message);
		}
		Path resolved = probe.toRealPath();
		for (Path part : missing) {
			resolved = resolved.resolve(part);
		}
		if (!resolved.normalize().startsWith(realRoot)) {
			throw new IOException(message);
		}
	}

	public static List<Entry> list(String folder) throws IOException {
		return list(LibraryRegistry.DEFAULT_ID, folder);
	}

	public static Probe probe(Path file) throws IOException {
		String name = file.getFileName() == null ? "" : file.getFileName().toString();
		// Audio containers can carry cover art as an attached video stream.
		// Keep them on the audio-only path so the receiver never starts a video decoder.
		Ffmpeg.VideoInfo video = isAudioFile(name) ? null : Ffmpeg.probeVideoOrNull(file);
		double duration = Ffmpeg.probeDuration(file);
		Ffmpeg.AudioInfo audio = Ffmpeg.probeAudio(file);
		if (video == null && audio == null) {
			throw new IOException("No audio or video stream: " + name);
		}
		return new Probe(duration, video, audio);
	}

	public static String parent(String folder) {
		if (folder == null || folder.isEmpty()) {
			return "";
		}
		int slash = folder.lastIndexOf('/');
		return slash < 0 ? "" : folder.substring(0, slash);
	}

	public static boolean isVideoFile(String name) {
		return hasExtension(name, VIDEO_EXTENSIONS);
	}

	public static boolean isAudioFile(String name) {
		return MediaKey.isAudioKey(name);
	}

	public static boolean isMediaFile(String name) {
		return isVideoFile(name) || isAudioFile(name);
	}

	private static boolean hasExtension(String name, Set<String> extensions) {
		int dot = name.lastIndexOf('.');
		if (dot < 0 || dot == name.length() - 1) {
			return false;
		}
		return extensions.contains(name.substring(dot + 1).toLowerCase(Locale.ROOT));
	}

	public static Metadata describe(Path file, String key) throws IOException {
		long size = Files.size(file);
		String sha256 = fingerprint(file, size);
		double duration = 0.0;
		try {
			duration = Ffmpeg.probeDuration(file);
		} catch (IOException e) {
			CinemaLog.warn(CinemaLog.MEDIA, "could not probe duration for {}", displayKey(key));
		}
		return new Metadata(key, size, sha256, duration);
	}

	/**
	 * Full SHA-256 for normal files; for very large media use a fast sampled
	 * fingerprint (head + tail + size) so selecting a movie does not require
	 * reading the whole file. The {@code q1:} prefix marks the sampled form.
	 */
	public static String fingerprint(Path file, long size) throws IOException {
		if (size <= FULL_HASH_LIMIT_BYTES) {
			return sha256(file);
		}
		MessageDigest digest;
		try {
			digest = MessageDigest.getInstance("SHA-256");
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 unavailable", e);
		}
		digest.update("cinema-quick-fingerprint-v1".getBytes(java.nio.charset.StandardCharsets.UTF_8));
		digest.update(java.nio.ByteBuffer.allocate(Long.BYTES).putLong(size).array());
		byte[] buffer = new byte[FINGERPRINT_SAMPLE_BYTES];
		try (RandomAccessFile input = new RandomAccessFile(file.toFile(), "r")) {
			input.readFully(buffer);
			digest.update(buffer);
			input.seek(size - FINGERPRINT_SAMPLE_BYTES);
			input.readFully(buffer);
			digest.update(buffer);
		}
		return "q1:" + HexFormat.of().formatHex(digest.digest());
	}

	public static String sha256(Path file) throws IOException {
		MessageDigest digest;
		try {
			digest = MessageDigest.getInstance("SHA-256");
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 unavailable", e);
		}
		byte[] buffer = new byte[HASH_BUFFER_BYTES];
		try (InputStream input = Files.newInputStream(file)) {
			int read;
			while ((read = input.read(buffer)) >= 0) {
				if (read > 0) {
					digest.update(buffer, 0, read);
				}
			}
		}
		return HexFormat.of().formatHex(digest.digest());
	}

	/** Never log or display an absolute path for a media key. */
	public static String displayKey(String key) {
		if (key == null || key.isEmpty()) {
			return "none";
		}
		return key;
	}

	public record Metadata(String key, long size, String sha256, double durationSeconds) {
	}

	public record Entry(String key, String name, String libraryId, String folder,
						boolean directory, long size) {
	}

	public record Probe(double durationSeconds, Ffmpeg.VideoInfo video, Ffmpeg.AudioInfo audio) {
		public boolean audioOnly() {
			return video == null && audio != null;
		}
	}
}
