package com.example.cinema.client.media.audio.dsp;

import com.example.cinema.client.media.audio.acoustics.geometry.AcousticVoxelGrid;
import com.example.cinema.client.media.audio.acoustics.room.AcousticMaterial;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * "Golden room" validation for the CUDA late-field tracer.
 *
 * <p>The room and the ray set are synthetic but fixed, so the GPU output can be
 * diffed against {@link CpuRayTraceReference} sample by sample. Nothing here
 * depends on listening: a mismatch is a number, not an impression.
 *
 * <p>Every test is skipped when no NVIDIA driver / shared CUDA context / RT
 * module is available, so a GPU-less machine still gets a green build.
 */
class RayTraceGoldenRoomTest {
	private static final int CHANNELS = 6;

	private static final float LISTENER_X = 8.0f;
	private static final float LISTENER_Y = 4.0f;
	private static final float LISTENER_Z = 8.0f;
	private static final int RAYS = 1024;
	private static final int BOUNCES = 4;
	private static final float METERS_PER_BLOCK = 1.0f;
	private static final float MAX_DISTANCE_METERS = 40.0f;

	@Test
	void goldenRoomMatchesCpuReference() {
		Assumptions.assumeTrue(CudaRayTracer.available(), "CUDA unavailable");
		AcousticVoxelGrid grid = goldenRoom();
		List<CudaRayTracer.Speaker> speakers = goldenSpeakers();

		CudaRayTracer tracer = new CudaRayTracer();
		try {
			tracer.upload(grid);
			assertTrue(tracer.hasGrid(), "grid must be uploaded");

			CudaRayTracer.Hit[] gpu = tracer.trace(LISTENER_X, LISTENER_Y,
				LISTENER_Z, RAYS, BOUNCES, MAX_DISTANCE_METERS,
				METERS_PER_BLOCK, speakers);
			CudaRayTracer.Hit[] cpu = CpuRayTraceReference.trace(grid,
				LISTENER_X, LISTENER_Y, LISTENER_Z, RAYS, BOUNCES,
				MAX_DISTANCE_METERS, METERS_PER_BLOCK, speakers);

			assertEquals(RAYS * BOUNCES, gpu.length,
				"the tracer must return one record per (ray, bounce)");
			assertEquals(cpu.length, gpu.length,
				"CPU and GPU record counts must match");

			int gpuHitCount = 0;
			int cpuHitCount = 0;
			for (int i = 0; i < gpu.length; i++) {
				if (gpu[i].energy() > 0.0f) {
					gpuHitCount++;
				}
				if (cpu[i].energy() > 0.0f) {
					cpuHitCount++;
				}
			}
			assertEquals(cpuHitCount, gpuHitCount,
				"hit count must match the CPU reference");
			assertEquals(RAYS * BOUNCES, gpuHitCount,
				"a closed room must hit on every bounce");

			// Energy per order, the quantity the late bus actually consumes.
			double[] gpuOrder = new double[BOUNCES + 1];
			double[] cpuOrder = new double[BOUNCES + 1];
			for (int i = 0; i < gpu.length; i++) {
				gpuOrder[gpu[i].order()] += gpu[i].energy();
				cpuOrder[cpu[i].order()] += cpu[i].energy();
			}
			for (int order = 1; order <= BOUNCES; order++) {
				double relative = Math.abs(gpuOrder[order] - cpuOrder[order])
					/ Math.max(1.0e-9, cpuOrder[order]);
				System.out.printf(Locale.ROOT,
					"[golden] order=%d gpu=%.6e cpu=%.6e rel=%.6e%n",
					order, gpuOrder[order], cpuOrder[order], relative);
				assertTrue(relative < 0.05,
					"order " + order + " energy mismatch: gpu="
						+ gpuOrder[order] + " cpu=" + cpuOrder[order]
						+ " relative=" + relative);
			}

			int connected = 0;
			int cpuConnected = 0;
			int connectedOrder3 = 0;
			double maxDelayDelta = 0.0;
			double maxDirectionDelta = 0.0;
			double maxNormError = 0.0;
			double maxGainRelative = 0.0;
			double maxEnergyRelative = 0.0;
			double maxChannelDelayDelta = 0.0;
			double maxChannelGainRelative = 0.0;
			int channelPresenceMismatches = 0;
			for (int i = 0; i < gpu.length; i++) {
				CudaRayTracer.Hit g = gpu[i];
				CudaRayTracer.Hit c = cpu[i];
				boolean gpuHasHit = g.energy() > 0.0f;
				boolean cpuHasHit = c.energy() > 0.0f;
				assertEquals(cpuHasHit, gpuHasHit,
					"slot " + i + " hit presence differs");

				if (g.channel() >= 0) {
					assertTrue(g.gain() > 0.0f, "slot " + i + " gain");
					assertTrue(g.channel() < CHANNELS, "slot " + i + " channel");
					connected++;
				}
				if (c.channel() >= 0) {
					cpuConnected++;
				}
				if (g.order() >= 3 && g.channel() >= 0) {
					connectedOrder3++;
				}
				if (!gpuHasHit) {
					continue;
				}

				double delayDelta = Math.abs((double) g.delaySeconds()
					- c.delaySeconds());
				maxDelayDelta = Math.max(maxDelayDelta, delayDelta);
				assertTrue(delayDelta < 1.0e-3,
					"slot " + i + " delay delta " + delayDelta + " s");

				double length = Math.sqrt((double) g.dirX() * g.dirX()
					+ (double) g.dirY() * g.dirY()
					+ (double) g.dirZ() * g.dirZ());
				maxNormError = Math.max(maxNormError, Math.abs(length - 1.0));
				assertTrue(Math.abs(length - 1.0) < 1.0e-3,
					"slot " + i + " direction not normalized: " + length);

				double directionDelta = Math.max(
					Math.abs((double) g.dirX() - c.dirX()),
					Math.max(Math.abs((double) g.dirY() - c.dirY()),
						Math.abs((double) g.dirZ() - c.dirZ())));
				maxDirectionDelta = Math.max(maxDirectionDelta,
					directionDelta);
				assertTrue(directionDelta < 1.0e-3,
					"slot " + i + " direction delta " + directionDelta);

				double energyRelative = Math.abs((double) g.energy() - c.energy())
					/ Math.max(1.0e-12, c.energy());
				maxEnergyRelative = Math.max(maxEnergyRelative, energyRelative);
				assertTrue(energyRelative < 0.05,
					"slot " + i + " energy mismatch: gpu=" + g.energy()
						+ " cpu=" + c.energy() + " relative=" + energyRelative);

				// All six channels must survive the host round trip, each with
				// its own full-path delay (hit -> speaker included).
				for (int ch = 0; ch < CHANNELS; ch++) {
					float gpuGain = g.channelGain(ch);
					float cpuGain = c.channelGain(ch);
					boolean gpuHas = gpuGain > 1.0e-9f;
					boolean cpuHas = cpuGain > 1.0e-9f;
					if (gpuHas != cpuHas) {
						channelPresenceMismatches++;
					}
					assertEquals(cpuHas, gpuHas,
						"slot " + i + " channel " + ch + " presence differs");
					if (!gpuHas || !cpuHas) {
						continue;
					}
					double channelGainRelative = Math.abs(
						(double) gpuGain - cpuGain) / Math.max(1.0e-12, cpuGain);
					maxChannelGainRelative = Math.max(maxChannelGainRelative,
						channelGainRelative);
					assertTrue(channelGainRelative < 0.05,
						"slot " + i + " channel " + ch + " gain mismatch: gpu="
							+ gpuGain + " cpu=" + cpuGain + " relative="
							+ channelGainRelative);
					double channelDelayDelta = Math.abs(
						(double) g.channelDelay(ch) - c.channelDelay(ch));
					maxChannelDelayDelta = Math.max(maxChannelDelayDelta,
						channelDelayDelta);
					assertTrue(channelDelayDelta < 1.0e-3,
						"slot " + i + " channel " + ch + " delay delta "
							+ channelDelayDelta);
					assertTrue(g.channelDelay(ch) + 1.0e-6f
							>= g.delaySeconds(),
						"channel delay must include the last NEE segment");
				}
				// The per-speaker arrays are the identity/delay source for the
				// early field and the late-bin speaker vote.
				assertEquals(c.hasSpeakerData(), g.hasSpeakerData(),
					"slot " + i + " speaker data presence");
				assertEquals(speakers.size(), g.speakerGains().length,
					"slot " + i + " speaker count");
				double hitDelta = Math.max(
					Math.abs((double) g.hitX() - c.hitX()),
					Math.max(Math.abs((double) g.hitY() - c.hitY()),
						Math.abs((double) g.hitZ() - c.hitZ())));
				assertTrue(hitDelta < 1.0e-3,
					"slot " + i + " hit position delta " + hitDelta);
				for (int s = 0; s < speakers.size(); s++) {
					float gpuSpeakerGain = g.speakerGain(s);
					float cpuSpeakerGain = c.speakerGain(s);
					boolean gpuSpeakerHas = gpuSpeakerGain > 1.0e-9f;
					boolean cpuSpeakerHas = cpuSpeakerGain > 1.0e-9f;
					assertEquals(cpuSpeakerHas, gpuSpeakerHas,
						"slot " + i + " speaker " + s + " presence");
					if (!gpuSpeakerHas || !cpuSpeakerHas) {
						continue;
					}
					double speakerGainRelative = Math.abs(
						(double) gpuSpeakerGain - cpuSpeakerGain)
						/ Math.max(1.0e-12, cpuSpeakerGain);
					assertTrue(speakerGainRelative < 0.05,
						"slot " + i + " speaker " + s + " gain mismatch");
					double speakerDelayDelta = Math.abs(
						(double) g.speakerDelay(s) - c.speakerDelay(s));
					assertTrue(speakerDelayDelta < 1.0e-3,
						"slot " + i + " speaker " + s + " delay delta "
							+ speakerDelayDelta);
				}
			}

			assertEquals(cpuConnected, connected,
				"NEE-connected hit count must match the CPU reference");
			assertTrue(connected > 0,
				"next-event estimation must light up some speaker channels");
			assertTrue(connectedOrder3 > 0,
				"order >= 3 must feed the late field, got " + connectedOrder3);
			double ratio = connected / (double) gpuHitCount;
			assertTrue(ratio > 0.0 && ratio <= 1.0,
				"connected-hit ratio out of range: " + ratio);
			System.out.printf(Locale.ROOT,
				"[golden] hits=%d connected=%d order3=%d ratio=%.4f"
					+ " maxDelay=%.3e maxDir=%.3e maxNorm=%.3e"
					+ " maxGainRel=%.3e maxEnergyRel=%.3e"
					+ " maxChanDelay=%.3e maxChanGainRel=%.3e chanMismatch=%d%n",
				gpuHitCount, connected, connectedOrder3, ratio, maxDelayDelta,
				maxDirectionDelta, maxNormError, maxGainRelative,
				maxEnergyRelative, maxChannelDelayDelta,
				maxChannelGainRelative, channelPresenceMismatches);

			// Diagnostic breadcrumb: only printed when the test is verbose.
			assertTrue(maxDelayDelta < 1.0e-3
					&& maxDirectionDelta < 1.0e-3
					&& maxNormError < 1.0e-3
					&& maxGainRelative < 0.05
					&& maxEnergyRelative < 0.05
					&& maxChannelDelayDelta < 1.0e-3
					&& maxChannelGainRelative < 0.05,
				"aggregate deltas delay=" + maxDelayDelta
					+ " direction=" + maxDirectionDelta
					+ " norm=" + maxNormError
					+ " gain=" + maxGainRelative
					+ " energy=" + maxEnergyRelative
					+ " chanDelay=" + maxChannelDelayDelta
					+ " chanGain=" + maxChannelGainRelative);
		} finally {
			tracer.close();
		}
	}

	@Test
	void doorwayConnectsButSolidWallDoesNot() {
		Assumptions.assumeTrue(CudaRayTracer.available(), "CUDA unavailable");
		AcousticVoxelGrid grid = lRoomWithDoor();
		// Speaker 0 sits in the alcove behind the doorway, speaker 1 in a
		// sealed pocket that no ray can enter.
		List<CudaRayTracer.Speaker> speakers = List.of(
			new CudaRayTracer.Speaker(12.5f, 2.0f, 5.0f, 0, 1.0f),
			new CudaRayTracer.Speaker(5.0f, 3.0f, 14.0f, 1, 1.0f));

		CudaRayTracer tracer = new CudaRayTracer();
		try {
			tracer.upload(grid);
			assertTrue(tracer.hasGrid(), "grid must be uploaded");

			CudaRayTracer.Hit[] gpu = tracer.trace(5.0f, 3.0f, 5.0f,
				4096, 6, MAX_DISTANCE_METERS, METERS_PER_BLOCK, speakers);
			CudaRayTracer.Hit[] cpu = CpuRayTraceReference.trace(grid,
				5.0f, 3.0f, 5.0f, 4096, 6, MAX_DISTANCE_METERS,
				METERS_PER_BLOCK, speakers);

			int gpuDoor = countChannel(gpu, 0);
			int cpuDoor = countChannel(cpu, 0);
			int gpuWall = countChannel(gpu, 1);
			int cpuWall = countChannel(cpu, 1);

			assertEquals(cpuDoor, gpuDoor,
				"doorway connection count must match the CPU reference");
			assertEquals(cpuWall, gpuWall,
				"solid-wall connection count must match the CPU reference");
			assertTrue(gpuDoor > 0,
				"the doorway must produce at least one connected hit, got "
					+ gpuDoor);
			assertEquals(0, gpuWall,
				"the sealed wall must never connect, got " + gpuWall);
			System.out.printf(java.util.Locale.ROOT,
				"[l-room] gpuDoor=%d cpuDoor=%d gpuWall=%d cpuWall=%d%n",
				gpuDoor, cpuDoor, gpuWall, cpuWall);
		} finally {
			tracer.close();
		}
	}

	/**
	 * The same closed box moved into the real world: origin (100, 64, -200)
	 * and a non-unit world scale (0.75 m per block). This is the case the
	 * zero-origin golden room cannot see: a shadow ray that forgets to subtract
	 * the grid origin walks outside the voxel volume and reports "clear" for
	 * every wall.
	 */
	@Test
	void nonZeroOriginMatchesCpuReferenceAtNonUnitScale() {
		Assumptions.assumeTrue(CudaRayTracer.available(), "CUDA unavailable");
		float originX = 100.0f;
		float originY = 64.0f;
		float originZ = -200.0f;
		float metersPerBlock = 0.75f;
		AcousticVoxelGrid grid = goldenRoom(originX, originY, originZ);
		List<CudaRayTracer.Speaker> speakers = goldenSpeakers(originX, originY,
			originZ);
		float listenerX = LISTENER_X + originX;
		float listenerY = LISTENER_Y + originY;
		float listenerZ = LISTENER_Z + originZ;

		CudaRayTracer tracer = new CudaRayTracer();
		try {
			tracer.upload(grid);
			assertTrue(tracer.hasGrid(), "grid must be uploaded");

			CudaRayTracer.Hit[] gpu = tracer.trace(listenerX, listenerY,
				listenerZ, RAYS, BOUNCES, MAX_DISTANCE_METERS, metersPerBlock,
				speakers);
			CudaRayTracer.Hit[] cpu = CpuRayTraceReference.trace(grid,
				listenerX, listenerY, listenerZ, RAYS, BOUNCES,
				MAX_DISTANCE_METERS, metersPerBlock, speakers);

			assertEquals(RAYS * BOUNCES, gpu.length);
			int hits = 0;
			double maxDelayDelta = 0.0;
			double maxDirectionDelta = 0.0;
			double maxEnergyRelative = 0.0;
			double maxChannelDelayDelta = 0.0;
			double maxChannelGainRelative = 0.0;
			int connectedOrder3 = 0;
			for (int i = 0; i < gpu.length; i++) {
				CudaRayTracer.Hit g = gpu[i];
				CudaRayTracer.Hit c = cpu[i];
				assertEquals(c.energy() > 0.0f, g.energy() > 0.0f,
					"slot " + i + " hit presence differs");
				assertEquals(c.order(), g.order(), "slot " + i + " order");
				assertEquals(c.material(), g.material(),
					"slot " + i + " material");
				if (!(g.energy() > 0.0f)) {
					continue;
				}
				hits++;
				double delayDelta = Math.abs((double) g.delaySeconds()
					- c.delaySeconds());
				maxDelayDelta = Math.max(maxDelayDelta, delayDelta);
				assertTrue(delayDelta < 1.0e-4,
					"slot " + i + " delay delta " + delayDelta);

				double directionDelta = Math.max(
					Math.abs((double) g.dirX() - c.dirX()),
					Math.max(Math.abs((double) g.dirY() - c.dirY()),
						Math.abs((double) g.dirZ() - c.dirZ())));
				maxDirectionDelta = Math.max(maxDirectionDelta,
					directionDelta);
				assertTrue(directionDelta < 1.0e-4,
					"slot " + i + " direction delta " + directionDelta);

				double energyRelative = Math.abs((double) g.energy() - c.energy())
					/ Math.max(1.0e-12, c.energy());
				maxEnergyRelative = Math.max(maxEnergyRelative, energyRelative);
				assertTrue(energyRelative < 0.05,
					"slot " + i + " energy mismatch: gpu=" + g.energy()
						+ " cpu=" + c.energy() + " relative=" + energyRelative);
				assertEquals(c.high(), g.high(), 1.0e-5f,
					"slot " + i + " high-band average");

				for (int ch = 0; ch < CHANNELS; ch++) {
					float gpuGain = g.channelGain(ch);
					float cpuGain = c.channelGain(ch);
					boolean gpuHas = gpuGain > 1.0e-9f;
					assertEquals(cpuGain > 1.0e-9f, gpuHas,
						"slot " + i + " channel " + ch + " presence");
					if (!gpuHas) {
						continue;
					}
					if (g.order() >= 3) {
						connectedOrder3++;
					}
					double channelGainRelative = Math.abs(
						(double) gpuGain - cpuGain) / Math.max(1.0e-12, cpuGain);
					maxChannelGainRelative = Math.max(maxChannelGainRelative,
						channelGainRelative);
					assertTrue(channelGainRelative < 0.05,
						"slot " + i + " channel " + ch + " gain mismatch: gpu="
							+ gpuGain + " cpu=" + cpuGain + " relative="
							+ channelGainRelative);
					double channelDelayDelta = Math.abs(
						(double) g.channelDelay(ch) - c.channelDelay(ch));
					maxChannelDelayDelta = Math.max(maxChannelDelayDelta,
						channelDelayDelta);
					assertTrue(channelDelayDelta < 1.0e-4,
						"slot " + i + " channel " + ch + " delay delta "
							+ channelDelayDelta);
					// Full path = listener -> hit -> speaker, so it can never
					// be shorter than the listener -> hit leg.
					assertTrue(g.channelDelay(ch) + 1.0e-6f
							>= g.delaySeconds(),
						"channel delay must include the last NEE segment");
				}
				// The per-speaker arrays are the identity/delay source for the
				// early field and the late-bin speaker vote.
				assertEquals(c.hasSpeakerData(), g.hasSpeakerData(),
					"slot " + i + " speaker data presence");
				assertEquals(speakers.size(), g.speakerGains().length,
					"slot " + i + " speaker count");
				double hitDelta = Math.max(
					Math.abs((double) g.hitX() - c.hitX()),
					Math.max(Math.abs((double) g.hitY() - c.hitY()),
						Math.abs((double) g.hitZ() - c.hitZ())));
				assertTrue(hitDelta < 1.0e-3,
					"slot " + i + " hit position delta " + hitDelta);
				for (int s = 0; s < speakers.size(); s++) {
					float gpuSpeakerGain = g.speakerGain(s);
					float cpuSpeakerGain = c.speakerGain(s);
					boolean gpuSpeakerHas = gpuSpeakerGain > 1.0e-9f;
					boolean cpuSpeakerHas = cpuSpeakerGain > 1.0e-9f;
					assertEquals(cpuSpeakerHas, gpuSpeakerHas,
						"slot " + i + " speaker " + s + " presence");
					if (!gpuSpeakerHas || !cpuSpeakerHas) {
						continue;
					}
					double speakerGainRelative = Math.abs(
						(double) gpuSpeakerGain - cpuSpeakerGain)
						/ Math.max(1.0e-12, cpuSpeakerGain);
					assertTrue(speakerGainRelative < 0.05,
						"slot " + i + " speaker " + s + " gain mismatch");
					double speakerDelayDelta = Math.abs(
						(double) g.speakerDelay(s) - c.speakerDelay(s));
					assertTrue(speakerDelayDelta < 1.0e-3,
						"slot " + i + " speaker " + s + " delay delta "
							+ speakerDelayDelta);
				}
			}
			assertEquals(RAYS * BOUNCES, hits,
				"a closed room must hit on every bounce at any world origin");
			assertTrue(connectedOrder3 > 0,
				"order >= 3 must feed the late field at a non-zero origin");
			assertTrue(countChannelAny(gpu, 0) > 0,
				"channel 0 must receive energy in the moved room");
			System.out.printf(Locale.ROOT,
				"[origin] origin=(%.1f,%.1f,%.1f) mpb=%.2f hits=%d"
					+ " order3ch=%d maxDelay=%.3e maxDir=%.3e"
					+ " maxEnergyRel=%.3e maxChanDelay=%.3e"
					+ " maxChanGainRel=%.3e%n",
				originX, originY, originZ, metersPerBlock, hits,
				connectedOrder3, maxDelayDelta, maxDirectionDelta,
				maxEnergyRelative, maxChannelDelayDelta,
				maxChannelGainRelative);
		} finally {
			tracer.close();
		}
	}

	/**
	 * The same L-room with a doorway, moved to a non-zero origin. The sealed
	 * pocket must stay dark: this is the physical counterpart of the CPU diff,
	 * because a shadow ray that ignores the grid origin would light it up on
	 * both the GPU and the reference.
	 */
	@Test
	void doorwayStillBlocksAtNonZeroOrigin() {
		Assumptions.assumeTrue(CudaRayTracer.available(), "CUDA unavailable");
		float originX = 100.0f;
		float originY = 64.0f;
		float originZ = -200.0f;
		AcousticVoxelGrid grid = lRoomWithDoor(originX, originY, originZ);
		List<CudaRayTracer.Speaker> speakers = List.of(
			new CudaRayTracer.Speaker(12.5f + originX, 2.0f + originY,
				5.0f + originZ, 0, 1.0f),
			new CudaRayTracer.Speaker(5.0f + originX, 3.0f + originY,
				14.0f + originZ, 1, 1.0f));

		CudaRayTracer tracer = new CudaRayTracer();
		try {
			tracer.upload(grid);
			assertTrue(tracer.hasGrid(), "grid must be uploaded");
			float listenerX = 5.0f + originX;
			float listenerY = 3.0f + originY;
			float listenerZ = 5.0f + originZ;
			float metersPerBlock = 0.75f;
			CudaRayTracer.Hit[] gpu = tracer.trace(listenerX, listenerY,
				listenerZ, 2048, 6, MAX_DISTANCE_METERS, metersPerBlock,
				speakers);
			CudaRayTracer.Hit[] cpu = CpuRayTraceReference.trace(grid,
				listenerX, listenerY, listenerZ, 2048, 6,
				MAX_DISTANCE_METERS, metersPerBlock, speakers);

			int gpuDoor = countChannelAny(gpu, 0);
			int gpuWall = countChannelAny(gpu, 1);
			assertEquals(countChannelAny(cpu, 0), gpuDoor,
				"doorway connection count must match the CPU reference");
			assertEquals(countChannelAny(cpu, 1), gpuWall,
				"sealed-wall connection count must match the CPU reference");
			assertTrue(gpuDoor > 0,
				"the doorway must connect at a non-zero origin, got "
					+ gpuDoor);
			assertEquals(0, gpuWall,
				"the sealed pocket must never connect at a non-zero origin,"
					+ " got " + gpuWall);
			System.out.printf(Locale.ROOT,
				"[origin-l-room] cornerDoor=%d cornerWall=%d%n", gpuDoor,
				gpuWall);
		} finally {
			tracer.close();
		}
	}

	/**
	 * Ray-count independence: the kernel scales every NEE amplitude by
	 * {@code 1/sqrt(rays)}, and the bins add {@code gain^2}, so the pass energy
	 * of a 512-ray pass and a 4096-ray pass must agree within sampling noise.
	 * Before the normalization this ratio grew linearly with the ray count.
	 */
	@Test
	void rayCountDoesNotChangeTheBinnedEnergy() {
		Assumptions.assumeTrue(CudaRayTracer.available(), "CUDA unavailable");
		AcousticVoxelGrid grid = goldenRoom();
		List<CudaRayTracer.Speaker> speakers = goldenSpeakers();
		CudaRayTracer tracer = new CudaRayTracer();
		try {
			tracer.upload(grid);
			assertTrue(tracer.hasGrid(), "grid must be uploaded");
			double low = passEnergy(tracer, speakers, 512);
			double high = passEnergy(tracer, speakers, 4096);
			assertTrue(low > 0.0 && high > 0.0,
				"both ray budgets must light the late field");
			double relative = Math.abs(high - low) / Math.max(low, high);
			// Without the 1/rays normalization the two totals differ by 8x
			// (4096/512); with it they must land in the same order.
			double unnormalizedRatio = (high * 4096.0) / (low * 512.0);
			System.out.printf(Locale.ROOT,
				"[rays] 512=%.6e 4096=%.6e relative=%.4f"
					+ " rawEnergyRatio(no norm)=%.2f%n",
				low, high, relative, unnormalizedRatio);
			assertTrue(relative < 0.20,
				"512 vs 4096 ray energy must agree within 20%: 512=" + low
					+ " 4096=" + high + " relative=" + relative);
		} finally {
			tracer.close();
		}
	}

	/** One pass at the given ray budget, folded into fresh bins. */
	private static double passEnergy(CudaRayTracer tracer,
									 List<CudaRayTracer.Speaker> speakers,
									 int rays) {
		CudaRayTracer.Hit[] hits = tracer.trace(LISTENER_X, LISTENER_Y,
			LISTENER_Z, rays, BOUNCES, MAX_DISTANCE_METERS,
			METERS_PER_BLOCK, speakers);
		RtLateFieldBins bins = new RtLateFieldBins();
		fold(bins, hits);
		bins.finishPass();
		return bins.meanEnergy();
	}

	/**
	 * The per-pass ray-set phase must stay bit-comparable with the CPU oracle,
	 * and it must actually change the traced directions.
	 */
	@Test
	void perPassOffsetMatchesCpuAndChangesTheRaySet() {
		Assumptions.assumeTrue(CudaRayTracer.available(), "CUDA unavailable");
		AcousticVoxelGrid grid = goldenRoom();
		List<CudaRayTracer.Speaker> speakers = goldenSpeakers();
		float offset = 0.371f;
		CudaRayTracer tracer = new CudaRayTracer();
		try {
			tracer.upload(grid);
			assertTrue(tracer.hasGrid(), "grid must be uploaded");
			CudaRayTracer.Hit[] gpu = tracer.trace(LISTENER_X, LISTENER_Y,
				LISTENER_Z, RAYS, BOUNCES, MAX_DISTANCE_METERS,
				METERS_PER_BLOCK, speakers, offset);
			CudaRayTracer.Hit[] cpu = CpuRayTraceReference.trace(grid,
				LISTENER_X, LISTENER_Y, LISTENER_Z, RAYS, BOUNCES,
				MAX_DISTANCE_METERS, METERS_PER_BLOCK, speakers, offset);
			CudaRayTracer.Hit[] base = tracer.trace(LISTENER_X, LISTENER_Y,
				LISTENER_Z, RAYS, BOUNCES, MAX_DISTANCE_METERS,
				METERS_PER_BLOCK, speakers);
			assertEquals(RAYS * BOUNCES, gpu.length);

			int changed = 0;
			double maxDelayDelta = 0.0;
			double maxDirectionDelta = 0.0;
			for (int i = 0; i < gpu.length; i++) {
				maxDelayDelta = Math.max(maxDelayDelta,
					Math.abs((double) gpu[i].delaySeconds()
						- cpu[i].delaySeconds()));
				maxDirectionDelta = Math.max(maxDirectionDelta,
					Math.max(Math.abs((double) gpu[i].dirX()
							- cpu[i].dirX()),
						Math.max(Math.abs((double) gpu[i].dirY()
								- cpu[i].dirY()),
							Math.abs((double) gpu[i].dirZ()
								- cpu[i].dirZ()))));
				double directionShift = Math.max(
					Math.abs((double) base[i].dirX() - gpu[i].dirX()),
					Math.max(Math.abs((double) base[i].dirY() - gpu[i].dirY()),
						Math.abs((double) base[i].dirZ() - gpu[i].dirZ())));
				if (directionShift > 1.0e-3) {
					changed++;
				}
			}
			assertTrue(maxDelayDelta < 1.0e-3,
				"offset ray set diverged from the CPU oracle: " + maxDelayDelta);
			assertTrue(maxDirectionDelta < 1.0e-3,
				"offset directions diverged: " + maxDirectionDelta);
			assertTrue(changed > RAYS * BOUNCES / 2,
				"a nonzero offset must rotate most rays, changed=" + changed);
			System.out.printf(Locale.ROOT,
				"[offset] changed=%d/%d maxDelay=%.3e maxDir=%.3e%n",
				changed, gpu.length, maxDelayDelta, maxDirectionDelta);
		} finally {
			tracer.close();
		}
	}

	/**
	 * The point of the whole change: a 4-pass binned accumulation must track
	 * the 8-pass ground truth closer than a single pass, while its total
	 * energy stays the unbiased pass average (not a sum).
	 */
	@Test
	void fourPassAccumulationBeatsSinglePass() {
		AcousticVoxelGrid grid = goldenRoom();
		int rays = 1024;
		int passes = 8;
		int trials = 2;
		CudaRayTracer tracer = null;
		if (CudaRayTracer.available()) {
			tracer = new CudaRayTracer();
			tracer.upload(grid);
			assertTrue(tracer.hasGrid(), "grid must be uploaded");
		}
		try {
			double singleError = 0.0;
			double fourError = 0.0;
			double singleEnergyError = 0.0;
			double fourEnergyError = 0.0;
			double truthEnergy = 0.0;
			for (int trial = 0; trial < trials; trial++) {
				double[][] perPass = new double[passes][];
				double[] totals = new double[passes];
				RtLateFieldBins fourBins = new RtLateFieldBins();
				for (int k = 0; k < passes; k++) {
					int serial = trial * passes + k + 1;
					float offset = (float) ((serial
						* 0.6180339887498949) % 1.0);
					CudaRayTracer.Hit[] hits = rayTrace(grid, tracer, rays,
						offset);
					RtLateFieldBins passBins = new RtLateFieldBins();
					fold(passBins, hits);
					passBins.finishPass();
					perPass[k] = binEnergies(passBins);
					totals[k] = passBins.meanEnergy();
					if (k < 4) {
						fold(fourBins, hits);
						fourBins.finishPass();
					}
				}
				assertEquals(4, fourBins.passes());
				double truthTotal = 0.0;
				for (int k = 0; k < passes; k++) {
					truthTotal += totals[k] / passes;
				}
				double fourTotal = 0.0;
				for (int k = 0; k < 4; k++) {
					fourTotal += totals[k] / 4;
				}
				// Unbiased normalization: the 4-pass merge is exactly the mean
				// of the four per-pass energies, and its tap powers match.
				assertEquals(fourTotal, fourBins.meanEnergy(),
					1.0e-6 * Math.max(1.0e-12, fourTotal));
				double tapPower = 0.0;
				for (RtLateFieldBins.BinTap tap : fourBins.taps(0.0)) {
					tapPower += tap.gain() * tap.gain();
				}
				assertEquals(fourBins.meanEnergy(), tapPower,
					1.0e-6 * Math.max(1.0e-12, fourBins.meanEnergy()));
				assertTrue(truthTotal > 0.0,
					"the golden room must feed the order >= 3 bins");

				double[] truth = new double[RtLateFieldBins.BIN_COUNT];
				for (int k = 0; k < passes; k++) {
					for (int i = 0; i < truth.length; i++) {
						truth[i] += perPass[k][i] / passes;
					}
				}
				double[] four = new double[RtLateFieldBins.BIN_COUNT];
				for (int k = 0; k < 4; k++) {
					for (int i = 0; i < four.length; i++) {
						four[i] += perPass[k][i] / 4;
					}
				}
				singleError += relativeError(perPass[0], truth);
				fourError += relativeError(four, truth);
				singleEnergyError += Math.abs(totals[0] - truthTotal)
					/ truthTotal;
				fourEnergyError += Math.abs(fourTotal - truthTotal)
					/ truthTotal;
				truthEnergy += truthTotal;
			}
			System.out.printf(Locale.ROOT,
				"[bins] passes=1 relL2=%.4f energyErr=%.4f | "
					+ "passes=4 relL2=%.4f energyErr=%.4f | groundTruth=8"
					+ " passes meanEnergy=%.6e%n",
				singleError / trials, singleEnergyError / trials,
				fourError / trials, fourEnergyError / trials,
				truthEnergy / trials);
			assertTrue(singleError > 0.05,
				"single pass must be visibly noisy: " + singleError);
			assertTrue(fourError < singleError * 0.85,
				"4-pass bin variance must beat 1 pass: 4=" + fourError
					+ " 1=" + singleError);
			assertTrue(fourEnergyError <= singleEnergyError * 1.05 + 1.0e-9,
				"4-pass total energy must not drift: 4=" + fourEnergyError
					+ " 1=" + singleEnergyError);
		} finally {
			if (tracer != null) {
				tracer.close();
			}
		}
	}

	/**
	 * R4d: the GPU EDR must be the exact atomic sum of the per-hit channel
	 * band power, so the host can use it without re-folding every record.
	 */
	@Test
	void gpuEdrMatchesTheHostReduction() {
		Assumptions.assumeTrue(CudaRayTracer.available(), "CUDA unavailable");
		AcousticVoxelGrid grid = goldenRoom();
		List<CudaRayTracer.Speaker> speakers = goldenSpeakers();
		CudaRayTracer tracer = new CudaRayTracer();
		try {
			tracer.upload(grid);
			assertTrue(tracer.hasGrid(), "grid must be uploaded");
			CudaRayTracer.TraceResult trace = tracer.traceWithEdr(
				LISTENER_X, LISTENER_Y, LISTENER_Z, RAYS, BOUNCES,
				MAX_DISTANCE_METERS, METERS_PER_BLOCK, speakers, 0.0f,
				CudaRayTracer.DEFAULT_MIN_ORDER,
				CudaRayTracer.NORM_FOUR_PI_OVER_RAYS, null);
			assertEquals(CudaRayTracer.EDR_VALUES, trace.edr().length);

			float[] expected = new float[CudaRayTracer.EDR_VALUES];
			int bins = CudaRayTracer.EDR_TIME_BINS;
			int bands = HighFrequencyBands.COUNT;
			int connected = 0;
			for (CudaRayTracer.Hit hit : trace.hits()) {
				if (hit.energy() <= 0.0f || hit.bands() == null) {
					continue;
				}
				for (int channel = 0; channel < 6; channel++) {
					float gain = hit.channelGain(channel);
					if (!(gain > 0.0f)) {
						continue;
					}
					int bin = (int) (hit.channelDelay(channel)
						/ CudaRayTracer.EDR_BIN_SECONDS);
					if (bin < 0 || bin >= bins) {
						continue;
					}
					connected++;
					int base = (channel * bins + bin) * bands;
					for (int band = 0; band < bands; band++) {
						float value = hit.bands()[band];
						expected[base + band] += gain * gain * value * value;
					}
				}
			}
			assertTrue(connected > 0, "the room must feed the EDR");
			double peak = 0.0;
			double maxDelta = 0.0;
			int gpuNan = 0;
			int expectedNan = 0;
			for (int i = 0; i < expected.length; i++) {
				if (Float.isNaN(trace.edr()[i])) {
					gpuNan++;
				}
				if (Float.isNaN(expected[i])) {
					expectedNan++;
				}
				peak = Math.max(peak, expected[i]);
				maxDelta = Math.max(maxDelta,
					Math.abs((double) trace.edr()[i] - expected[i]));
			}
			assertTrue(peak > 0.0, "EDR must contain energy");
			double gpuPeak = 0.0;
			int gpuPeakIndex = -1;
			for (int i = 0; i < trace.edr().length; i++) {
				double value = Math.abs(trace.edr()[i]);
				if (value > gpuPeak) {
					gpuPeak = value;
					gpuPeakIndex = i;
				}
			}
			assertTrue(maxDelta / peak < 1.0e-4,
				"EDR mismatch: peak=" + peak + " delta=" + maxDelta
					+ " gpuNaN=" + gpuNan + " expectedNaN=" + expectedNan
					+ " gpuPeak=" + gpuPeak + " at " + gpuPeakIndex
					+ " expectedThere=" + (gpuPeakIndex >= 0
						? expected[gpuPeakIndex] : 0.0f));
			System.out.printf(Locale.ROOT,
				"[edr] connected=%d entries=%d peak=%.6e maxDelta=%.3e%n",
				connected, expected.length, peak, maxDelta);
		} finally {
			tracer.close();
		}
	}

	/**
	 * R4c2: the kernel must accumulate the six-band transmission along every
	 * path exactly like the CPU oracle, and air absorption must tilt the late
	 * field down at 20 kHz relative to 1 kHz.
	 */
	@Test
	void sixBandTiltMatchesCpuReference() {
		Assumptions.assumeTrue(CudaRayTracer.available(), "CUDA unavailable");
		AcousticVoxelGrid grid = goldenRoom();
		List<CudaRayTracer.Speaker> speakers = goldenSpeakers();
		float[] airAlpha = HighFrequencyBands.airAttenuationNepersPerMeter(
			20.0, 50.0, 101.325);
		CudaRayTracer tracer = new CudaRayTracer();
		try {
			tracer.upload(grid);
			assertTrue(tracer.hasGrid(), "grid must be uploaded");
			CudaRayTracer.Hit[] gpu = tracer.trace(LISTENER_X, LISTENER_Y,
				LISTENER_Z, RAYS, BOUNCES, MAX_DISTANCE_METERS,
				METERS_PER_BLOCK, speakers, 0.0f,
				CudaRayTracer.DEFAULT_MIN_ORDER,
				CudaRayTracer.NORM_FOUR_PI_OVER_RAYS, airAlpha);
			CudaRayTracer.Hit[] cpu = CpuRayTraceReference.trace(grid,
				LISTENER_X, LISTENER_Y, LISTENER_Z, RAYS, BOUNCES,
				MAX_DISTANCE_METERS, METERS_PER_BLOCK, speakers, 0.0f,
				CudaRayTracer.DEFAULT_MIN_ORDER, airAlpha);

			double maxBandDelta = 0.0;
			int banded = 0;
			double lowSum = 0.0;
			double highSum = 0.0;
			int lateHits = 0;
			for (int i = 0; i < gpu.length; i++) {
				CudaRayTracer.Hit g = gpu[i];
				CudaRayTracer.Hit c = cpu[i];
				if (!(g.energy() > 0.0f)) {
					assertTrue(c.bands() == null || c.energy() <= 0.0f,
						"slot " + i + " bands on a miss");
					continue;
				}
				assertTrue(g.bands() != null, "slot " + i + " missing bands");
				assertEquals(HighFrequencyBands.COUNT, g.bands().length);
				banded++;
				for (int band = 0; band < HighFrequencyBands.COUNT; band++) {
					double delta = Math.abs((double) g.bands()[band]
						- c.bands()[band]);
					maxBandDelta = Math.max(maxBandDelta, delta);
					assertTrue(delta < 0.02,
						"slot " + i + " band " + band + " delta " + delta);
				}
				if (g.order() >= CudaRayTracer.DEFAULT_MIN_ORDER) {
					lowSum += g.bands()[0];
					highSum += g.bands()[5];
					lateHits++;
				}
			}
			assertTrue(banded > 0, "the golden room must produce banded hits");
			assertTrue(lateHits > 0, "the late field must produce banded hits");
			double low = lowSum / lateHits;
			double high = highSum / lateHits;
			System.out.printf(Locale.ROOT,
				"[bands] hits=%d late=%d maxDelta=%.3e mean1k=%.4f"
					+ " mean20k=%.4f%n",
				banded, lateHits, maxBandDelta, low, high);
			assertTrue(low > 0.5 && low < 2.0,
				"1 kHz is the mid reference band, got " + low);
			assertTrue(high < low,
				"20 kHz must lose more to air and materials: 1k=" + low
					+ " 20k=" + high);
		} finally {
			tracer.close();
		}
	}

	private static CudaRayTracer.Hit[] rayTrace(AcousticVoxelGrid grid,
												CudaRayTracer tracer,
												int rays, float offset) {
		List<CudaRayTracer.Speaker> speakers = goldenSpeakers();
		if (tracer == null) {
			return CpuRayTraceReference.trace(grid, LISTENER_X, LISTENER_Y,
				LISTENER_Z, rays, BOUNCES, MAX_DISTANCE_METERS,
				METERS_PER_BLOCK, speakers, offset);
		}
		return tracer.trace(LISTENER_X, LISTENER_Y, LISTENER_Z, rays, BOUNCES,
			MAX_DISTANCE_METERS, METERS_PER_BLOCK, speakers, offset);
	}

	/** Folds the order >= 3 connected hits the way the playback host does. */
	private static void fold(RtLateFieldBins bins, CudaRayTracer.Hit[] hits) {
		for (CudaRayTracer.Hit hit : hits) {
			if (hit.order() < 3) {
				continue;
			}
			for (int channel = 0; channel < RtLateFieldBins.CHANNELS;
				 channel++) {
				float gain = hit.channelGain(channel);
				if (!(gain > 1.0e-9f)) {
					continue;
				}
				bins.add(channel, hit.channelDelay(channel), hit.dirX(),
					hit.dirY(), hit.dirZ(), gain, hit.high(), hit.order(),
					hit.material());
			}
		}
	}

	/** Pass-averaged energy of every flat bin index. */
	private static double[] binEnergies(RtLateFieldBins bins) {
		double[] values = new double[RtLateFieldBins.BIN_COUNT];
		for (int channel = 0; channel < RtLateFieldBins.CHANNELS; channel++) {
			for (int delayBin = 0;
				 delayBin < RtLateFieldBins.DELAY_BINS; delayBin++) {
				for (int dirBin = 0; dirBin < RtLateFieldBins.DIR_BINS;
					 dirBin++) {
					values[RtLateFieldBins.index(channel, delayBin, dirBin)] =
						bins.meanBinEnergy(channel, delayBin, dirBin);
				}
			}
		}
		return values;
	}

	private static double relativeError(double[] estimate, double[] truth) {
		double error = 0.0;
		double norm = 0.0;
		for (int i = 0; i < truth.length; i++) {
			double delta = estimate[i] - truth[i];
			error += delta * delta;
			norm += truth[i] * truth[i];
		}
		return Math.sqrt(error / Math.max(1.0e-30, norm));
	}

	private static List<CudaRayTracer.Speaker> goldenSpeakers() {
		return goldenSpeakers(0.0f, 0.0f, 0.0f);
	}

	private static List<CudaRayTracer.Speaker> goldenSpeakers(
		float originX, float originY, float originZ) {
		return List.of(
			new CudaRayTracer.Speaker(3.0f + originX, 3.0f + originY,
				3.0f + originZ, 0, 1.0f),
			new CudaRayTracer.Speaker(8.0f + originX, 3.0f + originY,
				3.0f + originZ, 1, 1.0f),
			new CudaRayTracer.Speaker(13.0f + originX, 3.0f + originY,
				3.0f + originZ, 2, 1.0f));
	}

	private static int countChannel(CudaRayTracer.Hit[] hits, int channel) {
		int count = 0;
		for (CudaRayTracer.Hit hit : hits) {
			if (hit.channel() == channel) {
				count++;
			}
		}
		return count;
	}

	/** Counts hits that fed a channel, regardless of which channel won. */
	private static int countChannelAny(CudaRayTracer.Hit[] hits, int channel) {
		int count = 0;
		for (CudaRayTracer.Hit hit : hits) {
			if (hit.channelGain(channel) > 1.0e-9f) {
				count++;
			}
		}
		return count;
	}

	private static AcousticVoxelGrid goldenRoom() {
		return goldenRoom(0.0f, 0.0f, 0.0f);
	}

	/**
	 * 16 x 8 x 16 closed box: four hard side walls plus a hard ceiling, and a
	 * carpeted floor. Listener and speakers are placed at realistic ear
	 * height, so the ray set is not axis-aligned. {@code origin} moves the
	 * whole room in world space without changing a single local coordinate.
	 */
	private static AcousticVoxelGrid goldenRoom(float originX, float originY,
												float originZ) {
		int sx = 16;
		int sy = 8;
		int sz = 16;
		int cells = sx * sy * sz;
		byte[] solid = new byte[cells];
		float[] reflect = new float[cells];
		float[] scatter = new float[cells];
		float[] high = new float[cells];
		int[] materialId = new int[cells];
		Arrays.fill(materialId, -1);
		List<AcousticMaterial> materials = List.of(
			new AcousticMaterial("hard-wall", 0.1, 0.1, 0.1, 0.3),
			new AcousticMaterial("carpet", 0.4, 0.4, 0.4, 0.8));
		for (int y = 0; y < sy; y++) {
			for (int z = 0; z < sz; z++) {
				for (int x = 0; x < sx; x++) {
					boolean sideWall = x == 0 || x == sx - 1
						|| z == 0 || z == sz - 1;
					boolean floor = y == 0;
					boolean ceiling = y == sy - 1;
					if (!sideWall && !floor && !ceiling) {
						continue;
					}
					int index = (z * sy + y) * sx + x;
					solid[index] = 1;
					if (floor) {
						reflect[index] = 0.6f;
						scatter[index] = 0.8f;
						high[index] = 0.7f;
						materialId[index] = 1;
					} else {
						reflect[index] = 0.9f;
						scatter[index] = 0.3f;
						high[index] = 0.2f;
						materialId[index] = 0;
					}
				}
			}
		}
		return AcousticVoxelGrid.of(solid, reflect, scatter, high, materialId,
			materials, sx, sy, sz, originX, originY, originZ);
	}

	/**
	 * L-shaped layout: a main room, a three-block doorway and an alcove, plus
	 * a sealed pocket that no ray can reach. Everything starts solid, then the
	 * air volumes are carved out, so the walls are guaranteed closed.
	 */
	private static AcousticVoxelGrid lRoomWithDoor() {
		return lRoomWithDoor(0.0f, 0.0f, 0.0f);
	}

	private static AcousticVoxelGrid lRoomWithDoor(float originX,
												   float originY,
												   float originZ) {
		int sx = 20;
		int sy = 10;
		int sz = 20;
		int cells = sx * sy * sz;
		byte[] solid = new byte[cells];
		Arrays.fill(solid, (byte) 1);
		carve(solid, sx, sy, sz, 1, 1, 1, 9, 5, 9);
		carve(solid, sx, sy, sz, 10, 1, 4, 10, 3, 6);
		carve(solid, sx, sy, sz, 11, 1, 3, 14, 3, 7);
		carve(solid, sx, sy, sz, 1, 1, 12, 9, 5, 16);

		float[] reflect = new float[cells];
		float[] scatter = new float[cells];
		float[] high = new float[cells];
		int[] materialId = new int[cells];
		Arrays.fill(materialId, -1);
		for (int i = 0; i < cells; i++) {
			if (solid[i] != 0) {
				reflect[i] = 0.9f;
				scatter[i] = 0.3f;
				high[i] = 0.2f;
				materialId[i] = 0;
			}
		}
		List<AcousticMaterial> materials = List.of(
			new AcousticMaterial("hard-wall", 0.1, 0.1, 0.1, 0.3));
		return AcousticVoxelGrid.of(solid, reflect, scatter, high, materialId,
			materials, sx, sy, sz, originX, originY, originZ);
	}

	/** Sets cells in the inclusive box to air. */
	private static void carve(byte[] solid, int sx, int sy, int sz,
							  int x0, int y0, int z0,
							  int x1, int y1, int z1) {
		for (int y = y0; y <= y1; y++) {
			for (int z = z0; z <= z1; z++) {
				for (int x = x0; x <= x1; x++) {
					solid[(z * sy + y) * sx + x] = 0;
				}
			}
		}
	}
}
