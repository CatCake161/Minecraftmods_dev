package com.example.cinema.client.media.audio.ir;

import com.example.cinema.CinemaLog;
import com.example.cinema.client.media.audio.AcousticScale;
import com.example.cinema.client.media.audio.dsp.Biquad;
import com.example.cinema.client.media.audio.playback.CinemaAudioEngine;
import com.example.cinema.client.media.audio.playback.ReflectionSource;
import com.example.cinema.client.media.audio.reflection.LateReflectionBus;
import org.lwjgl.BufferUtils;
import org.lwjgl.openal.AL;
import org.lwjgl.openal.AL10;
import org.lwjgl.openal.ALC;
import org.lwjgl.openal.ALC10;
import org.lwjgl.openal.ALC11;
import org.lwjgl.openal.ALCapabilities;
import org.lwjgl.openal.ALCCapabilities;
import org.lwjgl.openal.EXTThreadLocalContext;
import org.lwjgl.openal.EXTFloat32;
import org.lwjgl.openal.SOFTLoopback;

import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.ShortBuffer;
import java.util.ArrayList;
import java.util.List;

import static org.lwjgl.openal.AL10.AL_FORMAT_MONO16;
import static org.lwjgl.openal.AL10.AL_GAIN;
import static org.lwjgl.openal.AL10.AL_MAX_GAIN;
import static org.lwjgl.openal.AL10.AL_MIN_GAIN;
import static org.lwjgl.openal.AL10.AL_POSITION;
import static org.lwjgl.openal.AL10.AL_SOURCE_RELATIVE;
import static org.lwjgl.openal.AL10.AL_TRUE;
import static org.lwjgl.openal.AL10.alBufferData;
import static org.lwjgl.openal.AL10.alDeleteBuffers;
import static org.lwjgl.openal.AL10.alDeleteSources;
import static org.lwjgl.openal.AL10.alGenBuffers;
import static org.lwjgl.openal.AL10.alGenSources;
import static org.lwjgl.openal.AL10.alSource3f;
import static org.lwjgl.openal.AL10.alSourcePlay;
import static org.lwjgl.openal.AL10.alSourcef;
import static org.lwjgl.openal.AL10.alSourcei;
import static org.lwjgl.system.MemoryUtil.NULL;

/**
 * Offline "listener position" impulse-response capture through an OpenAL Soft
 * loopback device ({@code ALC_SOFT_loopback}), bypassing the operating-system
 * APO chain entirely.
 *
 * <p>The renderer rebuilds the current receiver mix from an
 * {@link IrAcousticSnapshot}: the same direct source layout and FIRs, the same
 * early reflections, the same {@link LateReflectionBus} wet taps (including
 * their delay, damping, material filters and VBAP weights) and the same static
 * limiter gain the engine would apply. Sources are mono and listener-relative
 * exactly like {@code CinemaAudioEngine}, so the stereo loopback output is the
 * real OpenAL panning/downmix product. Java then downmixes L+R to mono and
 * deconvolves the exponential sweep to recover the IR.
 *
 * <p>Nothing here mutates the live engine or its OpenAL context. The loopback
 * device is private to the measurement thread; the process-wide current
 * context is only switched when {@code ALC_EXT_thread_local_context} is
 * unavailable, and it is restored in {@code finally}.
 *
 * <p>No GPU and no third-party library is involved.
 */
public final class LoopbackIrEngine {
	public static final int SAMPLE_RATE = IrSweep.DEFAULT_SAMPLE_RATE;
	/** Frames per {@code alcRenderSamplesSOFT} call. */
	public static final int BLOCK_FRAMES = 512;
	/** Post-sweep tail kept for the IR and the exponential window. */
	public static final double TAIL_SECONDS = 5.0;
	private static final int OUTPUT_CHANNELS = 2;
	private static final double MAX_MASTER_GAIN = Math.pow(10.0, 18.0 / 20.0);
	private static final double WET_LFE_LOWPASS_HZ = 120.0;
	private static final float MAX_SOURCE_GAIN = 64.0f;

	private LoopbackIrEngine() {
	}

	/** Thrown when the machine cannot provide an OpenAL loopback device. */
	public static final class UnavailableException extends Exception {
		public UnavailableException(String message) {
			super(message);
		}

		public UnavailableException(String message, Throwable cause) {
			super(message, cause);
		}
	}

	/**
	 * One finished measurement. {@code ir} is windowed and normalized to
	 * -1 dBFS; {@code peakSeconds} is the raw direct-arrival latency (loopback
	 * mixer start-up plus the flight time of the nearest speaker).
	 */
	public record Result(float[] ir, int sampleRate, double peakSeconds,
						 double preNormalizePeakDbfs, double decay60Seconds,
						 long elapsedMillis, int sources,
						 boolean limiterEngaged, String note) {
	}

	/** Low-band levels used by the R3 no-low level calibration. */
	public record Levels(double noLowRms, double lowRms) {
	}

	/**
	 * Computes the low-band level of the full no-low path and the current R3
	 * low path without touching OpenAL. Both mixes use the same impulse and
	 * source gains, so the ratio is a pure level calibration and does not
	 * change the low RIR shape, phase or H5 decay.
	 *
	 * <p>Receiver volume, mute and the limiter are deliberately neutralized:
	 * they are applied after the low/high sum and must not alter the
	 * calibration when the user moves the volume slider.
	 */
	public static Levels bandLevels(IrAcousticSnapshot snapshot,
									double lowHz, double highHz) {
		if (snapshot == null) {
			throw new IllegalArgumentException("snapshot must not be null");
		}
		double seconds = Math.min(3.5,
			Math.max(1.0, maxDelaySeconds(snapshot) + 0.5));
		int totalFrames = Math.max(1, (int) Math.ceil(seconds * SAMPLE_RATE));
		float[] impulse = new float[totalFrames];
		impulse[0] = 1.0f;
		LoopbackMixPlan noLow = LoopbackMixPlan.build(
			snapshot.withLowEnabled(false), impulse, totalFrames, true);
		float[] noLowMono = noLow.open().monoSum(totalFrames);
		float[] lowMono = LoopbackMixPlan.lowPathMono(snapshot, impulse,
			totalFrames);
		return new Levels(bandRms(noLowMono, lowHz, highHz),
			bandRms(lowMono, lowHz, highHz));
	}

	private static double bandRms(float[] samples, double lowHz,
							  double highHz) {
		Biquad high = Biquad.highPass(lowHz, 0.7071067811865476, SAMPLE_RATE);
		Biquad low = Biquad.lowPass(highHz, 0.7071067811865476, SAMPLE_RATE);
		double h1 = 0.0;
		double h2 = 0.0;
		double l1 = 0.0;
		double l2 = 0.0;
		double energy = 0.0;
		for (float sample : samples) {
			double x = sample;
			double y = high.b0() * x + h1;
			h1 = high.b1() * x - high.a1() * y + h2;
			h2 = high.b2() * x - high.a2() * y;
			double z = low.b0() * y + l1;
			l1 = low.b1() * y - low.a1() * z + l2;
			l2 = low.b2() * y - low.a2() * z;
			energy += z * z;
		}
		return Math.sqrt(energy / Math.max(1, samples.length));
	}

	/**
	 * Renders {@code seconds} of exponential sweep, captures the stereo
	 * loopback output and returns the measurement. Runs on the caller's
	 * thread; the command layer owns the background thread.
	 */
	public static Result render(IrAcousticSnapshot snapshot, double seconds)
		throws UnavailableException {
		long startNanos = System.nanoTime();
		if (snapshot == null) {
			throw new UnavailableException("no receiver acoustic snapshot");
		}
		if (snapshot.directSourceCount() <= 0) {
			throw new UnavailableException(
				"receiver has no physically linked speakers");
		}
		if (snapshot.lateTaps().isEmpty()
			&& snapshot.reflections().isEmpty()
			&& snapshot.lateMatrix() == null
			&& snapshot.directRir() == null
			&& snapshot.lowRir() == null) {
			throw new UnavailableException(
				"receiver has no reflection or late taps yet");
		}
		double duration = Math.max(1.0, Math.min(30.0, seconds));
		float[] sweep = IrSweep.exponentialSweep(duration, SAMPLE_RATE);
		double maxDelay = maxDelaySeconds(snapshot);
		int totalFrames = captureFramesFor(sweep.length, maxDelay);
		LoopbackMixPlan mix;
		try {
			mix = LoopbackMixPlan.build(snapshot, sweep, totalFrames, false);
		} catch (IllegalArgumentException e) {
			throw new UnavailableException(
				"offline loopback capture exceeds supported limits: "
					+ e.getMessage(), e);
		}
		LoopbackMixPlan.Opened opened = mix.open();
		if (opened.sources().isEmpty()) {
			throw new UnavailableException("no audible sources in the snapshot");
		}

		LoopbackDevice device = LoopbackDevice.open();
		float[] mono;
		String note;
		int renderedSources;
		boolean limiterEngaged = opened.limiterEngaged();
		try {
			mono = device.render(opened, totalFrames);
			note = device.note();
			renderedSources = device.sourceCount();
		} finally {
			device.close();
		}
		if (renderedSources <= 0) {
			throw new UnavailableException("loopback dropped every source");
		}

		float[] raw = IrSweep.deconvolve(mono, sweep);
		int rawPeak = IrSweep.peakIndex(raw);
		float rawPeakAmplitude = IrSweep.peakAmplitude(raw);
		if (rawPeak < 0 || rawPeakAmplitude < 1.0e-9f) {
			throw new UnavailableException(
				"loopback capture is silent (receiver muted or all gains zero)");
		}
		double rawPeakDb = 20.0 * Math.log10(Math.max(1.0e-9,
			rawPeakAmplitude));
		double decay = IrSweep.decaySeconds(raw, SAMPLE_RATE, rawPeak, 60.0);
		float[] windowed = IrSweep.windowResponse(raw, SAMPLE_RATE, 0.005,
			TAIL_SECONDS);
		float[] normalized = IrSweep.normalizePeak(windowed, -1.0);
		long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000L;
		double peakSeconds = rawPeak < 0 ? 0.0 : rawPeak / (double) SAMPLE_RATE;
		return new Result(normalized, SAMPLE_RATE, peakSeconds, rawPeakDb,
			decay, elapsedMillis, renderedSources, limiterEngaged, note);
	}

	/** Total capture frames covering the sweep, delay and post-peak tail. */
	static int captureFramesFor(int sweepFrames, double maxDelaySeconds)
		throws UnavailableException {
		if (sweepFrames <= 0) {
			throw new UnavailableException("sweep has no samples");
		}
		if (!Double.isFinite(maxDelaySeconds) || maxDelaySeconds < 0.0) {
			throw new UnavailableException("invalid loopback capture delay");
		}
		long overhead = (long) sweepFrames
			+ (long) Math.ceil(TAIL_SECONDS * SAMPLE_RATE) + BLOCK_FRAMES;
		long maxDelayFrames = Integer.MAX_VALUE - overhead;
		if (maxDelayFrames < 0L
			|| maxDelaySeconds > maxDelayFrames / (double) SAMPLE_RATE) {
			throw new UnavailableException("loopback capture is too long");
		}
		long delayFrames = (long) Math.ceil(maxDelaySeconds * SAMPLE_RATE);
		return (int) (overhead + delayFrames);
	}

	/** Longest delay carried by the snapshot. */
	static double maxDelaySeconds(IrAcousticSnapshot snapshot) {
		double max = 0.0;
		for (float delay : snapshot.delays()) {
			if (Float.isFinite(delay) && delay > max) {
				max = delay;
			}
		}
		for (ReflectionSource reflection : snapshot.reflections()) {
			if (reflection != null && Double.isFinite(reflection.delaySeconds())
				&& reflection.delaySeconds() > max) {
				max = reflection.delaySeconds();
			}
		}
		for (LateReflectionBus.Tap tap : snapshot.lateTaps()) {
			if (tap != null && Double.isFinite(tap.delaySeconds())
				&& tap.delaySeconds() > max) {
				max = tap.delaySeconds();
			}
		}
		if (snapshot.directRir() != null) {
			double length = snapshot.directRir().lengthSeconds();
			if (Double.isFinite(length)) {
				max = Math.max(max, length);
			}
		}
		if (snapshot.lateMatrix() != null) {
			double length = snapshot.lateMatrix().lengthSeconds();
			if (Double.isFinite(length)) {
				max = Math.max(max, length);
			}
		}
		if (snapshot.lowRir() != null) {
			double length = snapshot.lowRir().lengthSeconds();
			if (Double.isFinite(length)) {
				max = Math.max(max, length);
			}
		}
		return max;
	}

	/** One private loopback device + context with the uploaded source mix. */
	private static final class LoopbackDevice {
		private final long device;
		private final long context;
		private final boolean threadLocal;
		private final long previousThreadContext;
		private final long previousGlobalContext;
		private final ALCapabilities previousCaps;
		private final boolean floatCapture;
		private final boolean floatSources;
		private final List<Integer> sources = new ArrayList<>();
		private final List<Integer> buffers = new ArrayList<>();
		private String note = "";
		private int sourceCount;

		private LoopbackDevice(long device, long context, boolean threadLocal,
							   long previousThreadContext,
							   long previousGlobalContext,
							   ALCapabilities previousCaps,
							   boolean floatCapture, boolean floatSources) {
			this.device = device;
			this.context = context;
			this.threadLocal = threadLocal;
			this.previousThreadContext = previousThreadContext;
			this.previousGlobalContext = previousGlobalContext;
			this.previousCaps = previousCaps;
			this.floatCapture = floatCapture;
			this.floatSources = floatSources;
		}

		private static LoopbackDevice open() throws UnavailableException {
			long device = NULL;
			long context = NULL;
			boolean threadLocal = false;
			long previousThreadContext = NULL;
			long previousGlobalContext = NULL;
			ALCapabilities previousCaps = null;
			try {
				device = SOFTLoopback.alcLoopbackOpenDeviceSOFT(
					(CharSequence) null);
				if (device == NULL) {
					throw new UnavailableException(
						"ALC_SOFT_loopback device could not be opened");
				}
				ALCCapabilities deviceCaps = ALC.createCapabilities(device);
				boolean floatCapture = SOFTLoopback.alcIsRenderFormatSupportedSOFT(
					device, SAMPLE_RATE, SOFTLoopback.ALC_STEREO_SOFT,
					SOFTLoopback.ALC_FLOAT_SOFT);
				int formatType = floatCapture ? SOFTLoopback.ALC_FLOAT_SOFT
					: SOFTLoopback.ALC_SHORT_SOFT;
				if (!SOFTLoopback.alcIsRenderFormatSupportedSOFT(device,
					SAMPLE_RATE, SOFTLoopback.ALC_STEREO_SOFT, formatType)) {
					throw new UnavailableException(
						"loopback device rejects 48 kHz stereo "
							+ (floatCapture ? "float" : "16-bit"));
				}
				IntBuffer attributes = BufferUtils.createIntBuffer(7);
				attributes.put(ALC10.ALC_FREQUENCY).put(SAMPLE_RATE)
					.put(SOFTLoopback.ALC_FORMAT_CHANNELS_SOFT)
					.put(SOFTLoopback.ALC_STEREO_SOFT)
					.put(SOFTLoopback.ALC_FORMAT_TYPE_SOFT)
					.put(formatType)
					.put(0).flip();
				threadLocal = deviceCaps.ALC_EXT_thread_local_context
					|| ALC10.alcIsExtensionPresent(device,
						"ALC_EXT_thread_local_context");
				try {
					previousCaps = AL.getCapabilities();
				} catch (IllegalStateException ignored) {
					previousCaps = null;
				}
				previousGlobalContext = ALC10.alcGetCurrentContext();
				context = ALC10.alcCreateContext(device, attributes);
				if (context == NULL) {
					throw new UnavailableException(
						"alcCreateContext() failed on the loopback device");
				}
				if (threadLocal) {
					previousThreadContext =
						EXTThreadLocalContext.alcGetThreadContext();
					if (!EXTThreadLocalContext.alcSetThreadContext(context)) {
						throw new UnavailableException(
							"could not make the loopback context current");
					}
				} else {
					ALC10.alcMakeContextCurrent(context);
				}
				if (previousCaps != null) {
					AL.setCurrentThread(previousCaps);
				} else {
					AL.createCapabilities(deviceCaps);
				}
				boolean floatSources = floatCapture
					&& AL10.alIsExtensionPresent("AL_EXT_float32");
				LoopbackDevice loopback = new LoopbackDevice(device, context,
					threadLocal, previousThreadContext, previousGlobalContext,
					previousCaps, floatCapture, floatSources);
				loopback.configureListener();
				CinemaLog.info(CinemaLog.AUDIO,
					"cinema_ir: loopback capture {}, source buffers {}",
					floatCapture ? "float32" : "16-bit",
					floatSources ? "float32" : "16-bit");
				return loopback;
			} catch (Throwable t) {
				if (threadLocal && context != NULL) {
					EXTThreadLocalContext.alcSetThreadContext(
						previousThreadContext);
				}
				if (context != NULL) {
					if (!threadLocal) {
						ALC10.alcMakeContextCurrent(previousGlobalContext);
					}
					ALC10.alcDestroyContext(context);
				}
				if (device != NULL) {
					ALC10.alcCloseDevice(device);
				}
				if (t instanceof UnavailableException unavailable) {
					throw unavailable;
				}
				throw new UnavailableException(
					"loopback context setup failed: " + t.getMessage(), t);
			}
		}

		private void configureListener() {
			AL10.alListener3f(AL10.AL_POSITION, 0.0f, 0.0f, 0.0f);
			AL10.alListenerfv(AL10.AL_ORIENTATION,
				new float[]{0.0f, 0.0f, -1.0f, 0.0f, 1.0f, 0.0f});
			AL10.alDistanceModel(AL10.AL_NONE);
		}

		private float[] render(LoopbackMixPlan.Opened opened, int totalFrames) {
			List<LoopbackMixPlan.Source> specs = opened.sources();
			int limit = ALC10.alcGetInteger(device, ALC11.ALC_MONO_SOURCES);
			List<LoopbackMixPlan.Source> used = specs;
			if (limit > 0 && specs.size() > limit) {
				used = new ArrayList<>(specs.subList(0, limit));
				note = "source limit " + limit + " truncated "
					+ (specs.size() - limit) + " sources";
				CinemaLog.warn(CinemaLog.AUDIO,
					"cinema_ir: loopback source limit {} truncated {} sources",
					limit, specs.size() - limit);
			}
			List<StreamSource> states = new ArrayList<>(used.size());
			for (LoopbackMixPlan.Source spec : used) {
				int source = alGenSources();
				if (source == 0) {
					continue;
				}
				sources.add(source);
				alSourcei(source, AL_SOURCE_RELATIVE, AL_TRUE);
				alSourcef(source, AL_MAX_GAIN, MAX_SOURCE_GAIN);
				alSourcef(source, AL_MIN_GAIN, 0.0f);
				alSource3f(source, AL_POSITION,
					(float) AcousticScale.blocksToMeters(spec.position()[0]),
					(float) AcousticScale.blocksToMeters(spec.position()[1]),
					(float) AcousticScale.blocksToMeters(spec.position()[2]));
				alSourcef(source, AL_GAIN, spec.gain());
				int first = alGenBuffers();
				int second = alGenBuffers();
				if (first == 0 || second == 0) {
					if (first != 0) {
						buffers.add(first);
					}
					if (second != 0) {
						buffers.add(second);
					}
					continue;
				}
				buffers.add(first);
				buffers.add(second);
				states.add(new StreamSource(source, first, second,
					new LoopbackMixPlan.DelayedSignal(spec.signal(),
						spec.delayFrames())));
			}
			sourceCount = states.size();
			if (states.isEmpty()) {
				return new float[totalFrames];
			}
			int blocks = (totalFrames + BLOCK_FRAMES - 1) / BLOCK_FRAMES;
			IntBuffer unqueue = BufferUtils.createIntBuffer(1);
			if (floatSources) {
				FloatBuffer pcm = BufferUtils.createFloatBuffer(BLOCK_FRAMES);
				for (int block = 0; block < 2; block++) {
					for (StreamSource state : states) {
						int buffer = block == 0 ? state.first : state.second;
						queueBlock(state.source, buffer, state.signal, block,
							blocks, pcm, null);
					}
				}
				for (StreamSource state : states) {
					alSourcePlay(state.source);
				}
				float[] mono = new float[totalFrames];
				float[] frame = new float[BLOCK_FRAMES * OUTPUT_CHANNELS];
				for (int block = 0; block < blocks; block++) {
					int offset = block * BLOCK_FRAMES;
					SOFTLoopback.alcRenderSamplesSOFT(device, frame,
						BLOCK_FRAMES);
					float[] downmixed = IrSweep.downmixStereo(frame,
						BLOCK_FRAMES);
					int frames = Math.min(BLOCK_FRAMES, totalFrames - offset);
					System.arraycopy(downmixed, 0, mono, offset, frames);
					int nextBlock = block + 2;
					if (nextBlock < blocks) {
						refillBlock(states, nextBlock, blocks, unqueue, pcm,
							null);
					}
				}
				return mono;
			}
			ShortBuffer pcm = BufferUtils.createShortBuffer(BLOCK_FRAMES);
			for (int block = 0; block < 2; block++) {
				for (StreamSource state : states) {
					int buffer = block == 0 ? state.first : state.second;
					queueBlock(state.source, buffer, state.signal, block,
						blocks, null, pcm);
				}
			}
			for (StreamSource state : states) {
				alSourcePlay(state.source);
			}
			float[] mono = new float[totalFrames];
			short[] frame = new short[BLOCK_FRAMES * OUTPUT_CHANNELS];
			for (int block = 0; block < blocks; block++) {
				int offset = block * BLOCK_FRAMES;
				SOFTLoopback.alcRenderSamplesSOFT(device, frame,
					BLOCK_FRAMES);
				float[] downmixed = IrSweep.downmixStereo(frame,
					BLOCK_FRAMES);
				int frames = Math.min(BLOCK_FRAMES, totalFrames - offset);
				System.arraycopy(downmixed, 0, mono, offset, frames);
				int nextBlock = block + 2;
				if (nextBlock < blocks) {
					refillBlock(states, nextBlock, blocks, unqueue, null, pcm);
				}
			}
			return mono;
		}

		private void refillBlock(List<StreamSource> states, int block,
								 int blocks, IntBuffer unqueue,
								 FloatBuffer floatPcm, ShortBuffer shortPcm) {
			for (StreamSource state : states) {
				int processed = AL10.alGetSourcei(state.source,
					AL10.AL_BUFFERS_PROCESSED);
				int buffer;
				if (processed > 0) {
					unqueue.clear();
					AL10.alSourceUnqueueBuffers(state.source, unqueue);
					buffer = unqueue.get(0);
				} else {
					buffer = alGenBuffers();
					if (buffer == 0) {
						continue;
					}
					buffers.add(buffer);
				}
				queueBlock(state.source, buffer, state.signal, block, blocks,
					floatPcm, shortPcm);
			}
		}

		private void queueBlock(int source, int buffer,
								LoopbackMixPlan.DelayedSignal signal,
								int block, int blocks, FloatBuffer floatPcm,
								ShortBuffer shortPcm) {
			float[] samples = block < blocks ? signal.block(block) : null;
			if (floatSources) {
				floatPcm.clear();
				for (int i = 0; i < BLOCK_FRAMES; i++) {
					float value = samples == null ? 0.0f : samples[i];
					floatPcm.put(Math.max(-1.0f, Math.min(1.0f, value)));
				}
				floatPcm.flip();
				alBufferData(buffer, EXTFloat32.AL_FORMAT_MONO_FLOAT32,
					floatPcm, SAMPLE_RATE);
			} else {
				shortPcm.clear();
				for (int i = 0; i < BLOCK_FRAMES; i++) {
					double value = samples == null ? 0.0 : samples[i];
					value = Math.max(-1.0, Math.min(1.0, value));
					shortPcm.put((short) Math.round(value * 32767.0));
				}
				shortPcm.flip();
				alBufferData(buffer, AL_FORMAT_MONO16, shortPcm, SAMPLE_RATE);
			}
			AL10.alSourceQueueBuffers(source, buffer);
		}

		private static final class StreamSource {
			private final int source;
			private final int first;
			private final int second;
			private final LoopbackMixPlan.DelayedSignal signal;

			private StreamSource(int source, int first, int second,
								 LoopbackMixPlan.DelayedSignal signal) {
				this.source = source;
				this.first = first;
				this.second = second;
				this.signal = signal;
			}
		}
		private int sourceCount() {
			return sourceCount;
		}

		private String note() {
			return note;
		}

		private void close() {
			for (int source : sources) {
				AL10.alSourceStop(source);
				alDeleteSources(source);
			}
			sources.clear();
			for (int buffer : buffers) {
				alDeleteBuffers(buffer);
			}
			buffers.clear();
			if (threadLocal) {
				EXTThreadLocalContext.alcSetThreadContext(previousThreadContext);
			} else if (previousGlobalContext != NULL) {
				ALC10.alcMakeContextCurrent(previousGlobalContext);
			} else {
				ALC10.alcMakeContextCurrent(NULL);
			}
			if (previousCaps != null) {
				AL.setCurrentThread(previousCaps);
			}
			ALC10.alcDestroyContext(context);
			ALC10.alcCloseDevice(device);
		}
	}
}
