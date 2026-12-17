package com.example.cinema.client.media.audio.ir;

import com.example.cinema.client.media.audio.AcousticScale;
import com.example.cinema.client.media.audio.acoustics.propagation.AirAbsorption;
import com.example.cinema.client.media.audio.dsp.Biquad;
import com.example.cinema.client.media.audio.dsp.MinimumPhaseFir;
import com.example.cinema.client.media.audio.playback.CinemaAudioEngine;
import com.example.cinema.client.media.audio.playback.OutputLimiter;
import com.example.cinema.client.media.audio.playback.ReflectionSource;
import com.example.cinema.client.media.audio.reflection.LateReflectionBus;
import com.example.cinema.client.media.audio.rir.Lr4Crossover;
import com.example.cinema.client.media.audio.rir.SpatialRir;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LoopbackMixPlanTest {
	private static final int SR = 48_000;
	private static final int BLOCK = 512;

	@Test
	void streamingMixMatchesFullBufferReference() {
		int totalFrames = 2_300;
		float[] excitation = excitation(1_500);
		IrAcousticSnapshot snapshot = fullSnapshot();
		LoopbackMixPlan plan = LoopbackMixPlan.build(snapshot, excitation,
			totalFrames, false);
		LoopbackMixPlan.Opened opened = plan.open();

		assertEquals(5, opened.sources().size());
		assertEquals(350, opened.sources().get(0).delayFrames());
		assertEquals(725, opened.sources().get(1).delayFrames());
		assertEquals(960, opened.sources().get(2).delayFrames());

		float[] reference = referenceMono(snapshot, excitation, totalFrames);
		float[] actual = opened.monoSum(totalFrames);
		assertClose(reference, actual, 3.0e-4, "streaming mono mix");

		float[] expectedLow = referenceLowPath(snapshot, excitation, totalFrames);
		float[] actualLow = LoopbackMixPlan.lowPathMono(snapshot, excitation,
			totalFrames);
		assertClose(expectedLow, actualLow, 3.0e-4, "streaming low path");
	}

	@Test
	void limiterUsesSamePredictedPeakAsFullBufferPath() {
		int totalFrames = 1_200;
		float[] excitation = excitation(900);
		MinimumPhaseFir[] filters = {
			new MinimumPhaseFir(new float[]{1.0f, -0.2f}, 1.0, 0.0, 0.0,
				"", 0.0, 0.0),
			new MinimumPhaseFir(new float[]{0.8f, 0.1f}, 1.0, 0.0, 0.0,
				"", 0.0, 0.0)
		};
		float[] gains = {1.2f, 0.9f};
		float[] occlusion = {1.0f, 0.7f};
		float[] delays = {0.01f, 0.02f};
		float[][] positions = {{0.0f, 0.0f, -1.0f}, {0.5f, 0.0f, 2.0f}};
		float masterGain = 2.0f;
		float ceilingDb = -12.0f;
		IrAcousticSnapshot snapshot = new IrAcousticSnapshot(
			new int[]{0, 1}, positions, gains, filters, occlusion,
			new float[]{1.0f, 1.0f}, delays, List.of(),
			0, new float[0][], new int[0], List.of(), 0.0, 0.0f,
			0.0, 0.0, false,
			true, ceilingDb, 0.25,
			masterGain, false, null, null, null, 0, 1.0f, 521.0, false);

		LoopbackMixPlan.Opened opened = LoopbackMixPlan.build(snapshot,
			excitation, totalFrames, false).open();
		float fixed = CinemaAudioEngine.OUTPUT_BASE_GAIN;
		float predicted = 0.0f;
		for (int i = 0; i < 2; i++) {
			float[] position = positions[i];
			double distance = Math.max(AirAbsorption.REFERENCE_DISTANCE_METERS,
				AcousticScale.blocksToMeters(radius(position)));
			float baseGain = (float) (gains[i] * occlusion[i] / distance);
			float[] filtered = convolve(excitation, filters[i].taps(),
				totalFrames);
			float peak = 0.0f;
			for (float sample : filtered) {
				peak = Math.max(peak, Math.abs(sample));
			}
			predicted = Math.max(predicted, peak * baseGain * fixed);
		}
		float volume = masterGain;
		float limiter = OutputLimiter.gainFor(
			predicted * Math.max(1.0f, volume), ceilingDb);
		assertEquals(limiter < 0.9999f, opened.limiterEngaged());
		for (int i = 0; i < 2; i++) {
			float[] position = positions[i];
			double distance = Math.max(AirAbsorption.REFERENCE_DISTANCE_METERS,
				AcousticScale.blocksToMeters(radius(position)));
			float baseGain = (float) (gains[i] * occlusion[i] / distance);
			float expectedGain = baseGain * fixed * volume * limiter;
			assertEquals(expectedGain, opened.sources().get(i).gain(), 1.0e-6f);
		}
		assertTrue(opened.limiterEngaged() || limiter >= 0.9999f);
	}

	@Test
	void offlineLateBusKeepsTapsBeyondLiveHistoryLimit() {
		double delaySeconds = 7.0;
		IrAcousticSnapshot snapshot = lateTapSnapshot(delaySeconds, 10.0);
		assertEquals(524_288, LoopbackMixPlan.lateHistoryFrames(snapshot));
		int delayFrames = (int) Math.round(delaySeconds * SR);
		int totalFrames = delayFrames + BLOCK;
		LoopbackMixPlan.Opened opened = LoopbackMixPlan.build(snapshot,
			impulse(1), totalFrames, false).open();
		assertTrue(opened.sources().stream()
			.anyMatch(source -> source.kind() == LoopbackMixPlan.Kind.WET));
		float[] mono = opened.monoSum(totalFrames);
		for (int i = 0; i < delayFrames; i++) {
			assertEquals(0.0f, mono[i], 0.0f, "silence before tap " + i);
		}
		boolean heard = false;
		for (int i = delayFrames; i < mono.length; i++) {
			if (Math.abs(mono[i]) > 0.0f) {
				heard = true;
				break;
			}
		}
		assertTrue(heard, "7 s late tap is rendered at its delay");
	}

	@Test
	void offlineLateBusStillHonoursDelayBudgetAndRejectsHugeHistory() {
		IrAcousticSnapshot filtered = lateTapSnapshot(7.0, 6.0);
		LoopbackMixPlan.Opened opened = LoopbackMixPlan.build(filtered,
			impulse(1), 1_024, false).open();
		assertTrue(opened.sources().stream()
			.noneMatch(source -> source.kind() == LoopbackMixPlan.Kind.WET));
		IrAcousticSnapshot huge = lateTapSnapshot(200.0, 300.0);
		assertThrows(IllegalArgumentException.class,
			() -> LoopbackMixPlan.build(huge, impulse(1), 1_024, false));
	}

	private static float[] impulse(int frames) {
		float[] samples = new float[frames];
		if (frames > 0) {
			samples[0] = 1.0f;
		}
		return samples;
	}

	private static IrAcousticSnapshot lateTapSnapshot(double delaySeconds,
													   double budgetSeconds) {
		return new IrAcousticSnapshot(
			new int[0], new float[0][], new float[0],
			new MinimumPhaseFir[0], new float[0], new float[0],
			new float[0], List.of(),
			1, new float[][]{{0.0f, 0.0f, -1.0f}}, new int[0],
			List.of(new LateReflectionBus.Tap(0, delaySeconds, 0.2,
				4_000.0)),
			budgetSeconds, 0.0f, 0.0, 0.0, true,
			false, -1.0f, 0.1,
			1.0f, false,
			null, null, null,
			0, 1.0f, 521.0, false);
	}

	@Test
	void delayedSignalAlignsNonBlockAlignedDelay() {
		LoopbackMixPlan.BlockSignal ramp = new LoopbackMixPlan.BlockSignal() {
			@Override
			void compute(int index, float[] out) {
				for (int i = 0; i < BLOCK; i++) {
					out[i] = index * BLOCK + i + 1;
				}
			}
		};
		LoopbackMixPlan.DelayedSignal delayed =
			new LoopbackMixPlan.DelayedSignal(ramp, 700);
		int blocks = 5;
		float[] actual = new float[blocks * BLOCK];
		for (int b = 0; b < blocks; b++) {
			System.arraycopy(delayed.block(b), 0, actual, b * BLOCK, BLOCK);
		}
		for (int n = 0; n < actual.length; n++) {
			float expected = n - 700 >= 0 ? n - 700 + 1 : 0.0f;
			assertEquals(expected, actual[n], 0.0f, "sample " + n);
		}
	}

	private static IrAcousticSnapshot fullSnapshot() {
		MinimumPhaseFir longFilter = new MinimumPhaseFir(
			impulseTaps(700), 1.0, 0.0, 0.0, "", 0.0, 0.0);
		MinimumPhaseFir shortFilter = new MinimumPhaseFir(
			impulseTaps(9), 1.0, 0.0, 0.0, "", 0.0, 0.0);
		SpatialRir lowRir = new SpatialRir(SR, 2,
			new float[][]{impulseTaps(610), impulseTaps(610)},
			0.0, 610.0 / SR, 0L, 0L, "test-low");
		MinimumPhaseFir reflectionFilter = new MinimumPhaseFir(
			new float[]{0.6f, -0.15f, 0.05f}, 1.0, 0.0, 0.0, "",
			0.0, 0.0);
		List<ReflectionSource> reflections = List.of(
			new ReflectionSource("r0", 0, -1.0f, 0.5f, 1.0f, 0.35f,
				0.02, reflectionFilter));
		List<LateReflectionBus.Tap> taps = List.of(
			new LateReflectionBus.Tap(0, 0.03, 0.25, 4_000.0),
			new LateReflectionBus.Tap(1, 0.045, 0.20, 3_000.0));
		return new IrAcousticSnapshot(
			new int[]{0, 1},
			new float[][]{{0.0f, 0.0f, -1.0f}, {0.3f, 0.0f, 2.0f}},
			new float[]{0.8f, 1.1f},
			new MinimumPhaseFir[]{longFilter, shortFilter},
			new float[]{1.0f, 0.5f},
			new float[]{1.0f, 1.0f},
			new float[]{0.0073f, 0.0151f},
			reflections,
			2, new float[][]{{-0.5f, 0.0f, 0.5f}, {0.5f, 0.0f, 0.5f}},
			new int[]{0},
			taps, 0.1, 0.0f, -3.0, -2.0, true,
			false, -1.0f, 0.1,
			0.8f, false,
			null, null, lowRir,
			0, 0.65f, 521.0, true);
	}

	private static float[] referenceMono(IrAcousticSnapshot snapshot,
										 float[] excitation, int total) {
		List<float[]> signals = new java.util.ArrayList<>();
		List<Float> gains = new java.util.ArrayList<>();
		float fixed = CinemaAudioEngine.OUTPUT_BASE_GAIN;
		float volume = snapshot.masterGain();
		float directGain = fixed * volume;
		float[][] direct = new float[2][total];
		for (int i = 0; i < 2; i++) {
			direct[i] = convolve(excitation, snapshot.filters()[i].taps(),
				total);
		}
		Lr4Crossover directCrossover = new Lr4Crossover(2, SR,
			snapshot.r3CrossoverHz());
		float[][] directLow = new float[2][total];
		float[][] directHigh = new float[2][total];
		directCrossover.split(direct, total, directLow, directHigh);
		float[][] lowInput = new float[2][total];
		for (int i = 0; i < 2; i++) {
			lowInput[i] = convolve(excitation,
				snapshot.lowRir().samples()[i], total);
		}
		Lr4Crossover lowCrossover = new Lr4Crossover(2, SR,
			snapshot.r3CrossoverHz());
		float[][] lowPass = new float[2][total];
		float[][] discarded = new float[2][total];
		lowCrossover.split(lowInput, total, lowPass, discarded);
		for (int i = 0; i < 2; i++) {
			float[] combined = new float[total];
			for (int n = 0; n < total; n++) {
				combined[n] = directHigh[i][n]
					+ lowPass[i][n] * snapshot.lowGain();
			}
			signals.add(combined);
			float[] pos = snapshot.positions()[i];
			double distance = Math.max(AirAbsorption.REFERENCE_DISTANCE_METERS,
				AcousticScale.blocksToMeters(radius(pos)));
			float base = (float) (snapshot.gains()[i]
				* snapshot.occlusionGains()[i] / distance);
			gains.add(base * directGain);
		}
		ReflectionSource reflection = snapshot.reflections().get(0);
		signals.add(convolve(excitation, reflection.filter().taps(), total));
		gains.add(reflection.gain() * directGain);

		int wetCount = snapshot.wetPointCount();
		LateReflectionBus bus = new LateReflectionBus(SR, 262_144,
			CinemaAudioEngine.LATE_BUS_MAX_TAPS, 0.0);
		bus.setOutputCount(wetCount);
		bus.setTaps(snapshot.lateTaps(), snapshot.lateMaxDelaySeconds(),
			snapshot.lateMinGain());
		float[][] wet = new float[wetCount][total];
		float[][] input = new float[LateReflectionBus.CHANNELS][BLOCK];
		float[][] output = new float[wetCount][BLOCK];
		for (int offset = 0; offset < total; offset += BLOCK) {
			int frames = Math.min(BLOCK, total - offset);
			for (int channel = 0; channel < LateReflectionBus.CHANNELS;
				 channel++) {
				for (int i = 0; i < frames; i++) {
					int index = offset + i;
					input[channel][i] = index < excitation.length
						? excitation[index] : 0.0f;
				}
			}
			bus.process(input, frames, output);
			for (int point = 0; point < wetCount; point++) {
				System.arraycopy(output[point], 0, wet[point], offset, frames);
			}
		}
		applyBiquad(wet[0], Biquad.lowPass(120.0, Biquad.DEFAULT_Q, SR));
		Lr4Crossover wetCrossover = new Lr4Crossover(wetCount, SR,
			snapshot.r3CrossoverHz());
		float[][] wetLow = new float[wetCount][total];
		float[][] wetHigh = new float[wetCount][total];
		wetCrossover.split(wet, total, wetLow, wetHigh);
		float wetTrim = (float) Math.pow(10.0, snapshot.wetGainDb() / 20.0);
		float wetGain = wetTrim * fixed * volume;
		for (int point = 0; point < wetCount; point++) {
			signals.add(wetHigh[point]);
			gains.add(wetGain);
		}
		float[] mono = new float[total];
		for (int s = 0; s < signals.size(); s++) {
			float[] signal = signals.get(s);
			float gain = gains.get(s);
			for (int i = 0; i < total; i++) {
				mono[i] += signal[i] * gain;
			}
		}
		return mono;
	}

	private static float[] referenceLowPath(IrAcousticSnapshot snapshot,
											float[] excitation, int total) {
		int count = 2;
		float[][] filtered = new float[count][total];
		for (int i = 0; i < count; i++) {
			filtered[i] = convolve(excitation,
				snapshot.lowRir().samples()[i], total);
		}
		Lr4Crossover crossover = new Lr4Crossover(count, SR,
			snapshot.r3CrossoverHz());
		float[][] low = new float[count][total];
		float[][] discard = new float[count][total];
		crossover.split(filtered, total, low, discard);
		float[] mono = new float[total];
		for (int i = 0; i < count; i++) {
			float gain = (float) (snapshot.gains()[i]
				* snapshot.occlusionGains()[i]
				* CinemaAudioEngine.OUTPUT_BASE_GAIN);
			for (int n = 0; n < total; n++) {
				mono[n] += low[i][n] * gain;
			}
		}
		return mono;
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

	private static float[] convolve(float[] input, float[] taps, int limit) {
		if (taps == null || taps.length <= 1) {
			float[] out = new float[limit];
			System.arraycopy(input, 0, out, 0, Math.min(input.length, limit));
			return out;
		}
		float[] out = new float[limit];
		for (int n = 0; n < limit; n++) {
			double sum = 0.0;
			int start = Math.max(0, n - taps.length + 1);
			int end = Math.min(input.length - 1, n);
			for (int i = start; i <= end; i++) {
				sum += input[i] * (double) taps[n - i];
			}
			out[n] = (float) sum;
		}
		return out;
	}

	private static float[] excitation(int frames) {
		float[] samples = new float[frames];
		for (int i = 0; i < frames; i++) {
			samples[i] = (float) (Math.sin(i * 0.013) * 0.5
				+ Math.cos(i * 0.029) * 0.2);
		}
		return samples;
	}

	private static float[] impulseTaps(int length) {
		float[] taps = new float[length];
		for (int i = 0; i < length; i++) {
			taps[i] = (float) (Math.sin(i * 0.021 + 0.3)
				* Math.exp(-i / 180.0));
		}
		return taps;
	}

	private static double radius(float[] position) {
		return Math.sqrt(position[0] * position[0]
			+ position[1] * position[1] + position[2] * position[2]);
	}

	private static void assertClose(float[] expected, float[] actual,
									double tolerance, String label) {
		assertEquals(expected.length, actual.length);
		for (int i = 0; i < expected.length; i++) {
			double error = Math.abs(expected[i] - actual[i]);
			if (error > tolerance) {
				assertEquals(expected[i], actual[i], tolerance,
					label + " sample " + i);
			}
		}
	}
}
