package com.example.cinema.client.media.audio.dsp;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CudaFirDemoContractTest {
	private static final String PTX_PATH =
		"src/main/resources/assets/cinema/audio/fir_conv.ptx";
	private static final String DEMO_PATH =
		"docs/examples/cuda_audio/CudaFirDemo.java";

	@Test
	void packagedPtxExposesSevenParameterCrossfadeAbi() throws IOException {
		String ptx = Files.readString(repoFile(PTX_PATH));
		Matcher entry = Pattern.compile(
			"(?s)\\.visible\\s+\\.entry\\s+fir_conv\\s*\\((.*?)\\)")
			.matcher(ptx);
		assertTrue(entry.find(), "missing fir_conv entry");
		Matcher param = Pattern.compile(
			"\\.param\\s+\\.(u\\d+)\\s+fir_conv_param_(\\d+)\\s*,?")
			.matcher(entry.group(1));
		List<String> types = new ArrayList<>();
		int index = 0;
		while (param.find()) {
			assertEquals(String.valueOf(index), param.group(2),
				"PTX parameter order");
			types.add(param.group(1));
			index++;
		}
		assertEquals(List.of("u64", "u64", "u64", "u64", "u64",
			"u32", "u32"), types);
	}

	@Test
	void demoKernelMirrorsPackagedCrossfadeContract() throws IOException {
		String source = normalize(Files.readString(repoFile(DEMO_PATH)));
		String kernel = normalize(kernelSource(source));
		assertTrue(kernel.contains("fir_conv( const float* __restrict__ input,"
			+ " const float* __restrict__ taps,"
			+ " const float* __restrict__ oldTaps,"
			+ " float* __restrict__ output,"
			+ " const int* __restrict__ fade,"
			+ " int frames, int tapCount) { int stream = blockIdx.x;"));
		assertTrue(kernel.contains("int remaining = fade[stream];"));
		assertTrue(kernel.contains(
			"if (remaining >= 1 && n < remaining) {"));
		assertTrue(kernel.contains(
			"const float* old = oldTaps + (long)stream * tapCount;"));
		assertTrue(kernel.contains(
			"float oldWeight = (float)(remaining - 1 - n) / 1023.0f;"));
		assertTrue(kernel.contains(
			"cur = fmaf(cur, 1.0f - oldWeight, oldAcc * oldWeight);"));
	}

	@Test
	void demoLauncherUsesSevenAbiSlotsAndExercisesFadeCases()
		throws IOException {
		String source = normalize(Files.readString(repoFile(DEMO_PATH)));
		assertTrue(source.contains(
			"private static final int CROSSFADE_FRAMES = 1024;"));
		assertTrue(source.contains(
			"private static final int[] FADE_PATTERN ="
			+ " {0, CROSSFADE_FRAMES, 257, 2, 1};"));
		assertTrue(source.contains(
			"fade[stream] = FADE_PATTERN[stream % FADE_PATTERN.length];"));
		assertTrue(source.contains(
			"private static Memory kernelParams(long input, long taps,"
			+ " long oldTaps, long output, long fade, int frames,"
			+ " int tapCount) {"));
		assertTrue(source.contains(
			"Memory params = new Memory((long) pointerSize * 7);"));
		assertTrue(source.contains(
			"params.setPointer(pointerSize * 4L, argFade);"));
		assertTrue(source.contains(
			"params.setPointer(pointerSize * 5L, argFrames);"));
		assertTrue(source.contains(
			"params.setPointer(pointerSize * 6L, argTapsCount);"));
		assertTrue(source.contains(
			"fillInputs(input, taps, oldTaps, fade);"));
		assertTrue(source.contains(
			"max |GPU-CPU|: %.6f (all streams, crossfade)%n"));
	}

	private static String kernelSource(String source) {
		int start = source.indexOf("KERNEL_SOURCE = \"\"\"");
		assertTrue(start >= 0, "missing KERNEL_SOURCE");
		int bodyStart = source.indexOf("\"\"\"", start) + 3;
		int end = source.indexOf("\"\"\";", bodyStart);
		assertNotNull(end, "unterminated KERNEL_SOURCE");
		assertTrue(end > bodyStart, "empty KERNEL_SOURCE");
		return source.substring(bodyStart, end);
	}

	private static String normalize(String source) {
		return source.replaceAll("\\s+", " ").trim();
	}

	private static Path repoFile(String relative) throws IOException {
		Path current = Path.of("").toAbsolutePath().normalize();
		while (current != null) {
			Path candidate = current.resolve(relative);
			if (Files.isRegularFile(candidate)) {
				return candidate;
			}
			current = current.getParent();
		}
		throw new IOException("missing repository file: " + relative);
	}
}
