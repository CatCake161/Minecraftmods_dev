package com.example.cinema.client.media.audio.rir;

import com.example.cinema.CinemaLog;
import com.example.cinema.client.media.audio.acoustics.truth.AcousticSceneTruth;
import com.example.cinema.client.media.audio.dsp.ArdMultiBoxCudaSolver;
import com.example.cinema.client.media.audio.playback.CinemaAudioEngine;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

/**
 * Offline/background multi-box ARD driver for the R3 low path.
 *
 * <p>The low band ends at the LR4 crossover, so the modal solve may run at a
 * lower sample rate and be interpolated back to the engine rate. This keeps
 * the per-step interface loop usable while preserving the 0-700 Hz band.
 */
public final class ArdMultiBoxWaveRirSolver {
	public static final int LOW_SOLVE_RATE = 4_000;

	private ArdMultiBoxWaveRirSolver() {
	}

	public static List<SpatialRir> solveAll(ArdBoxPlan plan,
											AcousticSceneTruth scene,
											List<Vec3> sources,
											double lengthSeconds) {
		if (plan == null || scene == null || sources == null
			|| sources.isEmpty() || plan.boxCount() <= 1) {
			throw new IllegalArgumentException("multi-box plan required");
		}
		if (!ArdMultiBoxCudaSolver.available()) {
			throw new IllegalStateException("CUDA multi-box ARD unavailable");
		}
		Vec3 listener = scene.listener().eye();
		int listenerBox = boxAt(plan, listener);
		if (listenerBox < 0) {
			throw new IllegalStateException("listener outside box plan");
		}
		double fc = ArdWaveRirSolver.DEFAULT_FC_HZ;
		double t60 = scene.analysis().rt60Low();
		if (!Double.isFinite(t60) || t60 <= 0.0) {
			t60 = 0.5;
		}
		List<float[]> raw = new ArrayList<>(sources.size());
		double peak = 0.0;
		for (int sourceIndex = 0; sourceIndex < sources.size(); sourceIndex++) {
			Vec3 source = sources.get(sourceIndex);
			int sourceBox = boxAt(plan, source);
			if (sourceBox < 0) {
				throw new IllegalStateException("source outside box plan");
			}
			List<ArdBoxModel> models = new ArrayList<>(plan.boxCount());
			for (int i = 0; i < plan.boxCount(); i++) {
				ArdBoxPlan.Box box = plan.boxes().get(i);
				Vec3 localSource = i == sourceBox
					? local(plan, box, source) : null;
				Vec3 localListener = i == listenerBox
					? local(plan, box, listener) : null;
				models.add(ArdBoxModel.build(plan, box, localSource,
					localListener, fc, LOW_SOLVE_RATE, t60,
					ArdWaveRirSolver.PPW));
			}
			float[] ir = ArdMultiBoxCudaSolver.render(plan, models,
				sourceBox, listenerBox, fc, LOW_SOLVE_RATE, lengthSeconds);
			for (float value : ir) {
				peak = Math.max(peak, Math.abs(value));
			}
			raw.add(ir);
			CinemaLog.info(CinemaLog.AUDIO,
				"ARD multi-box source {}/{} solved ({} boxes)",
				sourceIndex + 1, sources.size(), plan.boxCount());
		}
		float scale = peak > 0.0
			? (float) (ArdWaveRirSolver.NATIVE_PEAK / peak) : 0.0f;
		List<SpatialRir> result = new ArrayList<>(sources.size());
		for (float[] source : raw) {
			for (int i = 0; i < source.length; i++) {
				source[i] *= scale;
			}
			float[] ir = resample(source, LOW_SOLVE_RATE,
				CinemaAudioEngine.SAMPLE_RATE);
			result.add(new SpatialRir(CinemaAudioEngine.SAMPLE_RATE, 1,
				new float[][]{ir}, 0.0, 0.0, scene.version(),
				scene.version(), "ard:multibox"));
		}
		return result;
	}

	private static Vec3 local(ArdBoxPlan plan, ArdBoxPlan.Box box,
							  Vec3 world) {
		return new Vec3((world.x - box.x0()) * plan.blockMeters(),
			(world.y - box.y0()) * plan.blockMeters(),
			(world.z - box.z0()) * plan.blockMeters());
	}

	private static int boxAt(ArdBoxPlan plan, Vec3 point) {
		return plan.boxAt((int) Math.floor(point.x),
			(int) Math.floor(point.y), (int) Math.floor(point.z));
	}

	static float[] resample(float[] input, int fromRate, int toRate) {
		if (fromRate == toRate) {
			return input.clone();
		}
		int outFrames = Math.max(1,
			(int) Math.round(input.length * (double) toRate / fromRate));
		float[] output = new float[outFrames];
		double step = fromRate / (double) toRate;
		for (int i = 0; i < outFrames; i++) {
			double position = i * step;
			int index = (int) Math.floor(position);
			double fraction = position - index;
			float a = index < input.length ? input[index] : 0.0f;
			float b = index + 1 < input.length ? input[index + 1] : a;
			output[i] = (float) (a + (b - a) * fraction);
		}
		return output;
	}

}
