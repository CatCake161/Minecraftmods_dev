package com.example.cinema.client.media.audio.dsp;

import com.example.cinema.client.media.audio.acoustics.geometry.AcousticVoxelGrid;
import com.example.cinema.client.media.audio.acoustics.room.AcousticMaterial;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RtTraceFiniteGuardTest {
	@Test
	void poisonedReflectDoesNotEmitNonFiniteHits() {
		for (float poison : new float[]{Float.NaN,
			Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY}) {
			AcousticVoxelGrid grid = poisonedBox(poison);
			CudaRayTracer.Hit[] hits = CpuRayTraceReference.trace(grid,
				1.5f, 1.5f, 1.5f, 32, 2, 10.0f, 1.0f,
				List.of(new CudaRayTracer.Speaker(1.5f, 1.5f, 1.5f, 0, 1.0f)));
			assertEquals(64, hits.length);
			for (CudaRayTracer.Hit hit : hits) {
				assertNotNull(hit);
				assertFinite(hit.delaySeconds(), "delay");
				assertFinite(hit.dirX(), "dirX");
				assertFinite(hit.dirY(), "dirY");
				assertFinite(hit.dirZ(), "dirZ");
				assertFinite(hit.energy(), "energy");
				assertFinite(hit.gain(), "gain");
				assertFinite(hit.high(), "high");
				assertFinite(hit.hitX(), "hitX");
				assertFinite(hit.hitY(), "hitY");
				assertFinite(hit.hitZ(), "hitZ");
				assertFiniteArray(hit.channelGains(), "channelGains");
				assertFiniteArray(hit.channelDelays(), "channelDelays");
				assertFiniteArray(hit.bands(), "bands");
				assertFiniteArray(hit.speakerGains(), "speakerGains");
				assertFiniteArray(hit.speakerDelays(), "speakerDelays");
				assertEquals(0.0f, hit.energy(),
					"non-finite reflect must stop the path");
			}
		}
	}

	private static AcousticVoxelGrid poisonedBox(float reflectValue) {
		int cells = 27;
		byte[] solid = new byte[cells];
		float[] reflect = new float[cells];
		float[] scatter = new float[cells];
		float[] high = new float[cells];
		int[] materialId = new int[cells];
		for (int z = 0; z < 3; z++) {
			for (int y = 0; y < 3; y++) {
				for (int x = 0; x < 3; x++) {
					int index = (z * 3 + y) * 3 + x;
					boolean air = x == 1 && y == 1 && z == 1;
					solid[index] = (byte) (air ? 0 : 1);
					reflect[index] = air ? 0.0f : reflectValue;
					scatter[index] = 0.5f;
					high[index] = 0.5f;
					materialId[index] = air ? -1 : 0;
				}
			}
		}
		List<AcousticMaterial> materials = List.of(new AcousticMaterial(
			"wall", 0.5, 0.5, 0.5, 0.5, 0.5, 0.5));
		return AcousticVoxelGrid.of(solid, reflect, scatter, high,
			materialId, materials, 3, 3, 3, 0.0f, 0.0f, 0.0f);
	}

	private static void assertFinite(float value, String label) {
		assertTrue(Float.isFinite(value), label + " must be finite: " + value);
	}

	private static void assertFiniteArray(float[] values, String label) {
		if (values == null) {
			return;
		}
		for (float value : values) {
			assertFinite(value, label);
		}
	}
}
