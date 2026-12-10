package com.example.cinema.client.media.audio.ir;

import com.example.cinema.CinemaLog;
import com.example.cinema.client.media.audio.AcousticScale;
import com.example.cinema.client.media.audio.acoustics.path.DirectPropagationDelay;
import com.example.cinema.client.media.audio.acoustics.propagation.AirAbsorption;
import com.example.cinema.client.media.audio.dsp.Biquad;
import com.example.cinema.client.media.audio.dsp.MinimumPhaseFir;
import com.example.cinema.client.media.audio.playback.CinemaAudioEngine;
import com.example.cinema.client.media.audio.playback.OutputLimiter;
import com.example.cinema.client.media.audio.playback.ReflectionSource;
import com.example.cinema.client.media.audio.reflection.LateReflectionBus;
import com.example.cinema.client.media.audio.rir.Lr4Crossover;
import com.example.cinema.client.media.audio.rir.LegacyTapBaker;
import com.example.cinema.client.media.audio.rir.MatrixPartitionedConvolver;
import com.example.cinema.client.media.audio.rir.SpatialRir;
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
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import static org.lwjgl.openal.AL10.AL_BUFFER;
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
	private static final int LATE_HISTORY_FRAMES = 262_144;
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
		Mix noLow = buildMix(snapshot.withLowEnabled(false), impulse,
			totalFrames, true);
		float[] noLowMono = monoSum(noLow, totalFrames);
		float[] lowMono = lowPathMono(snapshot, impulse, totalFrames,
			new java.util.IdentityHashMap<>());
		return new Levels(bandRms(noLowMono, lowHz, highHz),
			bandRms(lowMono, lowHz, highHz));
	}

	/**
	 * Mono sum of the R3 low path only: native low RIR, LR4 low branch and the
	 * same per-source distance/trim plus engine base gain as the direct path.
	 * Receiver volume, mute, limiter, user low trim and calibration are
	 * deliberately excluded; the calibration gain is applied afterwards.
	 */
	private static float[] lowPathMono(IrAcousticSnapshot snapshot,
									   float[] impulse, int totalFrames,
									   Map<Object, float[]> cache) {
		float[] mono = new float[totalFrames];
		SpatialRir lowRir = snapshot.lowRir();
		if (lowRir == null) {
			return mono;
		}
		int count = Math.min(lowRir.channels(),
			Math.min(snapshot.positions().length, snapshot.gains().length));
		if (count <= 0) {
			return mono;
		}
		float[][] signals = new float[count][totalFrames];
		for (int i = 0; i < count; i++) {
			float[] signal = filtered(impulse, lowRir.samples()[i], cache);
			System.arraycopy(signal, 0, signals[i], 0,
				Math.min(signal.length, totalFrames));
		}
		Lr4Crossover crossover = new Lr4Crossover(count, SAMPLE_RATE,
			snapshot.r3CrossoverHz());
		float[][] lowPass = new float[count][totalFrames];
		float[][] discard = new float[count][totalFrames];
		crossover.split(signals, totalFrames, lowPass, discard);
		for (int i = 0; i < count; i++) {
			// The low RIR already contains source-to-receiver propagation.
			// The live engine cancels the direct-path distance gain before
			// adding this buffer; the calibration reference must do the same.
			float gain = (float) (gainAt(snapshot.gains(), i, 1.0f)
				* gainAt(snapshot.occlusionGains(), i, 1.0f)
				* CinemaAudioEngine.OUTPUT_BASE_GAIN);
			for (int n = 0; n < totalFrames; n++) {
				mono[n] += lowPass[i][n] * gain;
			}
		}
		return mono;
	}

	private static float[] monoSum(Mix mix, int frames) {
		float[] mono = new float[frames];
		for (SourceSpec spec : mix.sources()) {
			float[] signal = spec.signal();
			int count = Math.min(frames, signal.length);
			float gain = spec.gain();
			for (int i = 0; i < count; i++) {
				mono[i] += signal[i] * gain;
			}
		}
		return mono;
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
		int totalFrames = sweep.length
			+ (int) Math.ceil(maxDelay * SAMPLE_RATE)
			+ (int) Math.ceil(TAIL_SECONDS * SAMPLE_RATE)
			+ BLOCK_FRAMES;
		Mix mix = buildMix(snapshot, sweep, totalFrames);
		if (mix.sources().isEmpty()) {
			throw new UnavailableException("no audible sources in the snapshot");
		}

		LoopbackDevice device = LoopbackDevice.open();
		float[] mono;
		String note;
		int renderedSources;
		boolean limiterEngaged = mix.limiterEngaged();
		try {
			mono = device.render(mix.sources(), totalFrames);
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

	/** Longest delay carried by the snapshot, bounded by the capture window. */
	private static double maxDelaySeconds(IrAcousticSnapshot snapshot) {
		double max = 0.0;
		for (float delay : snapshot.delays()) {
			if (Float.isFinite(delay)) {
				max = Math.max(max, delay);
			}
		}
		for (ReflectionSource reflection : snapshot.reflections()) {
			if (reflection != null) {
				max = Math.max(max, reflection.delaySeconds());
			}
		}
		for (LateReflectionBus.Tap tap : snapshot.lateTaps()) {
			if (tap != null) {
				max = Math.max(max, tap.delaySeconds());
			}
		}
		if (snapshot.directRir() != null) {
			max = Math.max(max, snapshot.directRir().lengthSeconds());
		}
		if (snapshot.lateMatrix() != null) {
			max = Math.max(max, snapshot.lateMatrix().lengthSeconds());
		}
		if (snapshot.lowRir() != null) {
			max = Math.max(max, snapshot.lowRir().lengthSeconds());
		}
		return Math.min(max, LATE_HISTORY_FRAMES / (double) SAMPLE_RATE);
	}

	private record SignalKey(float[] signal, int delayFrames) {
	}

	private record SourceSpec(float[] signal, int delayFrames, float gain,
							  float[] position) {
	}

	private record Mix(List<SourceSpec> sources, boolean limiterEngaged) {
	}

	/**
	 * Builds one source spec per direct speaker, early reflection and wet
	 * point, with the input signal already delayed and filtered.
	 */
	private static Mix buildMix(IrAcousticSnapshot snapshot, float[] sweep,
								int totalFrames) {
		return buildMix(snapshot, sweep, totalFrames, false);
	}

	/**
	 * @param levelNeutral when true, bypass master volume/mute and the limiter
	 *                     so the render is a pure pre-volume level comparison
	 */
	private static Mix buildMix(IrAcousticSnapshot snapshot, float[] sweep,
								int totalFrames, boolean levelNeutral) {
		float volume = levelNeutral ? 1.0f : masterVolume(snapshot);
		float fixed = CinemaAudioEngine.OUTPUT_BASE_GAIN;
		Map<Object, float[]> cache = new IdentityHashMap<>();
		List<SourceSpec> direct = new ArrayList<>();
		int directCount = snapshot.directSourceCount();
		int delayFallbacks = 0;
		for (int i = 0; i < directCount; i++) {
			float[] position = snapshot.positions()[i];
			float gain = gainAt(snapshot.gains(), i, 1.0f)
				* gainAt(snapshot.occlusionGains(), i, 1.0f);
			double distance = Math.max(AirAbsorption.REFERENCE_DISTANCE_METERS,
				AcousticScale.blocksToMeters(radius(position)));
			gain = (float) (gain / distance);
			float[] taps = null;
			if (snapshot.directRir() != null
				&& i < snapshot.directRir().channels()) {
				taps = snapshot.directRir().samples()[i];
			} else {
				taps = filterAt(snapshot.filters(), i).taps();
			}
			int delay = delayFrames(snapshot.delays(), i);
			if (delay == 0) {
				// A stale direct publish can leave every delay at zero, which
				// makes all speakers play the sweep at t=0 and sum coherently.
				// Fall back to the geometric flight time so the export still
				// reflects the speaker layout.
				int geometric = (int) Math.round(distance
					/ DirectPropagationDelay.SPEED_OF_SOUND * SAMPLE_RATE);
				if (geometric > 0) {
					delay = geometric;
					delayFallbacks++;
				}
			}
			direct.add(new SourceSpec(
				filtered(sweep, taps, cache), delay, gain, position));
		}
		if (delayFallbacks > 0) {
			CinemaLog.warn(CinemaLog.AUDIO,
				"cinema_ir: {} direct source(s) had a zero delay; used "
					+ "geometric flight time", delayFallbacks);
		}

		List<SourceSpec> reflections = new ArrayList<>();
		for (ReflectionSource reflection : snapshot.reflections()) {
			if (reflection == null || reflection.gain() <= 0.0f) {
				continue;
			}
			MinimumPhaseFir filter = reflection.filter();
			reflections.add(new SourceSpec(
				filtered(sweep, filter == null ? null : filter.taps(), cache),
				(int) Math.round(reflection.delaySeconds() * SAMPLE_RATE),
				reflection.gain(),
				new float[]{reflection.x(), reflection.y(), reflection.z()}));
		}

		List<SourceSpec> wet = buildWetSources(snapshot, sweep, totalFrames);
		if (snapshot.r3LowEnabled() && snapshot.lowRir() != null) {
			direct = applyLowCrossover(snapshot, sweep, direct, totalFrames, cache);
			wet = highPassWet(snapshot, wet, totalFrames);
		}
		// The unified matrix is level-calibrated by its tap bake; only the
		// legacy discrete bus inherits the wetGainDb trim.
		double wetGainDb = snapshot.lateMatrix() != null
			? snapshot.lateMatrixGainDb() : snapshot.wetGainDb();
		float wetTrim = snapshot.wetEnabled()
			? (float) Math.pow(10.0, wetGainDb / 20.0) : 0.0f;
		float wetScene = wetTrim * fixed;

		// Static limiter: the capture must stay linear, so apply the engine's
		// predicted-peak rule once instead of a moving gain. The limiter sees
		// the fixed-gain scene (times unity or the boost), while the receiver
		// volume is applied after it, matching the live gain staging.
		float limiter = 1.0f;
		if (!levelNeutral && snapshot.limiterEnabled()) {
			float predictedPeak = predictedPeak(snapshot, direct, wet, fixed,
				wetScene);
			limiter = OutputLimiter.gainFor(
				predictedPeak * Math.max(1.0f, volume),
				snapshot.limiterCeilingDb());
		}
		float directGain = fixed * volume * limiter;
		float wetGain = wetScene * volume * limiter;

		List<SourceSpec> sources = new ArrayList<>(direct.size()
			+ reflections.size() + wet.size());
		for (SourceSpec spec : direct) {
			sources.add(new SourceSpec(spec.signal(), spec.delayFrames(),
				spec.gain() * directGain, spec.position()));
		}
		for (SourceSpec spec : reflections) {
			sources.add(new SourceSpec(spec.signal(), spec.delayFrames(),
				spec.gain() * directGain, spec.position()));
		}
		for (SourceSpec spec : wet) {
			sources.add(new SourceSpec(spec.signal(), spec.delayFrames(),
				spec.gain() * wetGain, spec.position()));
		}
		return new Mix(sources, limiter < 0.9999f);
	}

	private static float masterVolume(IrAcousticSnapshot snapshot) {
		float volume = Float.isFinite(snapshot.masterGain())
			? Math.max(0.0f, Math.min((float) MAX_MASTER_GAIN,
				snapshot.masterGain())) : 1.0f;
		return snapshot.masterMuted() ? 0.0f : volume;
	}

	private static float gainAt(float[] values, int index, float fallback) {
		return values != null && index < values.length
			&& Float.isFinite(values[index]) ? values[index] : fallback;
	}

	private static MinimumPhaseFir filterAt(MinimumPhaseFir[] filters,
											int index) {
		return filters != null && index < filters.length ? filters[index]
			: MinimumPhaseFir.FLAT;
	}

	private static int delayFrames(float[] delays, int index) {
		float seconds = delays != null && index < delays.length
			&& Float.isFinite(delays[index]) ? delays[index] : 0.0f;
		return (int) Math.round(Math.max(0.0, seconds) * SAMPLE_RATE);
	}

	private static double radius(float[] position) {
		if (position == null || position.length < 3) {
			return 0.0;
		}
		return Math.sqrt(position[0] * position[0]
			+ position[1] * position[1] + position[2] * position[2]);
	}

	private static float predictedPeak(IrAcousticSnapshot snapshot,
									   List<SourceSpec> direct,
									   List<SourceSpec> wet,
									   float masterBase, float wetGain) {
		float[] channelPeaks = new float[LateReflectionBus.CHANNELS];
		for (int i = 0; i < direct.size(); i++) {
			SourceSpec spec = direct.get(i);
			int channel = i < snapshot.sourceChannels().length
				? snapshot.sourceChannels()[i] : i % LateReflectionBus.CHANNELS;
			channel = Math.max(0, Math.min(LateReflectionBus.CHANNELS - 1,
				channel));
			channelPeaks[channel] += IrSweep.peakAmplitude(spec.signal())
				* spec.gain() * masterBase;
		}
		float wetSum = 0.0f;
		for (SourceSpec spec : wet) {
			wetSum += IrSweep.peakAmplitude(spec.signal()) * wetGain;
		}
		float predicted = wetSum;
		for (float peak : channelPeaks) {
			predicted = Math.max(predicted, peak + wetSum);
		}
		return predicted;
	}

	/**
	 * Runs the real late-reflection bus over the sweep so delays, damping,
	 * material filters and VBAP weights match playback, then turns each wet
	 * point into one OpenAL source at unity wet trim.
	 */
	private static List<SourceSpec> buildWetSources(IrAcousticSnapshot snapshot,
													float[] sweep,
													int totalFrames) {
		if (snapshot.lateMatrix() != null) {
			return buildMatrixWetSources(snapshot, sweep, totalFrames);
		}
		int count = Math.min(snapshot.wetPointCount(),
			LateReflectionBus.MAX_OUTPUT_CHANNELS);
		if (count <= 0 || snapshot.lateTaps().isEmpty()) {
			return List.of();
		}
		LateReflectionBus bus = new LateReflectionBus(SAMPLE_RATE,
			LATE_HISTORY_FRAMES, CinemaAudioEngine.LATE_BUS_MAX_TAPS, 0.0);
		bus.setOutputCount(count);
		bus.setTaps(snapshot.lateTaps(), snapshot.lateMaxDelaySeconds(),
			snapshot.lateMinGain());
		if (bus.tapCount() == 0) {
			return List.of();
		}
		float[][] input = new float[LateReflectionBus.CHANNELS][BLOCK_FRAMES];
		float[][] output = new float[count][BLOCK_FRAMES];
		float[][] wet = new float[count][totalFrames];
		for (int offset = 0; offset < totalFrames; offset += BLOCK_FRAMES) {
			int frames = Math.min(BLOCK_FRAMES, totalFrames - offset);
			for (int channel = 0; channel < LateReflectionBus.CHANNELS;
				 channel++) {
				float[] row = input[channel];
				for (int i = 0; i < frames; i++) {
					int index = offset + i;
					row[i] = index < sweep.length ? sweep[index] : 0.0f;
				}
			}
			bus.process(input, frames, output);
			for (int point = 0; point < count; point++) {
				System.arraycopy(output[point], 0, wet[point], offset, frames);
			}
		}
		return wetSources(snapshot, wet);
	}

	/** Renders the live R2 6 x N matrix (includes R4 bands and continuous tail). */
	private static List<SourceSpec> buildMatrixWetSources(
		IrAcousticSnapshot snapshot, float[] sweep, int totalFrames) {
		LegacyTapBaker.BakedMatrix matrix = snapshot.lateMatrix();
		int count = Math.min(snapshot.wetPointCount(),
			matrix.outputChannels());
		if (count <= 0 || matrix.inputChannels() <= 0) {
			return List.of();
		}
		if (matrix.sampleRate() != SAMPLE_RATE) {
			return List.of();
		}
		MatrixPartitionedConvolver convolver =
			new MatrixPartitionedConvolver(matrix.inputChannels(),
				matrix.outputChannels(), SAMPLE_RATE, BLOCK_FRAMES,
				matrix.lengthSeconds());
		convolver.swap(convolver.prepare(matrix));
		float[][] input = new float[matrix.inputChannels()][BLOCK_FRAMES];
		float[][] output = new float[matrix.outputChannels()][BLOCK_FRAMES];
		float[][] wet = new float[count][totalFrames];
		for (int offset = 0; offset < totalFrames; offset += BLOCK_FRAMES) {
			int frames = Math.min(BLOCK_FRAMES, totalFrames - offset);
			for (int channel = 0; channel < matrix.inputChannels(); channel++) {
				float[] row = input[channel];
				for (int i = 0; i < frames; i++) {
					int index = offset + i;
					row[i] = index < sweep.length ? sweep[index] : 0.0f;
				}
			}
			convolver.processBlock(input, frames, output);
			for (int point = 0; point < count; point++) {
				System.arraycopy(output[point], 0, wet[point], offset, frames);
			}
		}
		return wetSources(snapshot, wet);
	}

	private static List<SourceSpec> wetSources(IrAcousticSnapshot snapshot,
											   float[][] wet) {
		int count = wet.length;
		Biquad lfe = Biquad.lowPass(WET_LFE_LOWPASS_HZ, Biquad.DEFAULT_Q,
			SAMPLE_RATE);
		for (int index : snapshot.wetLfeIndices()) {
			if (index >= 0 && index < count) {
				applyBiquad(wet[index], lfe);
			}
		}
		List<SourceSpec> sources = new ArrayList<>(count);
		for (int point = 0; point < count; point++) {
			float[] position = point < snapshot.wetPositions().length
				? snapshot.wetPositions()[point] : new float[3];
			sources.add(new SourceSpec(wet[point], 0, 1.0f, position));
		}
		return sources;
	}

	private static List<SourceSpec> applyLowCrossover(
		IrAcousticSnapshot snapshot, float[] sweep, List<SourceSpec> direct,
		int totalFrames, Map<Object, float[]> cache) {
		int count = direct.size();
		if (count == 0) {
			return direct;
		}
		float[][] signals = new float[count][totalFrames];
		for (int i = 0; i < count; i++) {
			float[] source = direct.get(i).signal();
			System.arraycopy(source, 0, signals[i], 0,
				Math.min(source.length, totalFrames));
		}
		Lr4Crossover crossover = new Lr4Crossover(count, SAMPLE_RATE,
			snapshot.r3CrossoverHz());
		float[][] low = new float[count][totalFrames];
		float[][] high = new float[count][totalFrames];
		crossover.split(signals, totalFrames, low, high);
		SpatialRir lowRir = snapshot.lowRir();
		float lowGain = snapshot.lowGain();
		float[][] lowSignals = new float[count][totalFrames];
		int lowCount = Math.min(count, lowRir.channels());
		for (int i = 0; i < lowCount; i++) {
			float[] lowSignal = filtered(sweep, lowRir.samples()[i], cache);
			System.arraycopy(lowSignal, 0, lowSignals[i], 0,
				Math.min(lowSignal.length, totalFrames));
		}
		// The ARD RIR is modal, not a brick-wall low-pass. Match the live
		// engine: low-pass the R3 signal with the same LR4 branch before it
		// meets the high-passed direct path at the crossover.
		Lr4Crossover lowCrossover = new Lr4Crossover(count, SAMPLE_RATE,
			snapshot.r3CrossoverHz());
		float[][] lowPass = new float[count][totalFrames];
		float[][] lowDiscard = new float[count][totalFrames];
		lowCrossover.split(lowSignals, totalFrames, lowPass, lowDiscard);
		for (int i = 0; i < count; i++) {
			for (int n = 0; n < totalFrames; n++) {
				high[i][n] += lowPass[i][n] * lowGain;
			}
			SourceSpec spec = direct.get(i);
			direct.set(i, new SourceSpec(high[i], spec.delayFrames(),
				spec.gain(), spec.position()));
		}
		return direct;
	}

	private static List<SourceSpec> highPassWet(IrAcousticSnapshot snapshot,
												List<SourceSpec> wet,
												int totalFrames) {
		int count = wet.size();
		if (count == 0) {
			return wet;
		}
		float[][] signals = new float[count][totalFrames];
		for (int i = 0; i < count; i++) {
			float[] source = wet.get(i).signal();
			System.arraycopy(source, 0, signals[i], 0,
				Math.min(source.length, totalFrames));
		}
		Lr4Crossover crossover = new Lr4Crossover(count, SAMPLE_RATE,
			snapshot.r3CrossoverHz());
		float[][] low = new float[count][totalFrames];
		float[][] high = new float[count][totalFrames];
		crossover.split(signals, totalFrames, low, high);
		List<SourceSpec> result = new ArrayList<>(count);
		for (int i = 0; i < count; i++) {
			SourceSpec spec = wet.get(i);
			result.add(new SourceSpec(high[i], spec.delayFrames(),
				spec.gain(), spec.position()));
		}
		return result;
	}

	private static void applyBiquad(float[] samples, Biquad filter) {
		double state1 = 0.0;
		double state2 = 0.0;
		for (int i = 0; i < samples.length; i++) {
			double input = samples[i];
			double output = filter.b0() * input + state1;
			state1 = filter.b1() * input - filter.a1() * output + state2;
			state2 = filter.b2() * input - filter.a2() * output;
			samples[i] = (float) output;
		}
	}

	/** Convolves the sweep with a measurement FIR, cached per taps instance. */
	private static float[] filtered(float[] sweep, float[] taps,
									Map<Object, float[]> cache) {
		if (taps == null || taps.length <= 1) {
			return sweep;
		}
		float[] cached = cache.get(taps);
		if (cached != null) {
			return cached;
		}
		int size = IrFft.nextPowerOfTwo(sweep.length + taps.length);
		double[] ar = new double[size];
		double[] ai = new double[size];
		double[] br = new double[size];
		double[] bi = new double[size];
		for (int i = 0; i < sweep.length; i++) {
			ar[i] = sweep[i];
		}
		for (int i = 0; i < taps.length; i++) {
			br[i] = taps[i];
		}
		IrFft.transform(ar, ai, false);
		IrFft.transform(br, bi, false);
		for (int i = 0; i < size; i++) {
			double re = ar[i] * br[i] - ai[i] * bi[i];
			double im = ar[i] * bi[i] + ai[i] * br[i];
			ar[i] = re;
			ai[i] = im;
		}
		IrFft.transform(ar, ai, true);
		float[] out = new float[sweep.length + taps.length - 1];
		for (int i = 0; i < out.length; i++) {
			out[i] = (float) ar[i];
		}
		cache.put(taps, out);
		return out;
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

		private float[] render(List<SourceSpec> specs, int totalFrames) {
			int limit = ALC10.alcGetInteger(device, ALC11.ALC_MONO_SOURCES);
			List<SourceSpec> used = specs;
			if (limit > 0 && specs.size() > limit) {
				used = new ArrayList<>(specs.subList(0, limit));
				note = "source limit " + limit + " truncated "
					+ (specs.size() - limit) + " sources";
				CinemaLog.warn(CinemaLog.AUDIO,
					"cinema_ir: loopback source limit {} truncated {} sources",
					limit, specs.size() - limit);
			}
			Map<SignalKey, Integer> bufferCache = new HashMap<>();
			if (floatSources) {
				FloatBuffer pcm = BufferUtils.createFloatBuffer(totalFrames);
				for (SourceSpec spec : used) {
					SignalKey key = new SignalKey(spec.signal(),
						spec.delayFrames());
					if (!bufferCache.containsKey(key)) {
						int buffer = uploadFloat(pcm, key, totalFrames);
						bufferCache.put(key, buffer);
						buffers.add(buffer);
					}
				}
			} else {
				ShortBuffer pcm = BufferUtils.createShortBuffer(totalFrames);
				for (SourceSpec spec : used) {
					SignalKey key = new SignalKey(spec.signal(),
						spec.delayFrames());
					if (!bufferCache.containsKey(key)) {
						int buffer = uploadShort(pcm, key, totalFrames);
						bufferCache.put(key, buffer);
						buffers.add(buffer);
					}
				}
			}
			for (SourceSpec spec : used) {
				SignalKey key = new SignalKey(spec.signal(),
					spec.delayFrames());
				Integer buffer = bufferCache.get(key);
				if (buffer == null) {
					continue;
				}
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
				alSourcei(source, AL_BUFFER, buffer);
				alSourcef(source, AL_GAIN, spec.gain());
			}
			sourceCount = sources.size();
			if (sources.isEmpty()) {
				return new float[totalFrames];
			}
			for (int source : sources) {
				alSourcePlay(source);
			}
			float[] mono = new float[totalFrames];
			if (floatCapture) {
				float[] frame = new float[BLOCK_FRAMES * OUTPUT_CHANNELS];
				for (int offset = 0; offset < totalFrames;
					 offset += BLOCK_FRAMES) {
					SOFTLoopback.alcRenderSamplesSOFT(device, frame,
						BLOCK_FRAMES);
					float[] block = IrSweep.downmixStereo(frame, BLOCK_FRAMES);
					int frames = Math.min(BLOCK_FRAMES, totalFrames - offset);
					System.arraycopy(block, 0, mono, offset, frames);
				}
			} else {
				short[] frame = new short[BLOCK_FRAMES * OUTPUT_CHANNELS];
				for (int offset = 0; offset < totalFrames;
					 offset += BLOCK_FRAMES) {
					SOFTLoopback.alcRenderSamplesSOFT(device, frame,
						BLOCK_FRAMES);
					float[] block = IrSweep.downmixStereo(frame, BLOCK_FRAMES);
					int frames = Math.min(BLOCK_FRAMES, totalFrames - offset);
					System.arraycopy(block, 0, mono, offset, frames);
				}
			}
			return mono;
		}

		private int uploadShort(ShortBuffer pcm, SignalKey key,
								int totalFrames) {
			pcm.clear();
			float[] signal = key.signal();
			int delay = key.delayFrames();
			for (int i = 0; i < totalFrames; i++) {
				int index = i - delay;
				double value = index >= 0 && index < signal.length
					? signal[index] : 0.0;
				value = Math.max(-1.0, Math.min(1.0, value));
				pcm.put((short) Math.round(value * 32767.0));
			}
			pcm.flip();
			int buffer = alGenBuffers();
			alBufferData(buffer, AL_FORMAT_MONO16, pcm, SAMPLE_RATE);
			return buffer;
		}

		private int uploadFloat(FloatBuffer pcm, SignalKey key,
								int totalFrames) {
			pcm.clear();
			float[] signal = key.signal();
			int delay = key.delayFrames();
			for (int i = 0; i < totalFrames; i++) {
				int index = i - delay;
				float value = index >= 0 && index < signal.length
					? signal[index] : 0.0f;
				pcm.put(Math.max(-1.0f, Math.min(1.0f, value)));
			}
			pcm.flip();
			int buffer = alGenBuffers();
			alBufferData(buffer, EXTFloat32.AL_FORMAT_MONO_FLOAT32, pcm,
				SAMPLE_RATE);
			return buffer;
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
