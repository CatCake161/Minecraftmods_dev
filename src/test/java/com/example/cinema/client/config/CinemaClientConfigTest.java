package com.example.cinema.client.config;

import com.example.cinema.client.media.audio.AcousticScale;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CinemaClientConfigTest {
	@TempDir
	Path tempDir;

	@AfterEach
	void restoreAcousticScale() {
		AcousticScale.setMetersPerBlock(
			CinemaClientConfig.DEFAULT_METERS_PER_BLOCK);
	}

	@Test
	void atomicSaveRoundTripsAndLeavesNoTemporaryFiles() throws Exception {
		Path file = tempDir.resolve("cinema.json");
		CinemaClientConfig config = CinemaClientConfig.loadFrom(file);
		config.setScreenMaxSize(30);
		config.setMetersPerBlock(2.0);
		config.setLateReverb(false);
		config.setRayTracingEnabled(false);
		config.setFfmpegPath("tools/ffmpeg/bin");
		assertTrue(config.saveTo(file));
		String json = Files.readString(file, StandardCharsets.UTF_8);
		assertTrue(json.contains("\"configVersion\": " + 9));
		try (Stream<Path> files = Files.list(tempDir)) {
			List<Path> names = files.toList();
			assertEquals(1, names.size());
			assertEquals(file, names.get(0));
		}
		CinemaClientConfig loaded = CinemaClientConfig.loadFrom(file);
		assertEquals(30, loaded.screenMaxSize());
		assertEquals(2.0, loaded.metersPerBlock(), 1.0e-9);
		assertFalse(loaded.lateReverb());
		assertFalse(loaded.rayTracingEnabled());
		assertEquals("tools/ffmpeg/bin", loaded.ffmpegPath());
	}

	@Test
	void corruptFieldRollsBackWholeConfigToDefaults() throws Exception {
		Path file = tempDir.resolve("cinema.json");
		Files.writeString(file, "{\"configVersion\":9,"
			+ "\"screenMaxSize\":40,\"metersPerBlock\":2.5,"
			+ "\"rayTraceRays\":\"not-a-number\"}",
			StandardCharsets.UTF_8);
		CinemaClientConfig loaded = CinemaClientConfig.loadFrom(file);
		assertEquals(CinemaClientConfig.DEFAULT_SCREEN_MAX_SIZE,
			loaded.screenMaxSize());
		assertEquals(CinemaClientConfig.DEFAULT_METERS_PER_BLOCK,
			loaded.metersPerBlock(), 1.0e-9);
	}

	@Test
	void nonFiniteValuesFallBackToFieldDefaults() {
		CinemaClientConfig config = CinemaClientConfig.loadFrom(
			tempDir.resolve("missing.json"));
		config.setMetersPerBlock(Double.NaN);
		config.setAirTemperatureC(Double.POSITIVE_INFINITY);
		config.setAirHumidityPercent(Double.NEGATIVE_INFINITY);
		config.setDiffractionGainDb(Double.NaN);
		config.setReflectionMoveThresholdMeters(Double.NaN);
		config.setLatePathMoveThresholdMeters(Double.NaN);
		config.setLimiterCeilingDb(Double.NaN);
		config.setLimiterReleaseSeconds(Double.POSITIVE_INFINITY);
		assertEquals(CinemaClientConfig.DEFAULT_METERS_PER_BLOCK,
			config.metersPerBlock(), 1.0e-9);
		assertEquals(CinemaClientConfig.DEFAULT_AIR_TEMPERATURE_C,
			config.airTemperatureC(), 1.0e-9);
		assertEquals(CinemaClientConfig.DEFAULT_AIR_HUMIDITY_PERCENT,
			config.airHumidityPercent(), 1.0e-9);
		assertEquals(CinemaClientConfig.DEFAULT_DIFFRACTION_GAIN_DB,
			config.diffractionGainDb(), 1.0e-9);
		assertEquals(CinemaClientConfig.DEFAULT_REFLECTION_MOVE_THRESHOLD_METERS,
			config.reflectionMoveThresholdMeters(), 1.0e-9);
		assertEquals(CinemaClientConfig.DEFAULT_LATE_PATH_MOVE_THRESHOLD_METERS,
			config.latePathMoveThresholdMeters(), 1.0e-9);
		assertEquals(CinemaClientConfig.DEFAULT_LIMITER_CEILING_DB,
			config.limiterCeilingDb(), 1.0e-9);
		assertEquals(CinemaClientConfig.DEFAULT_LIMITER_RELEASE_SECONDS,
			config.limiterReleaseSeconds(), 1.0e-9);
	}

	@Test
	void migrationPersistsVersionAndDoesNotRepeat() throws Exception {
		Path file = tempDir.resolve("cinema.json");
		Files.writeString(file, "{\"configVersion\":1,"
			+ "\"screenMaxSize\":24,\"lateReverb\":true,"
			+ "\"rayTracingEnabled\":false}",
			StandardCharsets.UTF_8);
		CinemaClientConfig migrated = CinemaClientConfig.loadFrom(file);
		assertEquals(24, migrated.screenMaxSize());
		assertFalse(migrated.lateReverb());
		assertTrue(migrated.rayTracingEnabled());
		String persisted = Files.readString(file, StandardCharsets.UTF_8);
		assertTrue(persisted.contains("\"configVersion\": 9"));
		assertTrue(persisted.contains("\"lateReverb\": false"));
		assertTrue(persisted.contains("\"rayTracingEnabled\": true"));
		Files.writeString(file, persisted
			.replace("\"lateReverb\": false", "\"lateReverb\": true")
			.replace("\"rayTracingEnabled\": true",
				"\"rayTracingEnabled\": false"),
			StandardCharsets.UTF_8);
		CinemaClientConfig reloaded = CinemaClientConfig.loadFrom(file);
		assertTrue(reloaded.lateReverb());
		assertFalse(reloaded.rayTracingEnabled());
	}

	@Test
	void glFinishOverrideRequiresTruePropertyValue() {
		String oldFinish = System.getProperty(
			CinemaClientConfig.VIDEO_GL_FINISH_PROPERTY);
		try {
			assertGlFinishOverride(null, false);
			assertGlFinishOverride("true", true);
			assertGlFinishOverride("TRUE", true);
			assertGlFinishOverride("false", false);
			assertGlFinishOverride("", false);
			assertGlFinishOverride("1", false);
			assertGlFinishOverride("yes", false);
			assertGlFinishOverride(" true ", false);
		} finally {
			restoreProperty(CinemaClientConfig.VIDEO_GL_FINISH_PROPERTY,
				oldFinish);
		}
	}

	@Test
	void legacyFfmpegShowInfoKeyIsIgnoredAndNoLongerSaved() throws Exception {
		Path file = tempDir.resolve("legacy-showinfo.json");
		Files.writeString(file, "{\"configVersion\":9,"
			+ "\"ffmpegShowInfo\":true,\"screenMaxSize\":24}",
			StandardCharsets.UTF_8);
		CinemaClientConfig loaded = CinemaClientConfig.loadFrom(file);
		assertEquals(24, loaded.screenMaxSize());
		Path saved = tempDir.resolve("saved.json");
		assertTrue(loaded.saveTo(saved));
		String json = Files.readString(saved, StandardCharsets.UTF_8);
		assertFalse(json.contains("ffmpegShowInfo"));
	}

	private static void assertGlFinishOverride(String value,
											   boolean expected) {
		setProperty(CinemaClientConfig.VIDEO_GL_FINISH_PROPERTY, value);
		assertEquals(expected, CinemaClientConfig.glFinishOverride(),
			"glFinishOverride for " + value);
	}

	private static void setProperty(String name, String value) {
		if (value == null) {
			System.clearProperty(name);
		} else {
			System.setProperty(name, value);
		}
	}

	private static void restoreProperty(String name, String value) {
		setProperty(name, value);
	}
}
