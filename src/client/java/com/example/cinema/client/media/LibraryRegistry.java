package com.example.cinema.client.media;

import com.example.cinema.CinemaLog;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.minecraft.client.Minecraft;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Client-local registry of media library roots.
 *
 * <p>The default library is {@code <game>/cinema/media/}. Extra folders are
 * stored in {@code <game>/cinema/libraries.json} and exposed to the receiver as
 * {@code lib/<id>/<relative>} keys, so absolute paths never enter block entity
 * state or network payloads.
 */
public final class LibraryRegistry {
	public static final String DEFAULT_ID = "default";
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final LibraryStore STORE = new LibraryStore(null, true);

	private LibraryRegistry() {
	}

	public static Path defaultRoot() {
		Path root = Minecraft.getInstance().gameDirectory.toPath()
			.resolve("cinema").resolve("media").toAbsolutePath().normalize();
		try {
			Files.createDirectories(root);
		} catch (IOException e) {
			CinemaLog.warn(CinemaLog.MEDIA, "could not create default library directory", e);
		}
		return root;
	}

	public static Path configFile() {
		return Minecraft.getInstance().gameDirectory.toPath()
			.resolve("cinema").resolve("libraries.json").toAbsolutePath().normalize();
	}

	public static synchronized List<Library> libraries() {
		List<Library> result = new ArrayList<>();
		result.add(new Library(DEFAULT_ID, "Cinema Media", defaultRoot()));
		for (StoredLibrary stored : STORE.entries()) {
			try {
				result.add(new Library(stored.id, stored.name,
					Path.of(stored.path).toAbsolutePath().normalize()));
			} catch (Exception e) {
				CinemaLog.warn(CinemaLog.MEDIA, "ignoring invalid library path for {}", stored.id);
			}
		}
		return result;
	}

	public static synchronized Library findById(String id) {
		if (id == null) {
			return null;
		}
		for (Library library : libraries()) {
			if (library.id().equals(id)) {
				return library;
			}
		}
		return null;
	}

	public static synchronized Library findByPath(Path file) {
		Path absolute = file.toAbsolutePath().normalize();
		Library best = null;
		int bestDepth = -1;
		for (Library library : libraries()) {
			if (absolute.startsWith(library.root()) && library.root().getNameCount() > bestDepth) {
				best = library;
				bestDepth = library.root().getNameCount();
			}
		}
		return best;
	}

	public static synchronized Library add(Path folder) throws IOException {
		Path root = folder.toAbsolutePath().normalize();
		if (!Files.isDirectory(root)) {
			throw new IOException("Not a folder: " + root);
		}
		for (Library library : libraries()) {
			if (library.root().equals(root)) {
				return library;
			}
		}
		String name = root.getFileName() == null ? "Library" : root.getFileName().toString();
		String baseId = slugify(name);
		String id = baseId;
		int suffix = 2;
		while (findByIdUnchecked(id) != null) {
			id = baseId + "-" + suffix++;
		}
		StoredLibrary stored = new StoredLibrary(id, name, root.toString());
		try {
			STORE.addEntry(stored);
		} catch (IOException e) {
			CinemaLog.warn(CinemaLog.MEDIA, "could not save libraries.json", e);
			throw e;
		}
		CinemaLog.info(CinemaLog.MEDIA, "added external library {} ({})", name, id);
		return new Library(id, name, root);
	}

	public static synchronized boolean remove(String id) {
		if (DEFAULT_ID.equals(id)) {
			return false;
		}
		boolean removed = STORE.removeById(id);
		if (removed) {
			CinemaLog.info(CinemaLog.MEDIA, "removed external library {}", id);
		}
		return removed;
	}

	/** Resolves a full media key to its library and relative path. */
	public static Key parseKey(String rawKey) {
		String key = rawKey == null ? "" : rawKey;
		if (key.startsWith("lib/")) {
			int slash = key.indexOf('/', 4);
			String id = slash < 0 ? key.substring(4) : key.substring(4, slash);
			String relative = slash < 0 ? "" : key.substring(slash + 1);
			Library library = findById(id);
			if (library == null) {
				return null;
			}
			return new Key(library, relative);
		}
		return new Key(findById(DEFAULT_ID), key);
	}

	static List<StoredLibrary> readLibraries(Reader reader) throws IOException {
		StoredLibraries data;
		try {
			data = GSON.fromJson(reader, StoredLibraries.class);
		} catch (RuntimeException e) {
			throw new IOException("invalid libraries.json", e);
		}
		if (data == null || data.libraries == null) {
			throw new IOException("missing libraries list");
		}
		List<StoredLibrary> result = new ArrayList<>();
		Set<String> seen = new HashSet<>();
		for (StoredLibrary stored : data.libraries) {
			if (stored == null || !isValidLibraryId(stored.id)
				|| !isValidStoredLibrary(stored) || !seen.add(stored.id)) {
				continue;
			}
			result.add(new StoredLibrary(stored.id, stored.name, stored.path));
		}
		return result;
	}

	static boolean isValidLibraryId(String id) {
		if (id == null || id.isEmpty() || id.length() > 64
			|| DEFAULT_ID.equalsIgnoreCase(id)) {
			return false;
		}
		for (int i = 0; i < id.length(); i++) {
			char c = id.charAt(i);
			if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
				|| (c >= '0' && c <= '9') || c == '-' || c == '_') {
				continue;
			}
			return false;
		}
		return true;
	}

	private static boolean isValidStoredLibrary(StoredLibrary stored) {
		if (stored.name == null || stored.name.isBlank()
			|| stored.path == null || stored.path.isBlank()) {
			return false;
		}
		try {
			Path.of(stored.path);
			return true;
		} catch (InvalidPathException e) {
			return false;
		}
	}

	static void writeLibrariesAtomically(Path file, List<StoredLibrary> libraries)
		throws IOException {
		if (file == null) {
			throw new IOException("libraries.json path is null");
		}
		StoredLibraries data = new StoredLibraries();
		data.libraries = new ArrayList<>(libraries);
		Path absolute = file.toAbsolutePath().normalize();
		Path parent = absolute.getParent();
		if (parent == null) {
			throw new IOException("libraries.json has no parent directory");
		}
		Files.createDirectories(parent);
		String fileName = absolute.getFileName().toString();
		String prefix = fileName.length() < 3 ? fileName + "___" : fileName;
		Path temp = Files.createTempFile(parent, prefix, ".tmp");
		boolean moved = false;
		try {
			try (Writer writer = Files.newBufferedWriter(temp, StandardCharsets.UTF_8)) {
				GSON.toJson(data, writer);
			}
			try {
				Files.move(temp, absolute, StandardCopyOption.ATOMIC_MOVE,
					StandardCopyOption.REPLACE_EXISTING);
			} catch (AtomicMoveNotSupportedException e) {
				Files.move(temp, absolute, StandardCopyOption.REPLACE_EXISTING);
			}
			moved = true;
		} finally {
			if (!moved) {
				try {
					Files.deleteIfExists(temp);
				} catch (IOException ignored) {
					// Best-effort cleanup of the temporary file.
				}
			}
		}
	}

	private static Library findByIdUnchecked(String id) {
		for (Library library : libraries()) {
			if (library.id().equals(id)) {
				return library;
			}
		}
		return null;
	}

	private static String slugify(String name) {
		String slug = name.toLowerCase(Locale.ROOT)
			.replaceAll("[^a-z0-9]+", "-")
			.replaceAll("^-+|-+$", "");
		return slug.isEmpty() ? "library" : slug;
	}

	public record Library(String id, String name, Path root) {
	}

	public record Key(Library library, String relative) {
	}

	static final class StoredLibraries {
		List<StoredLibrary> libraries;
	}

	static final class StoredLibrary {
		String id;
		String name;
		String path;

		StoredLibrary() {
		}

		StoredLibrary(String id, String name, String path) {
			this.id = id;
			this.name = name;
			this.path = path;
		}
	}

	static final class LibraryStore {
		private final Path file;
		private final boolean log;
		private final List<StoredLibrary> libraries = new ArrayList<>();
		private boolean loaded;
		private boolean loadFailed;

		LibraryStore(Path file, boolean log) {
			this.file = file;
			this.log = log;
		}

		synchronized void load() {
			if (loaded) {
				return;
			}
			loaded = true;
			Path path = file();
			if (!Files.isRegularFile(path)) {
				return;
			}
			try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
				List<StoredLibrary> parsed = readLibraries(reader);
				libraries.clear();
				libraries.addAll(parsed);
				loadFailed = false;
			} catch (Exception e) {
				libraries.clear();
				loadFailed = true;
				warn("could not read libraries.json", e);
			}
		}

		synchronized boolean isLoadFailed() {
			load();
			return loadFailed;
		}

		synchronized List<StoredLibrary> entries() {
			load();
			return List.copyOf(libraries);
		}

		synchronized void addEntry(StoredLibrary stored) throws IOException {
			load();
			if (loadFailed) {
				throw new IOException("libraries.json could not be loaded; refusing to overwrite");
			}
			libraries.add(stored);
			try {
				save();
			} catch (IOException e) {
				libraries.remove(libraries.size() - 1);
				throw e;
			}
		}

		synchronized boolean removeById(String id) {
			load();
			if (loadFailed || id == null) {
				return false;
			}
			int index = -1;
			for (int i = 0; i < libraries.size(); i++) {
				if (id.equals(libraries.get(i).id)) {
					index = i;
					break;
				}
			}
			if (index < 0) {
				return false;
			}
			StoredLibrary removed = libraries.remove(index);
			try {
				save();
				return true;
			} catch (IOException e) {
				libraries.add(index, removed);
				warn("could not save libraries.json", e);
				return false;
			}
		}

		private void save() throws IOException {
			if (loadFailed) {
				throw new IOException("libraries.json could not be loaded");
			}
			writeLibrariesAtomically(file(), libraries);
		}

		private Path file() {
			return file != null ? file : configFile();
		}

		private void warn(String message, Throwable error) {
			if (log) {
				CinemaLog.warn(CinemaLog.MEDIA, message, error);
			}
		}
	}
}
