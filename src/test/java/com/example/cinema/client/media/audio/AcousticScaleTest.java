package com.example.cinema.client.media.audio;

import com.example.cinema.client.media.audio.acoustics.path.ReflectionDelayBudget;
import com.example.cinema.client.media.audio.acoustics.path.ReflectionDelayLimit;
import com.example.cinema.client.media.audio.acoustics.truth.AcousticSceneAnalysis;
import com.example.cinema.client.media.audio.acoustics.truth.SyntheticSceneTruth;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AcousticScaleTest {
	private static final double EPS = 1.0e-9;

	@Test
	void convertsLengthAreaAndVolume() {
		AcousticScale.setMetersPerBlock(0.5);
		try {
			assertEquals(1.0, AcousticScale.blocksToMeters(2.0), EPS);
			assertEquals(2.0, AcousticScale.metersToBlocks(1.0), EPS);
			assertEquals(3.0,
				AcousticScale.squareBlocksToSquareMeters(12.0), EPS);
			assertEquals(2.0,
				AcousticScale.cubicBlocksToCubicMeters(16.0), EPS);
		} finally {
			AcousticScale.setMetersPerBlock(
				AcousticScale.DEFAULT_METERS_PER_BLOCK);
		}
	}

	@Test
	void clampsToTheConfiguredRange() {
		try {
			AcousticScale.setMetersPerBlock(0.1);
			assertEquals(AcousticScale.MIN_METERS_PER_BLOCK,
				AcousticScale.metersPerBlock(), EPS);
			AcousticScale.setMetersPerBlock(3.0);
			assertEquals(AcousticScale.MAX_METERS_PER_BLOCK,
				AcousticScale.metersPerBlock(), EPS);
			AcousticScale.setMetersPerBlock(Double.NaN);
			assertEquals(AcousticScale.DEFAULT_METERS_PER_BLOCK,
				AcousticScale.metersPerBlock(), EPS);
		} finally {
			AcousticScale.setMetersPerBlock(
				AcousticScale.DEFAULT_METERS_PER_BLOCK);
		}
	}

	@Test
	void roomAndDelayBudgetUseMetres() {
		AcousticScale.setMetersPerBlock(1.0);
		AcousticSceneAnalysis analysis = SyntheticSceneTruth.airBox(5, 4, 3,
			Vec3.ZERO, new Vec3(2.5, 2.0, 1.5), 1L, 0L).analysis();
		double rt60Blocks = analysis.rt60Mid();
		double schroederBlocks = analysis.schroederHz();
		AcousticScale.setMetersPerBlock(0.5);
		try {
			assertEquals(2.5, analysis.widthMeters(), EPS);
			assertEquals(7.5, analysis.volumeMeters3(), EPS);
			assertEquals(analysis.surfaceArea() * 0.25,
				analysis.surfaceAreaMeters2(), EPS);
			assertEquals(rt60Blocks * 0.5, analysis.rt60MidMeters(), EPS);
			assertEquals(schroederBlocks * 2.0, analysis.schroederHz(),
				1.0e-6);

			ReflectionDelayLimit limit = ReflectionDelayBudget.forRoom(
				analysis, 2.0, 2.0);
			assertEquals(3.0 * analysis.diagonalMeters() / 343.0,
				limit.maxDelaySeconds(2), EPS);
		} finally {
			AcousticScale.setMetersPerBlock(
				AcousticScale.DEFAULT_METERS_PER_BLOCK);
		}
	}
}
