package com.example.cinema.client.media.audio.playback;

import com.example.cinema.client.media.audio.dsp.FirBackend;
import com.example.cinema.client.media.audio.dsp.MinimumPhaseFir;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
