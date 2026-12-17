package com.example.cinema.client.media;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LibraryRegistryStoreTest {
	@TempDir
	Path tempDir;

	@Test
	void readLibrariesRejectsCorruptOrMissingList() {
		assertThrows(IOException.class, () ->
			LibraryRegistry.readLibraries(new StringReader("{ not json")));
		assertThrows(IOException.class, () ->
			LibraryRegistry.readLibraries(new StringReader("{}")));
		assertThrows(IOException.class, () ->
			LibraryRegistry.readLibraries(new StringReader("null")));
	}

	@Test
	void readLibrariesSkipsDefaultDuplicateAndInvalidEntries() throws Exception {
		String json = """
			{
			  "libraries": [
			    {"id": "default", "name": "Default clone", "path": "C:/default"},
			    {"id": "music", "name": "Music", "path": "C:/music"},
			    {"id": "music", "name": "Duplicate", "path": "C:/dup"},
			    {"id": "", "name": "Empty id", "path": "C:/empty"},
			    {"id": "bad/id", "name": "Slash", "path": "C:/bad"},
			    {"id": "blank-name", "name": "  ", "path": "C:/blank"},
			    {"id": "blank-path", "name": "No path", "path": " "},
			    {"id": "bad-path", "name": "Bad path", "path": "C:/bad\\u0000path"},
			    {"id": "docs", "name": "Docs", "path": "C:/docs"},
			    null
			  ]
			}
			""";

		List<LibraryRegistry.StoredLibrary> entries =
			LibraryRegistry.readLibraries(new StringReader(json));

		assertEquals(2, entries.size());
		assertEquals("music", entries.get(0).id);
		assertEquals("Music", entries.get(0).name);
		assertEquals("C:/music", entries.get(0).path);
		assertEquals("docs", entries.get(1).id);
		assertEquals("Docs", entries.get(1).name);
	}

	@Test
	void validatesLibraryIds() {
		assertTrue(LibraryRegistry.isValidLibraryId("music"));
		assertTrue(LibraryRegistry.isValidLibraryId("yt-dlp"));
		assertTrue(LibraryRegistry.isValidLibraryId("library_2"));
		assertFalse(LibraryRegistry.isValidLibraryId("default"));
		assertFalse(LibraryRegistry.isValidLibraryId("DEFAULT"));
		assertFalse(LibraryRegistry.isValidLibraryId("Default"));
		assertFalse(LibraryRegistry.isValidLibraryId(""));
		assertFalse(LibraryRegistry.isValidLibraryId(null));
		assertFalse(LibraryRegistry.isValidLibraryId("bad/id"));
		assertFalse(LibraryRegistry.isValidLibraryId("bad.id"));
		assertFalse(LibraryRegistry.isValidLibraryId(".."));
	}

	@Test
	void corruptStoreRefusesAddAndPreservesFile() throws Exception {
		Path file = tempDir.resolve("libraries.json");
		String corrupt = "{ broken";
		Files.writeString(file, corrupt);
		LibraryRegistry.LibraryStore store =
			new LibraryRegistry.LibraryStore(file, false);

		assertTrue(store.isLoadFailed());
		assertTrue(store.entries().isEmpty());
		assertThrows(IOException.class, () -> store.addEntry(
			new LibraryRegistry.StoredLibrary("music", "Music", "C:/music")));
		assertFalse(store.removeById("music"));
		assertEquals(corrupt, Files.readString(file));
		assertNoTempFiles(tempDir);
	}

	@Test
	void storeRoundTripAndRemovePersistAtomically() throws Exception {
		Path dir = tempDir.resolve("cinema");
		Path file = dir.resolve("libraries.json");
		LibraryRegistry.LibraryStore store =
			new LibraryRegistry.LibraryStore(file, false);

		assertTrue(store.entries().isEmpty());
		store.addEntry(new LibraryRegistry.StoredLibrary("music", "Music", "C:/music"));

		assertTrue(Files.isRegularFile(file));
		assertTrue(Files.readString(file).contains("\"music\""));
		assertNoTempFiles(dir);

		LibraryRegistry.LibraryStore reloaded =
			new LibraryRegistry.LibraryStore(file, false);
		List<LibraryRegistry.StoredLibrary> entries = reloaded.entries();
		assertEquals(1, entries.size());
		assertEquals("music", entries.get(0).id);
		assertEquals("Music", entries.get(0).name);
		assertEquals("C:/music", entries.get(0).path);

		assertTrue(reloaded.removeById("music"));
		assertFalse(reloaded.removeById("missing"));
		assertTrue(new LibraryRegistry.LibraryStore(file, false).entries().isEmpty());
		assertNoTempFiles(dir);
	}

	@Test
	void atomicWriteReplacesFileWithoutLeavingTemporaryFiles() throws Exception {
		Path dir = tempDir.resolve("atomic");
		Files.createDirectories(dir);
		Path file = dir.resolve("libraries.json");
		Files.writeString(file, "old content");

		LibraryRegistry.writeLibrariesAtomically(file, List.of(
			new LibraryRegistry.StoredLibrary("music", "Music", "C:/music")));

		assertTrue(Files.readString(file).contains("\"music\""));
		assertNoTempFiles(dir);
	}

	@Test
	void atomicWriteFailuresThrowAndCleanTemporaryFiles() throws Exception {
		Path blockedParent = tempDir.resolve("blocked");
		Files.writeString(blockedParent, "file");
		Path blockedTarget = blockedParent.resolve("libraries.json");
		assertThrows(IOException.class, () ->
			LibraryRegistry.writeLibrariesAtomically(blockedTarget, List.of()));

		Path directoryTarget = tempDir.resolve("target.json");
		Files.createDirectories(directoryTarget);
		Files.writeString(directoryTarget.resolve("keep.txt"), "keep");
		assertThrows(IOException.class, () ->
			LibraryRegistry.writeLibrariesAtomically(directoryTarget, List.of(
				new LibraryRegistry.StoredLibrary("music", "Music", "C:/music"))));
		assertTrue(Files.isDirectory(directoryTarget));
		assertNoTempFiles(tempDir);
	}

	private static void assertNoTempFiles(Path dir) throws IOException {
		try (Stream<Path> files = Files.list(dir)) {
			assertFalse(files.anyMatch(
				path -> path.getFileName().toString().endsWith(".tmp")));
		}
	}
}
