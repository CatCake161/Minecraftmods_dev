package com.example.cinema.client.media.audio.playback;

import com.example.cinema.client.media.audio.dsp.FirBackend;
import com.example.cinema.client.media.audio.dsp.MinimumPhaseFir;
import com.example.cinema.client.media.audio.reflection.LateReflectionBus;
import com.example.cinema.client.media.audio.rir.LowFrequencyPath;
import com.example.cinema.client.media.audio.rir.LowRirSet;
import com.example.cinema.client.media.audio.rir.Lr4Crossover;
import com.example.cinema.client.media.audio.rir.SpatialRir;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.FloatBuffer;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * OpenAL-free engine tests: layout publication and FIR backend lifetime.
 *
 * <p>The engine is never started here, so no OpenAL context, source or device
 * is touched. The audio thread itself (queueing, clock) still needs a manual
 * in-game run.
 */
class CinemaAudioEngineTest {
	@Test
	void zeroSourceLayoutIsPublishedWithoutThrowing() throws Exception {
		CinemaAudioEngine engine = new CinemaAudioEngine(new RecordingBackend());
		try {
			float[][] positions = {{-1.0f, 0.0f, -2.0f}, {1.0f, 0.0f, -2.0f}};
			engine.setChannelLayout(new int[]{0, 1}, positions,
				new float[]{1.0f, 1.0f}, null, null, null, null);
			assertEquals(2, publishedDirectSourceCount(engine));

			// A receiver with no wired speakers is a valid layout. It must
			// publish as one atomic snapshot instead of leaving a half-empty
			// array set behind, and it must not throw.
			engine.setChannelLayout(new int[0], new float[0][], null, null,
				null, null, null);
			assertEquals(0, publishedDirectSourceCount(engine));
		} finally {
			engine.close();
		}
	}

	@Test
	void r3WorkspaceAndLateTapSnapshotsArePreparedOffAudioThread()
		throws Exception {
		CinemaAudioEngine engine = new CinemaAudioEngine(
			new RecordingBackend());
		try {
			Method ensure = CinemaAudioEngine.class.getDeclaredMethod(
				"ensureR3Paths", int.class);
			ensure.setAccessible(true);
			ensure.invoke(engine, 2);
			Object directMatrix = getField(engine, "directMatrix");
			Object fixedMatrix = getField(engine, "r3DirectMatrix");
			assertSame(fixedMatrix, directMatrix);
			Lr4Crossover[] crossovers = (Lr4Crossover[]) getField(engine,
				"r3DirectCrossovers");
			assertSame(crossovers[2], getField(engine, "directCrossover"));
			ensure.invoke(engine, 3);
			assertSame(crossovers[3], getField(engine, "directCrossover"));
			assertSame(fixedMatrix, getField(engine, "directMatrix"));
			ensure.invoke(engine, 2);
			assertSame(crossovers[2], getField(engine, "directCrossover"));

			engine.setLateReflectionTaps(List.of(
				new LateReflectionBus.Tap(0, 0.01, 0.5, 7_000.0)),
				0.1, 0.0f);
			assertNotNull(getField(engine, "preparedLateBusTaps"));
			assertNotNull(getField(engine, "preparedLateRequest"));
		} finally {
			engine.close();
		}
	}

	@Test
	void r3LowGainRejectsNonFiniteAndClamps() {
		CinemaAudioEngine engine = new CinemaAudioEngine(new RecordingBackend());
		try {
			engine.setR3LowGainDb(Float.NaN);
			assertEquals(1.0f, engine.r3LowGainLinear(), 1.0e-6f);
			engine.setR3LowGainDb(Float.POSITIVE_INFINITY);
			assertEquals(1.0f, engine.r3LowGainLinear(), 1.0e-6f);
			engine.setR3LowGainDb(Float.NEGATIVE_INFINITY);
			assertEquals(1.0f, engine.r3LowGainLinear(), 1.0e-6f);
			engine.setR3LowGainDb(-6.0f);
			assertEquals((float) Math.pow(10.0, -6.0 / 20.0),
				engine.r3LowGainLinear(), 1.0e-6f);
			engine.setR3LowGainDb(100.0f);
			assertEquals((float) Math.pow(10.0, 24.0 / 20.0),
				engine.r3LowGainLinear(), 1.0e-4f);
			engine.setR3LowGainDb(-100.0f);
			assertEquals((float) Math.pow(10.0, -24.0 / 20.0),
				engine.r3LowGainLinear(), 1.0e-6f);
		} finally {
			engine.close();
		}
	}

	@Test
	void float32StagingSilencesNonFiniteSamples() {
		FloatBuffer target = FloatBuffer.allocate(8);
		target.put(new float[]{9.0f, 9.0f, 9.0f, 9.0f, 9.0f});
		target.flip();
		CinemaAudioEngine.putFiniteSamples(target, new float[]{
			0.25f, Float.NaN, Float.POSITIVE_INFINITY,
			Float.NEGATIVE_INFINITY, -0.5f}, 5);
		float[] actual = new float[5];
		assertEquals(0, target.position());
		assertEquals(5, target.limit());
		target.get(actual);
		assertArrayEquals(new float[]{0.25f, 0.0f, 0.0f, 0.0f, -0.5f},
			actual, 0.0f);
	}

	@Test
	void clockCompensatesSourceZeroDirectDelay() {
		assertEquals(10.25, CinemaAudioEngine.clockPtsForSource(
			10.0, 0.5, 0.05, true, 0.2), 1.0e-9);
		assertEquals(10.3, CinemaAudioEngine.clockPtsForSource(
			10.0, 0.5, 0.05, false, 0.2), 1.0e-9);
		assertEquals(10.45, CinemaAudioEngine.clockPtsForSource(
			10.0, 0.5, 0.05, true, Double.NaN), 1.0e-9);
		assertEquals(10.3, CinemaAudioEngine.clockPtsForSource(
			10.0, 0.5, Double.NaN, true, 0.2), 1.0e-9);
		assertEquals(0.0, CinemaAudioEngine.clockPtsForSource(
			0.0, 0.1, 0.0, false, 0.2), 0.0);
		assertEquals(0.0, CinemaAudioEngine.clockPtsForSource(
			Double.NaN, 0.5, 0.0, false, 0.2), 0.0);
	}

	@Test
	void resetQueueKeepsIndependentRequestsAndLatches() {
		CinemaAudioEngine.ResetQueue queue = new CinemaAudioEngine.ResetQueue();
		CinemaAudioEngine.ResetQueue.Request first = queue.enqueue(1.5, true);
		CinemaAudioEngine.ResetQueue.Request second =
			queue.enqueue(Double.NaN, false);
		CinemaAudioEngine.ResetQueue.Request third = queue.enqueue(-3.0, false);
		assertEquals(1L, first.generation());
		assertEquals(2L, second.generation());
		assertEquals(3L, third.generation());
		assertEquals(1.5, first.startPts(), 0.0);
		assertEquals(0.0, second.startPts(), 0.0);
		assertEquals(0.0, third.startPts(), 0.0);
		assertTrue(first.fullReset());
		assertFalse(second.fullReset());
		assertSame(first, queue.poll());
		first.done().countDown();
		assertEquals(0L, first.done().getCount());
		assertEquals(1L, second.done().getCount());
		assertEquals(1L, third.done().getCount());
		assertSame(second, queue.poll());
		second.done().countDown();
		queue.failAll();
		assertEquals(0L, second.done().getCount());
		assertEquals(0L, third.done().getCount());
		assertNull(queue.poll());
	}

	@Test
	void threadlessResetSanitizesStart() {
		CinemaAudioEngine engine = new CinemaAudioEngine(new RecordingBackend());
		try {
			engine.reset(2.5);
			assertEquals(2.5, engine.audiblePtsSeconds(), 0.0);
			engine.reset(Double.NaN);
			assertEquals(0.0, engine.audiblePtsSeconds(), 0.0);
			engine.reset(-4.0);
			assertEquals(0.0, engine.audiblePtsSeconds(), 0.0);
		} finally {
			engine.close();
		}
	}

	@Test
	void cleanupResetsButDoesNotCloseFirBackend() throws Exception {
		RecordingBackend backend = new RecordingBackend();
		CinemaAudioEngine engine = new CinemaAudioEngine(backend);
		try {
			// cleanup() backs reset(), flush() and the flush recovery path.
			// Closing the backend here would permanently disable the CUDA FIR
			// path for every later block of the same engine.
			Method cleanup = CinemaAudioEngine.class.getDeclaredMethod("cleanup");
			cleanup.setAccessible(true);
			cleanup.invoke(engine);

			assertFalse(backend.closed, "reset/flush must not close the FIR backend");
			assertEquals(1, backend.resetAllCalls);
		} finally {
			engine.close();
		}
	}

	@Test
	void cleanupDropsStaleOpenAlHandlesWhenContextIsUnavailable() throws Exception {
		CinemaAudioEngine engine = new CinemaAudioEngine(new RecordingBackend());
		try {
			int[] sources = (int[]) getField(engine, "sources");
			int[][] wetBuffers = (int[][]) getField(engine, "wetBuffers");
			int[] wetSources = (int[]) getField(engine, "wetSources");
			sources[0] = 0x1234;
			wetBuffers[0][0] = 0x5678;
			wetSources[0] = 0x9ABC;
			Method cleanup = CinemaAudioEngine.class.getDeclaredMethod("cleanup");
			cleanup.setAccessible(true);
			cleanup.invoke(engine);

			assertEquals(0, sources[0]);
			assertEquals(0, wetBuffers[0][0]);
			assertEquals(0, wetSources[0]);
			assertEquals(0, getField(engine, "directSourceCount"));
		} finally {
			engine.close();
		}
	}

	@Test
	void deviceRebuildResetsTransportButKeepsResumeRequest() throws Exception {
		CinemaAudioEngine engine = new CinemaAudioEngine(new RecordingBackend());
		try {
			setField(engine, "started", true);
			Method reset = CinemaAudioEngine.class.getDeclaredMethod(
				"resetTransportForDeviceRebuild");
			reset.setAccessible(true);
			reset.invoke(engine);

			assertFalse((boolean) getField(engine, "started"));
			assertTrue((boolean) getField(engine, "startRequested"));
			assertEquals(0L, getField(engine, "scheduledStartSystemNanos"));
		} finally {
			engine.close();
		}
	}

	@Test
	void cpuBackendStaysUsableAfterResetAll() {
		FirBackend backend = FirBackend.create(4, 2_048, 64);
		try {
			float[] input = new float[2_048];
			float[] output = new float[2_048];
			input[0] = 1.0f;

			backend.setFilter(0, MinimumPhaseFir.FLAT);
			backend.beginBlock(input.length);
			backend.process(0, input, 0, input.length, output);
			backend.endBlock();

			backend.resetAll();

			// This is the replay path after reset()/flush(): the same backend
			// must accept the next block instead of reporting "closed".
			backend.beginBlock(input.length);
			backend.process(0, input, 0, input.length, output);
			backend.endBlock();
			for (float value : output) {
				assertTrue(Float.isFinite(value));
			}
		} finally {
			backend.close();
		}
	}

	@Test
	void selectLateMatrixRowsClampsToBusCapacityAndSilencesInvalidRows() {
		int count = 32;
		int[] sources = new int[count];
		Arrays.fill(sources, 1);
		int[] mappings = new int[count];
		sources[2] = 0;
		mappings[1] = -1;
		float[][] lateForMix = new float[24][8];
		for (int row = 0; row < lateForMix.length; row++) {
			lateForMix[row][0] = row + 1;
		}
		float[][] lateMatrix = new float[count][];
		float[] silence = new float[8];
		CinemaAudioEngine.selectLateMatrixRows(count, sources, mappings,
			lateForMix, lateMatrix, silence);
		for (int source = 0; source < count; source++) {
			if (source == 1 || source == 2 || source >= 24) {
				assertSame(silence, lateMatrix[source],
					"row " + source + " should be silent");
			} else {
				assertSame(lateForMix[source], lateMatrix[source],
					"row " + source + " should use the late output");
			}
		}
	}

	@Test
	void mixLateCapsLateRowsAndUsesDedicatedLfeState() throws Exception {
		CinemaAudioEngine engine = new CinemaAudioEngine(new RecordingBackend());
		try {
			int count = 32;
			int frames = 128;
			setField(engine, "directSourceCount", count);
			int[] sources = (int[]) getField(engine, "sources");
			Arrays.fill(sources, 1);
			float[] directTargets = (float[]) getField(engine, "directTargets");
			Arrays.fill(directTargets, 1.0f);
			setField(engine, "appliedLateMatrixGain", 1.0f);

			float[][] direct = (float[][]) getField(engine, "directOutputScratch");
			for (int source = 0; source < count; source++) {
				Arrays.fill(direct[source], 0, frames, 0.0f);
			}
			Arrays.fill(direct[0], 0, frames, 1.0f);
			Arrays.fill(direct[1], 0, frames, 1.0f);
			Arrays.fill(direct[24], 0, frames, 2.0f);

			float[][] lateOutput = new float[count][frames];
			Arrays.fill(lateOutput[0], 1.0f);
			Arrays.fill(lateOutput[1], 0.5f);
			Arrays.fill(lateOutput[24], 3.0f);
			int[] mappings = new int[count];
			mappings[0] = 3;
			mappings[1] = 0;

			double[] wetState1 = (double[]) getField(engine, "wetLfeState1");
			double[] wetState2 = (double[]) getField(engine, "wetLfeState2");
			wetState1[0] = 123.0;
			wetState2[0] = 456.0;

			Method mixLate = CinemaAudioEngine.class.getDeclaredMethod("mixLate",
				float[][].class, int.class, int[].class);
			mixLate.setAccessible(true);
			mixLate.invoke(engine, lateOutput, frames, mappings);

			float scale = CinemaAudioEngine.OUTPUT_BASE_GAIN;
			float expectedNormal = 1.0f + 0.5f * scale;
			for (int i = 0; i < frames; i++) {
				assertEquals(expectedNormal, direct[1][i], 1.0e-5f);
				assertEquals(2.0f, direct[24][i], 1.0e-6f,
					"source beyond late bus capacity must not be mixed");
			}
			assertTrue(direct[0][0] > 1.0f && direct[0][0] < 1.0f + scale,
				"LFE row should be low-passed: " + direct[0][0]);
			assertEquals(123.0, wetState1[0], 0.0,
				"direct late LFE must not consume wet-output filter state");
			assertEquals(456.0, wetState2[0], 0.0);
			double[] lateState1 = (double[]) getField(engine, "lateLfeState1");
			assertTrue(lateState1[0] != 0.0);
		} finally {
			engine.close();
		}
	}

	@Test
	void resetDspStateResetsConvolutionsAndCrossoversButKeepsKernels()
		throws Exception {
		CinemaAudioEngine engine = new CinemaAudioEngine(new RecordingBackend());
		try {
			int frames = 128;
			float[] samples = new float[64];
			samples[1] = 1.0f;
			SpatialRir rir = new SpatialRir(48_000, 1,
				new float[][]{samples}, 0.0, 0.0, 0L, 0L, "test");
			LowRirSet set = new LowRirSet(Path.of("test"),
				List.of(new LowRirSet.Entry(1, Path.of("src.wav"), rir)));
			LowFrequencyPath lowPath = new LowFrequencyPath(1, 48_000,
				frames, 0.05);
			lowPath.setPending(lowPath.prepare(set));
			float[][] impulse = new float[1][frames];
			impulse[0][0] = 1.0f;
			float[][] output = new float[1][frames];
			assertTrue(lowPath.processBlock(impulse, frames, output));
			assertTrue(hasEnergy(output));

			Lr4Crossover directCrossover = populatedCrossover(frames);
			Lr4Crossover lateCrossover = populatedCrossover(frames);
			Lr4Crossover lowPathCrossover = populatedCrossover(frames);
			setField(engine, "lowFrequencyPath", lowPath);
			setField(engine, "directCrossover", directCrossover);
			setField(engine, "lateCrossover", lateCrossover);
			setField(engine, "lowPathCrossover", lowPathCrossover);
			double[] lateLfeState1 = (double[]) getField(engine, "lateLfeState1");
			double[] lateLfeState2 = (double[]) getField(engine, "lateLfeState2");
			lateLfeState1[0] = 9.0;
			lateLfeState2[0] = 11.0;

			Method reset = CinemaAudioEngine.class.getDeclaredMethod(
				"resetDspState");
			reset.setAccessible(true);
			reset.invoke(engine);

			assertTrue(lowPath.hasKernel(), "kernel should be retained");
			assertNotNull(lowPath.lastRir());
			float[][] zero = new float[1][frames];
			assertArrayEquals(new float[frames], lowPath.processBlock(
				zero, frames, output) ? output[0] : new float[frames], 0.0f);
			for (Lr4Crossover crossover
				: List.of(directCrossover, lateCrossover, lowPathCrossover)) {
				float[][] low = new float[1][frames];
				float[][] high = new float[1][frames];
				crossover.split(zero, frames, low, high);
				assertArrayEquals(new float[frames], low[0], 0.0f);
				assertArrayEquals(new float[frames], high[0], 0.0f);
			}
			assertEquals(0.0, lateLfeState1[0], 0.0);
			assertEquals(0.0, lateLfeState2[0], 0.0);
		} finally {
			engine.close();
		}
	}

	private static Lr4Crossover populatedCrossover(int frames) {
		Lr4Crossover crossover = new Lr4Crossover(1, 48_000,
			CinemaAudioEngine.R3_CROSSOVER_HZ);
		float[][] input = new float[1][frames];
		Arrays.fill(input[0], 1.0f);
		crossover.split(input, frames, new float[1][frames],
			new float[1][frames]);
		return crossover;
	}

	private static boolean hasEnergy(float[][] output) {
		for (float[] channel : output) {
			for (float value : channel) {
				if (Math.abs(value) > 1.0e-6f) {
					return true;
				}
			}
		}
		return false;
	}

	private static Object getField(Object target, String name)
		throws Exception {
		Field field = target.getClass().getDeclaredField(name);
		field.setAccessible(true);
		return field.get(target);
	}

	private static void setField(Object target, String name, Object value)
		throws Exception {
		Field field = target.getClass().getDeclaredField(name);
		field.setAccessible(true);
		field.set(target, value);
	}

	private static int publishedDirectSourceCount(CinemaAudioEngine engine)
		throws Exception {
		Field field = CinemaAudioEngine.class.getDeclaredField("directLayout");
		field.setAccessible(true);
		Object layout = field.get(engine);
		Method channels = layout.getClass().getDeclaredMethod("channels");
		channels.setAccessible(true);
		return ((int[]) channels.invoke(layout)).length;
	}

	/** Minimal FIR backend that only records lifetime calls. */
	private static final class RecordingBackend implements FirBackend {
		private boolean closed;
		private int resetAllCalls;

		@Override
		public void prewarm() {
		}

		@Override
		public void setFilter(int stream, MinimumPhaseFir filter) {
		}

		@Override
		public void beginBlock(int frames) {
			if (closed) {
				throw new IllegalStateException("backend is closed");
			}
		}

		@Override
		public void process(int stream, float[] input, int inputOffset,
							int frames, float[] output) {
		}

		@Override
		public void endBlock() {
		}

		@Override
		public void reset(int stream) {
		}

		@Override
		public void resetAll() {
			resetAllCalls++;
		}

		@Override
		public void close() {
			closed = true;
		}
	}
}
