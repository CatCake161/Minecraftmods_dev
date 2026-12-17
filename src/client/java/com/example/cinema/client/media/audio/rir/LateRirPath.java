package com.example.cinema.client.media.audio.rir;

import com.example.cinema.CinemaLog;
import com.example.cinema.client.media.audio.reflection.LateReflectionBus;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Background late-RIR path: tap bake -> early-tap + diffuse-tail composition ->
 * matrix partition spectra -> audio-thread convolution.
 *
 * <p>The worker owns the slow work. The audio thread only polls a prepared
 * matrix, publishes it with {@link MatrixPartitionedConvolver#swap}, and runs
 * {@code processBlock}. If no matrix is ready yet, the caller can fall back to
 * the discrete late bus.
 */
public final class LateRirPath implements AutoCloseable {
	private static final long UPDATE_THROTTLE_MILLIS = 750L;
	private static final double RESPONSE_SECONDS = 0.12;
	private static final double ONSET_SECONDS = 0.05;
	private static final double FADE_SECONDS = 0.05;
	private static final double TAIL_LOWPASS_HZ = 7_000.0;
	private static final long TAIL_SEED = 0x5EEDL;

	private final int sampleRate;
	private final int blockFrames;
	private final int outputChannels;
	private final int frames;
	private final MatrixPartitionedConvolver convolver;
	private final Object lock = new Object();
	private final Thread worker;
	private final AtomicLong processedBlocks = new AtomicLong();
	private volatile boolean running = true;
	private volatile PreparedRequest request;
	private volatile MatrixPartitionedConvolver.PreparedMatrix pending;
	private volatile LegacyTapBaker.BakedMatrix lastMatrix;
	private volatile LateTailProfile lastTailProfile;
	private volatile List<LateReflectionBus.Tap> lastTaps = List.of();
	private volatile double averageBlockNanos;
	private volatile boolean baking;
	private volatile long requestCount;
	private volatile long bakeCount;
	private volatile String lastError = "";

	public LateRirPath(int sampleRate, int blockFrames, int outputChannels,
					   double framesSeconds) {
		if (!(framesSeconds > 0.0)) {
			throw new IllegalArgumentException("frames seconds must be positive");
		}
		this.sampleRate = sampleRate;
		this.blockFrames = blockFrames;
		this.outputChannels = outputChannels;
		this.frames = Math.max(1,
			(int) Math.round(framesSeconds * sampleRate));
		this.convolver = new MatrixPartitionedConvolver(
			LateReflectionBus.CHANNELS, outputChannels, sampleRate, blockFrames,
			framesSeconds);
		this.worker = new Thread(this::run, "cinema-late-rir");
		this.worker.setDaemon(true);
		this.worker.start();
	}

	public int outputChannels() {
		return outputChannels;
	}

	public int frames() {
		return frames;
	}

	public long processedBlocks() {
		return processedBlocks.get();
	}

	public double averageBlockMillis() {
		return averageBlockNanos / 1.0e6;
	}

	public double corePercent() {
		if (averageBlockNanos <= 0.0) {
			return 0.0;
		}
		double blockSeconds = blockFrames / (double) sampleRate;
		return averageBlockNanos / 1.0e9 / blockSeconds * 100.0;
	}

	public boolean ready() {
		return !lastTaps.isEmpty()
			&& (pending != null || convolver.currentMatrix() != null);
	}

	public boolean baking() {
		return baking;
	}

	/** Latest baked 6 x N late matrix, retained for the IR export command. */
	public LegacyTapBaker.BakedMatrix lastMatrix() {
		return lastMatrix;
	}

	/** Per-band EDR tail profile used by the latest bake, or null. */
	public LateTailProfile lastTailProfile() {
		return lastTailProfile;
	}

	/** Writes the latest tap list/EDR profile for offline rebuilding. */
	public java.nio.file.Path dumpLast(String label) {
		return LateRirDebugDump.dumpNow(lastTaps, lastTailProfile, sampleRate,
			frames, outputChannels, label);
	}

	public long requestCount() {
		return requestCount;
	}

	public long bakeCount() {
		return bakeCount;
	}

	public String lastError() {
		return lastError;
	}

	/**
	 * Immutable, off-thread prepared request. Building it copies the tap list
	 * so the audio thread only publishes a reference and notifies the worker.
	 */
	public record PreparedRequest(List<LateReflectionBus.Tap> taps,
								  LateTailProfile tailProfile) {
		public PreparedRequest {
			taps = taps == null ? List.of() : List.copyOf(taps);
		}
	}

	public static PreparedRequest prepareRequest(
		List<LateReflectionBus.Tap> taps, LateTailProfile tailProfile) {
		return new PreparedRequest(taps, tailProfile);
	}

	/** Rebuilds the late RIR from the latest physical-output tap list. */
	public void request(List<LateReflectionBus.Tap> taps) {
		request(taps, (LateTailProfile) null);
	}

	/**
	 * Rebuilds the late RIR with an optional per-input, per-band EDR decay
	 * profile for the continuous diffuse tail. {@code tailProfile == null}
	 * keeps the legacy low-pass tail.
	 */
	public void request(List<LateReflectionBus.Tap> taps,
						LateTailProfile tailProfile) {
		if (!running || taps == null) {
			return;
		}
		requestPrepared(prepareRequest(taps, tailProfile));
	}

	/**
	 * Audio-thread publish path: no list copy, sorting or logging; the worker
	 * performs the allocation-heavy bake asynchronously.
	 */
	public void requestPrepared(PreparedRequest prepared) {
		if (!running || prepared == null) {
			return;
		}
		request = prepared;
		requestCount++;
		synchronized (lock) {
			lock.notifyAll();
		}
	}

	/** Audio thread: applies a prepared matrix and convolves one block. */
	public boolean processBlock(float[][] input, int frames, float[][] output) {
		MatrixPartitionedConvolver.PreparedMatrix next = pending;
		if (next != null) {
			pending = null;
			convolver.swap(next);
		}
		if (!convolver.hasKernel()) {
			for (float[] channel : output) {
				Arrays.fill(channel, 0.0f);
			}
			return false;
		}
		long start = System.nanoTime();
		convolver.processBlock(input, frames, output);
		long elapsed = System.nanoTime() - start;
		double previous = averageBlockNanos;
		averageBlockNanos = previous <= 0.0 ? elapsed
			: previous * 0.95 + elapsed * 0.05;
		processedBlocks.incrementAndGet();
		return true;
	}

	/** Clears convolution history while keeping the loaded matrix/taps. */
	public void resetState() {
		convolver.reset();
	}

	public void reset() {
		pending = null;
		lastMatrix = null;
		lastTailProfile = null;
		lastTaps = List.of();
		convolver.reset();
	}

	@Override
	public void close() {
		running = false;
		synchronized (lock) {
			lock.notifyAll();
		}
		try {
			worker.join(1_000L);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	private void run() {
		boolean firstRequestLogged = false;
		while (running) {
			PreparedRequest next;
			synchronized (lock) {
				while (running && request == null) {
					try {
						lock.wait();
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
						return;
					}
				}
				if (!running) {
					return;
				}
				next = request;
				request = null;
			}
			if (!firstRequestLogged) {
				firstRequestLogged = true;
				CinemaLog.info(CinemaLog.AUDIO,
					"late RIR: first request with {} taps, tail={}",
					next.taps().size(),
					next.tailProfile() == null ? "legacy"
						: next.tailProfile().toString());
			}
			try {
				baking = true;
				long start = System.nanoTime();
				if (next.taps().isEmpty()) {
					lastTaps = List.of();
					lastMatrix = null;
					lastTailProfile = next.tailProfile();
					lastError = "";
					continue;
				}
				List<LateReflectionBus.Tap> diffuse = new ArrayList<>();
				if (next.tailProfile() != null) {
					for (LateReflectionBus.Tap tap : next.taps()) {
						if (tap != null && tap.key().startsWith("rt:")) {
							diffuse.add(tap);
						}
					}
				}
				// The diffuse RT taps are rendered by LateRirComposer, which
				// already contains their faded tap part. Excluding them from
				// the base bake avoids adding the same taps twice (+3..6 dB).
				java.util.Set<String> diffuseKeys = new java.util.HashSet<>();
				for (LateReflectionBus.Tap tap : diffuse) {
					diffuseKeys.add(tap.key());
				}
				List<LateReflectionBus.Tap> discrete = new ArrayList<>(
					next.taps().size());
				for (LateReflectionBus.Tap tap : next.taps()) {
					if (tap != null && !diffuseKeys.contains(tap.key())) {
						discrete.add(tap);
					}
				}
				LegacyTapBaker.BakedMatrix combined = FastLateTapBaker.bake(
					discrete, sampleRate, frames, outputChannels,
					RESPONSE_SECONDS);
				if (!diffuse.isEmpty()) {
					LegacyTapBaker.BakedMatrix diffuseMatrix =
						FastLateTapBaker.bake(diffuse, sampleRate, frames,
							outputChannels, RESPONSE_SECONDS);
					LegacyTapBaker.BakedMatrix tail =
						LateRirComposer.compose(diffuseMatrix,
							new LateRirComposer.Parameters(sampleRate,
								frames, ONSET_SECONDS, FADE_SECONDS,
								TAIL_LOWPASS_HZ, TAIL_SEED,
								next.tailProfile));
					combined = combined.plus(tail);
				}
				pending = convolver.prepare(combined);
				lastMatrix = combined;
				lastTailProfile = next.tailProfile();
				lastTaps = next.taps();
				bakeCount++;
				lastError = "";
				if (bakeCount == 1L) {
					CinemaLog.info(CinemaLog.AUDIO,
						"late RIR: first bake ready in {} ms ({} taps)",
						(System.nanoTime() - start) / 1_000_000L,
						next.taps().size());
				}
			} catch (Throwable t) {
				lastError = t.toString();
				CinemaLog.warn(CinemaLog.AUDIO,
					"late RIR bake failed", t);
			} finally {
				baking = false;
			}
			synchronized (lock) {
				if (!running) {
					return;
				}
				try {
					lock.wait(UPDATE_THROTTLE_MILLIS);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					return;
				}
			}
		}
	}

}
