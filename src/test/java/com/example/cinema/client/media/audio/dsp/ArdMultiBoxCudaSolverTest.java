package com.example.cinema.client.media.audio.dsp;

import com.example.cinema.client.media.audio.AcousticScale;
import com.example.cinema.client.media.audio.acoustics.truth.AcousticSceneTruth;
import com.example.cinema.client.media.audio.acoustics.truth.SyntheticSceneTruth;
import com.example.cinema.client.media.audio.rir.ArdBoxModel;
import com.example.cinema.client.media.audio.rir.ArdBoxPlan;
import com.example.cinema.client.media.audio.rir.ArdWaveRirSolver;
import com.example.cinema.client.media.audio.rir.RirOptions;
import com.example.cinema.client.media.audio.rir.RirRequest;
import com.example.cinema.client.media.audio.rir.SpatialRir;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ArdMultiBoxCudaSolverTest {
	private static final double PPW = 2.5;
	private static final int RATE = 4_000;
	private static final double FC = 343.0 / (PPW * 0.25);

	@Test
	void twoBoxSplitMatchesSingleBoxShape() {
		Assumptions.assumeTrue(ArdMultiBoxCudaSolver.available(),
			"CUDA multi-box ARD unavailable");
		AcousticScale.setMetersPerBlock(1.0);
		try {
			ArdBoxPlan plan = new ArdBoxPlan(0, 0, 0, 4, 1.0,
				List.of(
					new ArdBoxPlan.Box(0, 0, 0, 5, 2, 2, List.of()),
					new ArdBoxPlan.Box(6, 0, 0, 11, 2, 2, List.of())),
				List.of(new ArdBoxPlan.Interface(0, 1, ArdBoxPlan.Axis.X,
					0, 2, 0, 2)));
			ArdBoxModel left = ArdBoxModel.build(plan, plan.boxes().get(0),
				null, new Vec3(3.0, 1.5, 1.5), FC, RATE, 0.5, PPW);
			ArdBoxModel right = ArdBoxModel.build(plan, plan.boxes().get(1),
				new Vec3(3.0, 1.5, 1.5), null, FC, RATE, 0.5, PPW);
			float[] multi = ArdMultiBoxCudaSolver.render(plan,
				List.of(left, right), 1, 0, FC, RATE, 0.2);
			normalize(multi);

			AcousticSceneTruth scene = SyntheticSceneTruth.airBox(12, 3, 3,
				Vec3.ZERO, new Vec3(3.0, 1.5, 1.5), 1L, 0L);
			RirRequest request = new RirRequest(null, scene, FC, 0.2,
				RATE, 1L, 1L, new RirOptions(RirOptions.ENGINE_ARD, 0,
				false));
			SpatialRir single = new ArdWaveRirSolver(
				new Vec3(9.0, 1.5, 1.5)).solve(request);
			float[] reference = single.samples()[0];
			double corr = correlation(multi, reference);
			System.out.printf(java.util.Locale.ROOT,
				"[ard-mb] corr=%.3f multiPeak=%.3e singlePeak=%.3e%n",
				corr, peak(multi), peak(reference));
			assertTrue(corr > 0.5, "multi-box shape diverged: " + corr);
		} finally {
			AcousticScale.setMetersPerBlock(
				AcousticScale.DEFAULT_METERS_PER_BLOCK);
		}
	}

	@Test
	void ySplitTransmitsThroughVerticalInterface() {
		Assumptions.assumeTrue(ArdMultiBoxCudaSolver.available(),
			"CUDA multi-box ARD unavailable");
		AcousticScale.setMetersPerBlock(1.0);
		try {
			ArdBoxPlan plan = new ArdBoxPlan(0, 0, 0, 4, 1.0,
				List.of(
					new ArdBoxPlan.Box(0, 0, 0, 2, 2, 2, List.of()),
					new ArdBoxPlan.Box(0, 3, 0, 2, 5, 2, List.of())),
				List.of(new ArdBoxPlan.Interface(0, 1, ArdBoxPlan.Axis.Y,
					0, 2, 0, 2)));
			ArdBoxModel lower = ArdBoxModel.build(plan, plan.boxes().get(0),
				null, new Vec3(1.5, 1.5, 1.5), FC, RATE, 0.5, PPW);
			ArdBoxModel upper = ArdBoxModel.build(plan, plan.boxes().get(1),
				new Vec3(1.5, 1.5, 1.5), null, FC, RATE, 0.5, PPW);
			float[] ir = ArdMultiBoxCudaSolver.render(plan,
				List.of(lower, upper), 1, 0, FC, RATE, 0.2);

			double peak = peak(ir);
			System.out.printf(java.util.Locale.ROOT,
				"[ard-mb-y] peak=%.3e%n", peak);
			assertTrue(peak > 0.0, "vertical interface did not transmit");
		} finally {
			AcousticScale.setMetersPerBlock(
				AcousticScale.DEFAULT_METERS_PER_BLOCK);
		}
	}

	@Test
	void computesValidArdStepCountsAndRejectsBadRanges() {
		assertEquals(1, ArdMultiBoxCudaSolver.computeSteps(0.0, 48_000));
		assertEquals(1, ArdMultiBoxCudaSolver.computeSteps(1.0e-6, 1_000));
		assertEquals(10, ArdMultiBoxCudaSolver.computeSteps(0.01, 1_000));
		assertEquals(2, ArdMultiBoxCudaSolver.computeSteps(0.0016, 1_000));
		assertEquals(4_000_000,
			ArdMultiBoxCudaSolver.computeSteps(4_000.0, 1_000));
		assertThrows(IllegalArgumentException.class,
			() -> ArdMultiBoxCudaSolver.computeSteps(0.01, 0));
		assertThrows(IllegalArgumentException.class,
			() -> ArdMultiBoxCudaSolver.computeSteps(0.01, -1));
		for (double seconds : new double[]{-0.001, Double.NaN,
			Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY,
			Double.MAX_VALUE}) {
			assertThrows(IllegalArgumentException.class,
				() -> ArdMultiBoxCudaSolver.computeSteps(seconds, 48_000));
		}
		assertThrows(IllegalArgumentException.class,
			() -> ArdMultiBoxCudaSolver.computeSteps(4_001.0, 1_000));
	}

	@Test
	void rejectsPlanAboveSharedMemoryLimit() {
		AcousticScale.setMetersPerBlock(1.0);
		try {
			ArdBoxPlan plan = new ArdBoxPlan(0, 0, 0, 4, 1.0,
				List.of(
					new ArdBoxPlan.Box(0, 0, 0, 5, 2, 2, List.of()),
					new ArdBoxPlan.Box(6, 0, 0, 11, 2, 2, List.of())),
				List.of(new ArdBoxPlan.Interface(0, 1, ArdBoxPlan.Axis.X,
					0, 2, 0, 2)));
			ArdBoxModel left = ArdBoxModel.build(plan, plan.boxes().get(0),
				null, new Vec3(3.0, 1.5, 1.5), FC, RATE, 0.5, PPW);
			ArdBoxModel right = ArdBoxModel.build(plan, plan.boxes().get(1),
				new Vec3(3.0, 1.5, 1.5), null, FC, RATE, 0.5, PPW);

			assertThrows(IllegalArgumentException.class,
				() -> ArdMultiBoxCudaSolver.validateSharedMemory(plan,
					List.of(left, right), 1));
		} finally {
			AcousticScale.setMetersPerBlock(
				AcousticScale.DEFAULT_METERS_PER_BLOCK);
		}
	}

	private static double correlation(float[] a, float[] b) {
		int n = Math.min(a.length, b.length);
		double meanA = 0.0;
		double meanB = 0.0;
		for (int i = 0; i < n; i++) {
			meanA += a[i];
			meanB += b[i];
		}
		meanA /= n;
		meanB /= n;
		double ab = 0.0;
		double aa = 0.0;
		double bb = 0.0;
		for (int i = 0; i < n; i++) {
			double x = a[i] - meanA;
			double y = b[i] - meanB;
			ab += x * y;
			aa += x * x;
			bb += y * y;
		}
		return ab / Math.sqrt(Math.max(1.0e-30, aa * bb));
	}

	private static double peak(float[] values) {
		double peak = 0.0;
		for (float value : values) {
			peak = Math.max(peak, Math.abs(value));
		}
		return peak;
	}

	private static void normalize(float[] values) {
		double peak = peak(values);
		if (peak > 0.0) {
			for (int i = 0; i < values.length; i++) {
				values[i] /= (float) peak;
			}
		}
	}
}
