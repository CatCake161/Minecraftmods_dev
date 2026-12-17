package com.example.cinema.client.media;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MediaLibraryPathTest {
	@TempDir
	Path tempDir;

	@Test
	void resolveLibraryPathEnforcesContainmentAndReservedDefaultLib() throws Exception {
		Path root = tempDir.resolve("default");
		LibraryRegistry.Library library = library("default", root);
		Path file = root.resolve("movies").resolve("clip.mp4");
		Files.createDirectories(file.getParent());
		Files.writeString(file, "video");
		Path reserved = root.resolve("lib").resolve("secret.mp4");
		Files.createDirectories(reserved.getParent());
		Files.writeString(reserved, "reserved");

		assertEquals(file.toAbsolutePath().normalize(),
			MediaLibrary.resolveLibraryPath(library, "movies\\clip.mp4", "movies\\clip.mp4"));
		assertThrows(IOException.class, () ->
			MediaLibrary.resolveLibraryPath(library, "movies/../clip.mp4", "movies/../clip.mp4"));
		assertThrows(IOException.class, () ->
			MediaLibrary.resolveLibraryPath(library, "lib/secret.mp4", "lib/secret.mp4"));
		assertThrows(IOException.class, () ->
			MediaLibrary.resolveLibraryPath(library, "Lib/secret.mp4", "Lib/secret.mp4"));
		assertThrows(IOException.class, () ->
			MediaLibrary.resolveLibraryPath(library, "missing.mp4", "missing.mp4"));

		Path externalRoot = tempDir.resolve("external");
		LibraryRegistry.Library external = library("ext", externalRoot);
		Path externalLibFile = externalRoot.resolve("lib").resolve("song.mp3");
		Files.createDirectories(externalLibFile.getParent());
		Files.writeString(externalLibFile, "audio");
		assertEquals(externalLibFile.toAbsolutePath().normalize(),
			MediaLibrary.resolveLibraryPath(external, "lib/song.mp3", "lib/ext/lib/song.mp3"));
	}

	@Test
	void libraryKeyFormatsDefaultAndExternalKeysAndRejectsEscapes() throws Exception {
		Path root = tempDir.resolve("default");
		LibraryRegistry.Library library = library("default", root);
		Path movie = root.resolve("movies").resolve("clip.mp4");
		Files.createDirectories(movie.getParent());
		Files.writeString(movie, "video");
		assertEquals("movies/clip.mp4", MediaLibrary.libraryKey(library, movie));

		Path reserved = root.resolve("lib").resolve("hidden.mp4");
		Files.createDirectories(reserved.getParent());
		Files.writeString(reserved, "video");
		assertThrows(IOException.class, () -> MediaLibrary.libraryKey(library, reserved));
		assertThrows(IOException.class, () ->
			MediaLibrary.libraryKey(library, tempDir.resolve("outside.mp4")));
		assertThrows(IOException.class, () ->
			MediaLibrary.libraryKey(library, root.resolve("trailing.")));

		Path externalRoot = tempDir.resolve("external");
		LibraryRegistry.Library external = library("ext", externalRoot);
		Path externalFile = externalRoot.resolve("clip.mp4");
		Files.writeString(externalFile, "video");
		assertEquals("lib/ext/clip.mp4", MediaLibrary.libraryKey(external, externalFile));
	}

	@Test
	void listFiltersHiddenAndNonMediaBeforeApplyingLimit() throws Exception {
		Path root = tempDir.resolve("default");
		LibraryRegistry.Library library = library("default", root);
		Files.writeString(root.resolve(".hidden.mp4"), "");
		Files.writeString(root.resolve("desktop.ini"), "");
		Path reservedDir = root.resolve("lib");
		Files.createDirectories(reservedDir);
		Files.writeString(reservedDir.resolve("secret.mp4"), "");
		for (int i = 0; i < 260; i++) {
			Files.writeString(root.resolve(String.format("000-note-%03d.txt", i)), "");
		}
		for (int i = 0; i < 260; i++) {
			Files.writeString(root.resolve(String.format("video-%03d.mp4", i)), "");
		}

		List<MediaLibrary.Entry> entries = MediaLibrary.listLibrary(library, "");
		assertEquals(MediaLibrary.MAX_LIST_ENTRIES, entries.size());
		assertEquals("video-000.mp4", entries.get(0).name());
		assertEquals("video-249.mp4", entries.get(entries.size() - 1).name());
		for (MediaLibrary.Entry entry : entries) {
			assertFalse(entry.directory());
			assertTrue(entry.key().startsWith("video-"));
			assertTrue(entry.name().endsWith(".mp4"));
		}
		assertThrows(IOException.class, () -> MediaLibrary.listLibrary(library, "lib"));
	}

	@Test
	void listOrdersDirectoriesFirstAndFormatsExternalKeys() throws Exception {
		Path root = tempDir.resolve("default");
		LibraryRegistry.Library library = library("default", root);
		Files.createDirectories(root.resolve("Zdir"));
		Files.createDirectories(root.resolve("adir"));
		Files.writeString(root.resolve("clip.mp4"), "");
		List<MediaLibrary.Entry> entries = MediaLibrary.listLibrary(library, "");
		assertEquals(3, entries.size());
		assertTrue(entries.get(0).directory());
		assertEquals("adir", entries.get(0).name());
		assertEquals("Zdir", entries.get(1).name());
		assertEquals("clip.mp4", entries.get(2).name());
		assertEquals("adir", entries.get(0).key());

		Path externalRoot = tempDir.resolve("external");
		LibraryRegistry.Library external = library("ext", externalRoot);
		Path sub = externalRoot.resolve("subdir");
		Files.createDirectories(sub);
		Files.writeString(sub.resolve("track.mp3"), "");
		Files.writeString(externalRoot.resolve("clip.mp4"), "");
		List<MediaLibrary.Entry> rootEntries = MediaLibrary.listLibrary(external, "");
		assertEquals(2, rootEntries.size());
		assertTrue(rootEntries.get(0).directory());
		assertEquals("subdir", rootEntries.get(0).name());
		assertEquals("lib/ext/subdir", rootEntries.get(0).key());
		assertEquals("lib/ext/clip.mp4", rootEntries.get(1).key());
		List<MediaLibrary.Entry> subEntries = MediaLibrary.listLibrary(external, "subdir");
		assertEquals(1, subEntries.size());
		assertEquals("lib/ext/subdir/track.mp3", subEntries.get(0).key());
		assertEquals("subdir", subEntries.get(0).folder());
	}

	@Test
	void symlinkEscapeIsRejected() throws Exception {
		Path root = tempDir.resolve("default");
		LibraryRegistry.Library library = library("default", root);
		Path outside = tempDir.resolve("outside.mp4");
		Files.writeString(outside, "video");
		Path link = root.resolve("escape.mp4");
		boolean linked = false;
		try {
			Files.createSymbolicLink(link, outside);
			linked = true;
		} catch (IOException | UnsupportedOperationException e) {
			linked = false;
		}
		Assumptions.assumeTrue(linked, "symbolic links are unavailable");

		assertThrows(IOException.class, () ->
			MediaLibrary.resolveLibraryPath(library, "escape.mp4", "escape.mp4"));
		assertThrows(IOException.class, () -> MediaLibrary.libraryKey(library, link));
		assertTrue(MediaLibrary.listLibrary(library, "").isEmpty());
	}

	private static LibraryRegistry.Library library(String id, Path root) throws IOException {
		Files.createDirectories(root);
		return new LibraryRegistry.Library(id, id, root.toAbsolutePath().normalize());
	}
}
