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
import com.example.cinema.client.media.audio.rir.LegacyTapBaker;
import com.example.cinema.client.media.audio.rir.Lr4Crossover;
import com.example.cinema.client.media.audio.rir.MatrixPartitionedConvolver;
import com.example.cinema.client.media.audio.rir.SpatialRir;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Streaming rebuild of the loopback measurement mix. Every source is a pull
 * chain over 512-frame blocks; no full-length channel matrices are allocated.
 */
final class LoopbackMixPlan {
	static final int SAMPLE_RATE = LoopbackIrEngine.SAMPLE_RATE;
	static final int BLOCK_FRAMES = LoopbackIrEngine.BLOCK_FRAMES;
	private static final int MIN_LATE_HISTORY_FRAMES = 2;
	/**
	 * Offline export history is sized from the snapshot instead of the live
	 * 5.46 s bus, but stays bounded to keep the ring allocation practical.
	 */
	private static final int MAX_LATE_HISTORY_FRAMES = 1 << 22;
	private static final double MAX_MASTER_GAIN = Math.pow(10.0, 18.0 / 20.0);
	private static final double WET_LFE_LOWPASS_HZ = 120.0;

	enum Kind {
		DIRECT, REFLECTION, WET
	}

	record Source(BlockSignal signal, int delayFrames, float gain,
				  float[] position, Kind kind, int directIndex) {
	}

	record Opened(List<Source> sources, boolean limiterEngaged) {
		/** Mono sum in source order, streaming one block at a time. */
		float[] monoSum(int totalFrames) {
			float[] mono = new float[totalFrames];
			int blocks = (totalFrames + BLOCK_FRAMES - 1) / BLOCK_FRAMES;
			for (int blockIndex = 0; blockIndex < blocks; blockIndex++) {
				int offset = blockIndex * BLOCK_FRAMES;
				int limit = Math.min(BLOCK_FRAMES, totalFrames - offset);
				for (Source source : sources) {
					float[] block = source.signal().block(blockIndex);
					float gain = source.gain();
					for (int i = 0; i < limit; i++) {
						mono[offset + i] += block[i] * gain;
					}
				}
			}
			return mono;
		}
	}

	private record ReflectionSpec(float[] taps, int delayFrames, float gain,
								  float[] position) {
	}

	private final IrAcousticSnapshot snapshot;
	private final float[] excitation;
	private final int totalFrames;
	private final float[] directGains;
	private final int[] directDelays;
	private final float[][] directTaps;
	private final List<ReflectionSpec> reflections;
	private final int wetCount;
	private final float directGain;
	private final float wetGain;
	private final boolean limiterEngaged;
	private final Map<Object, BlockFir.Kernel> kernels = new IdentityHashMap<>();

	private LoopbackMixPlan(IrAcousticSnapshot snapshot, float[] excitation,
							int totalFrames, boolean levelNeutral) {
		this.snapshot = snapshot;
		this.excitation = excitation;
		this.totalFrames = totalFrames;
		float volume = levelNeutral ? 1.0f : masterVolume(snapshot);
		float fixed = CinemaAudioEngine.OUTPUT_BASE_GAIN;

		int directCount = snapshot.directSourceCount();
		directGains = new float[directCount];
		directDelays = new int[directCount];
		directTaps = new float[directCount][];
		int delayFallbacks = 0;
		for (int i = 0; i < directCount; i++) {
			float[] position = snapshot.positions()[i];
			float gain = gainAt(snapshot.gains(), i, 1.0f)
				* gainAt(snapshot.occlusionGains(), i, 1.0f);
			double distance = Math.max(AirAbsorption.REFERENCE_DISTANCE_METERS,
				AcousticScale.blocksToMeters(radius(position)));
			gain = (float) (gain / distance);
			float[] taps;
			if (snapshot.directRir() != null
				&& i < snapshot.directRir().channels()) {
				taps = snapshot.directRir().samples()[i];
			} else {
				taps = filterAt(snapshot.filters(), i).taps();
			}
			int delay = delayFrames(snapshot.delays(), i);
			if (delay == 0) {
				int geometric = (int) Math.round(distance
					/ DirectPropagationDelay.SPEED_OF_SOUND * SAMPLE_RATE);
				if (geometric > 0) {
					delay = geometric;
					delayFallbacks++;
				}
			}
			directGains[i] = gain;
			directDelays[i] = delay;
			directTaps[i] = taps;
		}
		if (delayFallbacks > 0) {
			CinemaLog.warn(CinemaLog.AUDIO,
				"cinema_ir: {} direct source(s) had a zero delay; used "
					+ "geometric flight time", delayFallbacks);
		}

		List<ReflectionSpec> reflectionList = new ArrayList<>();
		for (ReflectionSource reflection : snapshot.reflections()) {
			if (reflection == null || reflection.gain() <= 0.0f) {
				continue;
			}
			MinimumPhaseFir filter = reflection.filter();
			reflectionList.add(new ReflectionSpec(
				filter == null ? null : filter.taps(),
				(int) Math.round(reflection.delaySeconds() * SAMPLE_RATE),
				reflection.gain(),
				new float[]{reflection.x(), reflection.y(), reflection.z()}));
		}
		reflections = List.copyOf(reflectionList);

		wetCount = resolveWetCount(snapshot);
		double wetGainDb = snapshot.lateMatrix() != null
			? snapshot.lateMatrixGainDb() : snapshot.wetGainDb();
		float wetTrim = snapshot.wetEnabled()
			? (float) Math.pow(10.0, wetGainDb / 20.0) : 0.0f;
		float wetScene = wetTrim * fixed;

		float limiter = 1.0f;
		if (!levelNeutral && snapshot.limiterEnabled()) {
			float predictedPeak = predictedPeak(fixed, wetScene, volume,
				directCount);
			limiter = OutputLimiter.gainFor(
				predictedPeak * Math.max(1.0f, volume),
				snapshot.limiterCeilingDb());
		}
		directGain = fixed * volume * limiter;
		wetGain = wetScene * volume * limiter;
		limiterEngaged = limiter < 0.9999f;
	}

	static LoopbackMixPlan build(IrAcousticSnapshot snapshot,
								 float[] excitation, int totalFrames,
								 boolean levelNeutral) {
		return new LoopbackMixPlan(snapshot, excitation, totalFrames,
			levelNeutral);
	}

	/**
	 * Smallest power-of-two history that keeps every tap allowed by the
	 * snapshot's delay budget without imposing the live engine's fixed
	 * 262144-frame history cap.
	 */
	static int lateHistoryFrames(IrAcousticSnapshot snapshot) {
		double maxTapDelay = 0.0;
		for (LateReflectionBus.Tap tap : snapshot.lateTaps()) {
			if (tap != null && Double.isFinite(tap.delaySeconds())) {
				maxTapDelay = Math.max(maxTapDelay, tap.delaySeconds());
			}
		}
		double beyondMaxTap = maxTapDelay > 0.0
			? Math.nextUp(maxTapDelay) : Double.MIN_VALUE;
		double budget = snapshot.lateMaxDelaySeconds();
		double neededSeconds = Double.isFinite(budget)
			? Math.min(Math.max(0.0, budget), beyondMaxTap)
			: beyondMaxTap;
		if (!(neededSeconds > 0.0)) {
			return MIN_LATE_HISTORY_FRAMES;
		}
		if (neededSeconds
			> MAX_LATE_HISTORY_FRAMES / (double) SAMPLE_RATE) {
			throw new IllegalArgumentException(
				"late reflection delay exceeds the offline history limit");
		}
		int required = (int) Math.ceil(neededSeconds * SAMPLE_RATE);
		required = Math.max(MIN_LATE_HISTORY_FRAMES, required);
		int history = IrFft.nextPowerOfTwo(required);
		if (history > MAX_LATE_HISTORY_FRAMES) {
			throw new IllegalArgumentException(
				"late reflection delay exceeds the offline history limit");
		}
		return history;
	}

	private static int resolveWetCount(IrAcousticSnapshot snapshot) {
		LegacyTapBaker.BakedMatrix matrix = snapshot.lateMatrix();
		if (matrix != null) {
			int count = Math.min(snapshot.wetPointCount(),
				matrix.outputChannels());
			if (count <= 0 || matrix.inputChannels() <= 0
				|| matrix.sampleRate() != SAMPLE_RATE) {
				return 0;
			}
			return count;
		}
		int count = Math.min(snapshot.wetPointCount(),
			LateReflectionBus.MAX_OUTPUT_CHANNELS);
		if (count <= 0 || snapshot.lateTaps().isEmpty()) {
			return 0;
		}
		LateReflectionBus probe = new LateReflectionBus(SAMPLE_RATE,
			lateHistoryFrames(snapshot), CinemaAudioEngine.LATE_BUS_MAX_TAPS,
			0.0);
		probe.setOutputCount(count);
		probe.setTaps(snapshot.lateTaps(), snapshot.lateMaxDelaySeconds(),
			snapshot.lateMinGain());
		return probe.tapCount() == 0 ? 0 : count;
	}

	private float predictedPeak(float fixed, float wetScene, float volume,
								int directCount) {
		List<BlockSignal> directSignals = new ArrayList<>(directCount);
		for (int i = 0; i < directCount; i++) {
			directSignals.add(buildDirectSignal(i));
		}
		List<BlockSignal> wetSignals = buildWetSignals();
		float[] directPeaks = new float[directCount];
		float[] wetPeaks = new float[wetSignals.size()];
		int blocks = (totalFrames + BLOCK_FRAMES - 1) / BLOCK_FRAMES;
		for (int blockIndex = 0; blockIndex < blocks; blockIndex++) {
			int offset = blockIndex * BLOCK_FRAMES;
			int limit = Math.min(BLOCK_FRAMES, totalFrames - offset);
			for (int i = 0; i < directCount; i++) {
				directPeaks[i] = Math.max(directPeaks[i],
					peak(directSignals.get(i).block(blockIndex), limit));
			}
			for (int i = 0; i < wetSignals.size(); i++) {
				wetPeaks[i] = Math.max(wetPeaks[i],
					peak(wetSignals.get(i).block(blockIndex), limit));
			}
		}
		float[] channelPeaks = new float[LateReflectionBus.CHANNELS];
		for (int i = 0; i < directCount; i++) {
			int channel = i < snapshot.sourceChannels().length
				? snapshot.sourceChannels()[i] : i % LateReflectionBus.CHANNELS;
			channel = Math.max(0, Math.min(LateReflectionBus.CHANNELS - 1,
				channel));
			channelPeaks[channel] += directPeaks[i] * directGains[i] * fixed;
		}
		float wetSum = 0.0f;
		for (float wetPeak : wetPeaks) {
			wetSum += wetPeak * wetScene;
		}
		float predicted = wetSum;
		for (float channelPeak : channelPeaks) {
			predicted = Math.max(predicted, channelPeak + wetSum);
		}
		return predicted;
	}

	private static float peak(float[] samples, int limit) {
		float peak = 0.0f;
		for (int i = 0; i < limit; i++) {
			float value = Math.abs(samples[i]);
			if (value > peak) {
				peak = value;
			}
		}
		return peak;
	}

	Opened open() {
		int directCount = snapshot.directSourceCount();
		List<BlockSignal> directSignals = new ArrayList<>(directCount);
		for (int i = 0; i < directCount; i++) {
			directSignals.add(buildDirectSignal(i));
		}
		List<BlockSignal> reflectionSignals = new ArrayList<>(reflections.size());
		for (ReflectionSpec reflection : reflections) {
			reflectionSignals.add(wrapFir(new ExcitationSignal(excitation),
				reflection.taps()));
		}
		List<BlockSignal> wetSignals = buildWetSignals();

		List<Source> sources = new ArrayList<>(directCount
			+ reflectionSignals.size() + wetSignals.size());
		for (int i = 0; i < directCount; i++) {
			sources.add(new Source(directSignals.get(i), directDelays[i],
				directGains[i] * directGain, snapshot.positions()[i],
				Kind.DIRECT, i));
		}
		for (int i = 0; i < reflectionSignals.size(); i++) {
			ReflectionSpec reflection = reflections.get(i);
			sources.add(new Source(reflectionSignals.get(i),
				reflection.delayFrames(), reflection.gain() * directGain,
				reflection.position(), Kind.REFLECTION, -1));
		}
		for (int point = 0; point < wetSignals.size(); point++) {
			float[] position = point < snapshot.wetPositions().length
				? snapshot.wetPositions()[point] : new float[3];
			sources.add(new Source(wetSignals.get(point), 0, wetGain,
				position, Kind.WET, -1));
		}
		return new Opened(List.copyOf(sources), limiterEngaged);
	}

	private BlockSignal buildDirectSignal(int index) {
		BlockSignal signal = wrapFir(new ExcitationSignal(excitation),
			directTaps[index]);
		if (!snapshot.r3LowEnabled() || snapshot.lowRir() == null) {
			return signal;
		}
		BlockSignal high = new CrossoverNode(signal,
			snapshot.r3CrossoverHz(), true);
		SpatialRir lowRir = snapshot.lowRir();
		if (index >= lowRir.channels()) {
			return high;
		}
		BlockSignal low = wrapFir(new ExcitationSignal(excitation),
			lowRir.samples()[index]);
		low = new CrossoverNode(low, snapshot.r3CrossoverHz(), false);
		return new SumNode(high, low, snapshot.lowGain());
	}

	private List<BlockSignal> buildWetSignals() {
		List<BlockSignal> signals = new ArrayList<>(wetCount);
		if (wetCount <= 0) {
			return signals;
		}
		WetBank bank = new WetBank(snapshot, new ExcitationSignal(excitation),
			wetCount);
		Biquad lfe = Biquad.lowPass(WET_LFE_LOWPASS_HZ, Biquad.DEFAULT_Q,
			SAMPLE_RATE);
		boolean lowActive = snapshot.r3LowEnabled() && snapshot.lowRir() != null;
		for (int point = 0; point < wetCount; point++) {
			BlockSignal signal = new WetChannelNode(bank, point);
			for (int index : snapshot.wetLfeIndices()) {
				if (index == point) {
					signal = new BiquadNode(signal, lfe);
				}
			}
			if (lowActive) {
				signal = new CrossoverNode(signal,
					snapshot.r3CrossoverHz(), true);
			}
			signals.add(signal);
		}
		return signals;
	}

	private BlockSignal wrapFir(BlockSignal upstream, float[] taps) {
		if (taps == null || taps.length <= 1) {
			return upstream;
		}
		BlockFir.Kernel kernel = kernels.get(taps);
		if (kernel == null) {
			kernel = BlockFir.prepare(taps);
			kernels.put(taps, kernel);
		}
		return new FirNode(upstream, kernel);
	}

	static float[] lowPathMono(IrAcousticSnapshot snapshot, float[] excitation,
							   int totalFrames) {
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
		List<BlockSignal> channels = new ArrayList<>(count);
		float[] gains = new float[count];
		Map<Object, BlockFir.Kernel> kernels = new IdentityHashMap<>();
		for (int i = 0; i < count; i++) {
			float[] taps = lowRir.samples()[i];
			BlockSignal signal = new ExcitationSignal(excitation);
			if (taps != null && taps.length > 1) {
				BlockFir.Kernel kernel = kernels.get(taps);
				if (kernel == null) {
					kernel = BlockFir.prepare(taps);
					kernels.put(taps, kernel);
				}
				signal = new FirNode(signal, kernel);
			}
			channels.add(new CrossoverNode(signal, snapshot.r3CrossoverHz(),
				false));
			gains[i] = (float) (gainAt(snapshot.gains(), i, 1.0f)
				* gainAt(snapshot.occlusionGains(), i, 1.0f)
				* CinemaAudioEngine.OUTPUT_BASE_GAIN);
		}
		int blocks = (totalFrames + BLOCK_FRAMES - 1) / BLOCK_FRAMES;
		for (int blockIndex = 0; blockIndex < blocks; blockIndex++) {
			int offset = blockIndex * BLOCK_FRAMES;
			int limit = Math.min(BLOCK_FRAMES, totalFrames - offset);
			for (int i = 0; i < count; i++) {
				float[] block = channels.get(i).block(blockIndex);
				float gain = gains[i];
				for (int n = 0; n < limit; n++) {
					mono[offset + n] += block[n] * gain;
				}
			}
		}
		return mono;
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

	abstract static class BlockSignal {
		private int lastIndex = Integer.MIN_VALUE;
		private final float[] output = new float[BLOCK_FRAMES];

		final float[] block(int index) {
			if (index == lastIndex) {
				return output;
			}
			if (lastIndex != Integer.MIN_VALUE && index != lastIndex + 1) {
				throw new IllegalStateException(
					"signal blocks must be consumed in order");
			}
			compute(index, output);
			lastIndex = index;
			return output;
		}

		abstract void compute(int index, float[] out);
	}

	private static final class ExcitationSignal extends BlockSignal {
		private final float[] samples;

		private ExcitationSignal(float[] samples) {
			this.samples = samples;
		}

		@Override
		void compute(int index, float[] out) {
			int start = index * BLOCK_FRAMES;
			for (int i = 0; i < BLOCK_FRAMES; i++) {
				int sourceIndex = start + i;
				out[i] = sourceIndex >= 0 && sourceIndex < samples.length
					? samples[sourceIndex] : 0.0f;
			}
		}
	}

	private static final class FirNode extends BlockSignal {
		private final BlockSignal upstream;
		private final BlockFir fir;

		private FirNode(BlockSignal upstream, BlockFir.Kernel kernel) {
			this.upstream = upstream;
			this.fir = new BlockFir(kernel);
		}

		@Override
		void compute(int index, float[] out) {
			float[] result = fir.process(upstream.block(index));
			System.arraycopy(result, 0, out, 0, BLOCK_FRAMES);
		}
	}

	private static final class BiquadNode extends BlockSignal {
		private final BlockSignal upstream;
		private final Biquad filter;
		private double state1;
		private double state2;

		private BiquadNode(BlockSignal upstream, Biquad filter) {
			this.upstream = upstream;
			this.filter = filter;
		}

		@Override
		void compute(int index, float[] out) {
			float[] input = upstream.block(index);
			for (int i = 0; i < BLOCK_FRAMES; i++) {
				double x = input[i];
				double y = filter.b0() * x + state1;
				state1 = filter.b1() * x - filter.a1() * y + state2;
				state2 = filter.b2() * x - filter.a2() * y;
				out[i] = (float) y;
			}
		}
	}

	private static final class CrossoverNode extends BlockSignal {
		private final BlockSignal upstream;
		private final Lr4Crossover crossover;
		private final boolean high;
		private final float[][] input = new float[1][BLOCK_FRAMES];
		private final float[][] low = new float[1][BLOCK_FRAMES];
		private final float[][] highOutput = new float[1][BLOCK_FRAMES];

		private CrossoverNode(BlockSignal upstream, double crossoverHz,
							  boolean high) {
			this.upstream = upstream;
			this.crossover = new Lr4Crossover(1, SAMPLE_RATE, crossoverHz);
			this.high = high;
		}

		@Override
		void compute(int index, float[] out) {
			input[0] = upstream.block(index);
			crossover.split(input, BLOCK_FRAMES, low, highOutput);
			float[] selected = high ? highOutput[0] : low[0];
			System.arraycopy(selected, 0, out, 0, BLOCK_FRAMES);
		}
	}

	private static final class SumNode extends BlockSignal {
		private final BlockSignal high;
		private final BlockSignal low;
		private final float lowGain;

		private SumNode(BlockSignal high, BlockSignal low, float lowGain) {
			this.high = high;
			this.low = low;
			this.lowGain = lowGain;
		}

		@Override
		void compute(int index, float[] out) {
			float[] highBlock = high.block(index);
			float[] lowBlock = low.block(index);
			for (int i = 0; i < BLOCK_FRAMES; i++) {
				out[i] = highBlock[i] + lowBlock[i] * lowGain;
			}
		}
	}

	private static final class WetChannelNode extends BlockSignal {
		private final WetBank bank;
		private final int channel;

		private WetChannelNode(WetBank bank, int channel) {
			this.bank = bank;
			this.channel = channel;
		}

		@Override
		void compute(int index, float[] out) {
			System.arraycopy(bank.row(index, channel), 0, out, 0, BLOCK_FRAMES);
		}
	}

	private static final class WetBank {
		private final BlockSignal excitation;
		private final MatrixPartitionedConvolver matrixConvolver;
		private final LateReflectionBus bus;
		private final float[][] input;
		private final float[][] output;
		private int lastIndex = Integer.MIN_VALUE;

		private WetBank(IrAcousticSnapshot snapshot, BlockSignal excitation,
						int count) {
			this.excitation = excitation;
			LegacyTapBaker.BakedMatrix matrix = snapshot.lateMatrix();
			if (matrix != null) {
				matrixConvolver = new MatrixPartitionedConvolver(
					matrix.inputChannels(), matrix.outputChannels(),
					SAMPLE_RATE, BLOCK_FRAMES, matrix.lengthSeconds());
				matrixConvolver.swap(matrixConvolver.prepare(matrix));
				bus = null;
				input = new float[matrix.inputChannels()][BLOCK_FRAMES];
				output = new float[matrix.outputChannels()][BLOCK_FRAMES];
			} else {
				matrixConvolver = null;
				bus = new LateReflectionBus(SAMPLE_RATE,
					lateHistoryFrames(snapshot),
					CinemaAudioEngine.LATE_BUS_MAX_TAPS, 0.0);
				bus.setOutputCount(count);
				bus.setTaps(snapshot.lateTaps(),
					snapshot.lateMaxDelaySeconds(), snapshot.lateMinGain());
				input = new float[LateReflectionBus.CHANNELS][BLOCK_FRAMES];
				output = new float[count][BLOCK_FRAMES];
			}
		}

		private float[] row(int index, int channel) {
			if (index != lastIndex) {
				if (lastIndex != Integer.MIN_VALUE
					&& index != lastIndex + 1) {
					throw new IllegalStateException(
						"wet blocks must be consumed in order");
				}
				float[] source = excitation.block(index);
				for (float[] row : input) {
					System.arraycopy(source, 0, row, 0, BLOCK_FRAMES);
				}
				if (matrixConvolver != null) {
					matrixConvolver.processBlock(input, BLOCK_FRAMES, output);
				} else {
					bus.process(input, BLOCK_FRAMES, output);
				}
				lastIndex = index;
			}
			return output[channel];
		}
	}

	/**
	 * Delays a block signal by an arbitrary frame count without materializing
	 * the full signal. Only the latest two source blocks are retained.
	 */
	static final class DelayedSignal {
		private final BlockSignal upstream;
		private final int delayFrames;
		private final float[] output = new float[BLOCK_FRAMES];
		private final float[] previous = new float[BLOCK_FRAMES];
		private final float[] current = new float[BLOCK_FRAMES];
		private int fetchedThrough = -1;

		DelayedSignal(BlockSignal upstream, int delayFrames) {
			this.upstream = upstream;
			this.delayFrames = delayFrames;
		}

		float[] block(int outputBlock) {
			long start = (long) outputBlock * BLOCK_FRAMES - delayFrames;
			long end = start + BLOCK_FRAMES - 1L;
			if (end >= 0L) {
				int neededBlock = (int) (end / BLOCK_FRAMES);
				while (fetchedThrough < neededBlock) {
					fetchedThrough++;
					float[] fetched = upstream.block(fetchedThrough);
					System.arraycopy(current, 0, previous, 0, BLOCK_FRAMES);
					System.arraycopy(fetched, 0, current, 0, BLOCK_FRAMES);
				}
			}
			for (int i = 0; i < BLOCK_FRAMES; i++) {
				long index = start + i;
				if (index < 0L) {
					output[i] = 0.0f;
					continue;
				}
				int block = (int) (index / BLOCK_FRAMES);
				int offset = (int) (index % BLOCK_FRAMES);
				if (block == fetchedThrough) {
					output[i] = current[offset];
				} else if (block == fetchedThrough - 1) {
					output[i] = previous[offset];
				} else {
					output[i] = 0.0f;
				}
			}
			return output;
		}
	}
}
