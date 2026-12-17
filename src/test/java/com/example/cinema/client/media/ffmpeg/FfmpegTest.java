package com.example.cinema.client.media.ffmpeg;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FfmpegTest {
	private static final String HELPER = """
		import java.nio.file.Files;
		import java.nio.file.Path;

		public final class CaptureHelper {
			public static void main(String[] args) throws Exception {
				switch (args[0]) {
					case "ok" -> System.out.println("hello");
					case "fail" -> {
						System.out.println("boom");
						System.exit(3);
					}
					case "hang" -> {
						Files.writeString(Path.of(args[1]),
							Long.toString(ProcessHandle.current().pid()));
						System.out.println("started");
						System.out.flush();
						Thread.sleep(60000L);
					}
					case "noisy" -> {
						for (int i = 0; i < 1_000_000; i++) {
							System.out.print('x');
						}
						System.out.flush();
					}
					default -> throw new IllegalArgumentException(args[0]);
				}
			}
		}
		""";

	@Test
	void capturesOutputAndReportsNonZeroExit(@TempDir Path temp) throws Exception {
		Path classes = compileHelper(temp);
		String output = Ffmpeg.runCapture(javaCommand(classes, "ok"), 10);
		assertEquals("hello" + System.lineSeparator(), output);

		IOException failure = assertThrows(IOException.class,
			() -> Ffmpeg.runCapture(javaCommand(classes, "fail"), 10));
		assertTrue(failure.getMessage().contains("failed (3)"),
			failure.getMessage());
		assertTrue(failure.getMessage().contains("boom"), failure.getMessage());
	}

	@Test
	void timeoutKillsAHungProcessAndReturnsPromptly(@TempDir Path temp)
		throws Exception {
		Path classes = compileHelper(temp);
		Path pidFile = temp.resolve("pid.txt");
		long startNanos = System.nanoTime();
		IOException error = assertThrows(IOException.class,
			() -> Ffmpeg.runCapture(
				javaCommand(classes, "hang", pidFile.toString()), 2));
		long elapsedMillis = Duration.ofNanos(
			System.nanoTime() - startNanos).toMillis();
		assertTrue(error.getMessage().contains("timed out"), error.getMessage());
		assertTrue(elapsedMillis < 8_000L,
			"timeout should not wait for child stdout to close: " + elapsedMillis);

		String pidText = Files.readString(pidFile).trim();
		long pid = Long.parseLong(pidText);
		long deadline = System.currentTimeMillis() + 5_000L;
		boolean alive = true;
		while (System.currentTimeMillis() < deadline) {
			Optional<ProcessHandle> handle = ProcessHandle.of(pid);
			alive = handle.isPresent() && handle.get().isAlive();
			if (!alive) {
				break;
			}
			Thread.sleep(50L);
		}
		assertTrue(!alive, "hung process should be terminated");
	}

	@Test
	void outputCaptureIsBounded(@TempDir Path temp) throws Exception {
		Path classes = compileHelper(temp);
		String output = Ffmpeg.runCapture(javaCommand(classes, "noisy"), 10);
		assertTrue(output.length() <= Ffmpeg.MAX_CAPTURE_BYTES
			+ "\n[output truncated]".length() + 8,
			"capture must stay bounded: " + output.length());
		assertTrue(output.contains("[output truncated]"),
			"capture should mark truncation");
	}

	private static Path compileHelper(Path temp) throws IOException {
		JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
		assertNotNull(compiler, "tests require a full JDK compiler");
		Path source = temp.resolve("CaptureHelper.java");
		Files.writeString(source, HELPER);
		Path classes = temp.resolve("classes");
		Files.createDirectories(classes);
		int result = compiler.run(null, null, null,
			"-d", classes.toString(), source.toString());
		assertEquals(0, result, "helper compilation should succeed");
		return classes;
	}

	private static List<String> javaCommand(Path classes, String... args) {
		String executable = Path.of(System.getProperty("java.home"), "bin",
			System.getProperty("os.name", "").toLowerCase().contains("win")
				? "java.exe" : "java").toString();
		List<String> command = new java.util.ArrayList<>();
		command.add(executable);
		command.add("-cp");
		command.add(classes.toString());
		command.add("CaptureHelper");
		command.addAll(List.of(args));
		return command;
	}
}
