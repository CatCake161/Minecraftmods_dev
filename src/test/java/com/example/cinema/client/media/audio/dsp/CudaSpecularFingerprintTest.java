package com.example.cinema.client.media.audio.dsp;

import com.example.cinema.client.media.audio.acoustics.room.AcousticMaterial;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CudaSpecularFingerprintTest {
	private static final CudaSpecularSolver.Plane PLANE =
		new CudaSpecularSolver.Plane(1.0f, 0.0f, 0.0f, 0.5f,
			0.0f, 1.0f, 0.0f, 1.0f, 0);
	private static final AcousticMaterial MATERIAL =
		new AcousticMaterial("wood", 0.1, 0.2, 0.3, 0.4, 0.5, 0.6);
	private static final CudaSpecularSolver.Speaker SPEAKER =
		new CudaSpecularSolver.Speaker(1.0f, 2.0f, 3.0f, 0, 0.8f);

	@Test
	void fingerprintIsDeterministicForEqualContent() {
		long first = fingerprint(List.of(PLANE), List.of(MATERIAL),
			List.of(SPEAKER));
		long second = fingerprint(
			List.of(new CudaSpecularSolver.Plane(1.0f, 0.0f, 0.0f, 0.5f,
				0.0f, 1.0f, 0.0f, 1.0f, 0)),
			List.of(new AcousticMaterial("wood", 0.1, 0.2, 0.3, 0.4, 0.5,
				0.6)),
			List.of(new CudaSpecularSolver.Speaker(1.0f, 2.0f, 3.0f, 0,
				0.8f)));
		assertEquals(first, second);
		assertEquals(first, fingerprint(List.of(PLANE), List.of(MATERIAL),
			List.of(SPEAKER)));
	}

	@Test
	void everyPlaneFieldChangesFingerprint() {
		long base = fingerprint(List.of(PLANE), List.of(MATERIAL),
			List.of(SPEAKER));
		assertPlaneChanged(base, new CudaSpecularSolver.Plane(2.0f, 0.0f,
			0.0f, 0.5f, 0.0f, 1.0f, 0.0f, 1.0f, 0), "nx");
		assertPlaneChanged(base, new CudaSpecularSolver.Plane(1.0f, 1.0f,
			0.0f, 0.5f, 0.0f, 1.0f, 0.0f, 1.0f, 0), "ny");
		assertPlaneChanged(base, new CudaSpecularSolver.Plane(1.0f, 0.0f,
			1.0f, 0.5f, 0.0f, 1.0f, 0.0f, 1.0f, 0), "nz");
		assertPlaneChanged(base, new CudaSpecularSolver.Plane(1.0f, 0.0f,
			0.0f, 0.6f, 0.0f, 1.0f, 0.0f, 1.0f, 0), "d");
		assertPlaneChanged(base, new CudaSpecularSolver.Plane(1.0f, 0.0f,
			0.0f, 0.5f, 0.1f, 1.0f, 0.0f, 1.0f, 0), "minU");
		assertPlaneChanged(base, new CudaSpecularSolver.Plane(1.0f, 0.0f,
			0.0f, 0.5f, 0.0f, 1.1f, 0.0f, 1.0f, 0), "maxU");
		assertPlaneChanged(base, new CudaSpecularSolver.Plane(1.0f, 0.0f,
			0.0f, 0.5f, 0.0f, 1.0f, 0.1f, 1.0f, 0), "minV");
		assertPlaneChanged(base, new CudaSpecularSolver.Plane(1.0f, 0.0f,
			0.0f, 0.5f, 0.0f, 1.0f, 0.0f, 1.1f, 0), "maxV");
		assertPlaneChanged(base, new CudaSpecularSolver.Plane(1.0f, 0.0f,
			0.0f, 0.5f, 0.0f, 1.0f, 0.0f, 1.0f, 1), "materialIndex");
	}

	@Test
	void materialNameCharactersAndAllSixCoefficientsMatter() {
		long base = fingerprint(List.of(PLANE), List.of(MATERIAL),
			List.of(SPEAKER));
		assertMaterialChanged(base, new AcousticMaterial("metal", 0.1, 0.2,
			0.3, 0.4, 0.5, 0.6), "name");
		long aa = fingerprint(List.of(PLANE),
			List.of(new AcousticMaterial("Aa", 0.1, 0.2, 0.3, 0.4, 0.5,
				0.6)), List.of(SPEAKER));
		long bb = fingerprint(List.of(PLANE),
			List.of(new AcousticMaterial("BB", 0.1, 0.2, 0.3, 0.4, 0.5,
				0.6)), List.of(SPEAKER));
		assertTrue(aa != bb,
			"String.hashCode collision must not collide the fingerprint");
		assertMaterialChanged(base, new AcousticMaterial("wood", 0.15, 0.2,
			0.3, 0.4, 0.5, 0.6), "low");
		assertMaterialChanged(base, new AcousticMaterial("wood", 0.1, 0.25,
			0.3, 0.4, 0.5, 0.6), "mid");
		assertMaterialChanged(base, new AcousticMaterial("wood", 0.1, 0.2,
			0.35, 0.4, 0.5, 0.6), "high");
		assertMaterialChanged(base, new AcousticMaterial("wood", 0.1, 0.2,
			0.3, 0.45, 0.5, 0.6), "scatteringLow");
		assertMaterialChanged(base, new AcousticMaterial("wood", 0.1, 0.2,
			0.3, 0.4, 0.55, 0.6), "scatteringMid");
		assertMaterialChanged(base, new AcousticMaterial("wood", 0.1, 0.2,
			0.3, 0.4, 0.5, 0.65), "scatteringHigh");
	}

	@Test
	void everySpeakerFieldAndListShapeChangesFingerprint() {
		long base = fingerprint(List.of(PLANE), List.of(MATERIAL),
			List.of(SPEAKER));
		assertSpeakerChanged(base, new CudaSpecularSolver.Speaker(1.1f, 2.0f,
			3.0f, 0, 0.8f), "x");
		assertSpeakerChanged(base, new CudaSpecularSolver.Speaker(1.0f, 2.1f,
			3.0f, 0, 0.8f), "y");
		assertSpeakerChanged(base, new CudaSpecularSolver.Speaker(1.0f, 2.0f,
			3.1f, 0, 0.8f), "z");
		assertSpeakerChanged(base, new CudaSpecularSolver.Speaker(1.0f, 2.0f,
			3.0f, 1, 0.8f), "channel");
		assertSpeakerChanged(base, new CudaSpecularSolver.Speaker(1.0f, 2.0f,
			3.0f, 0, 0.7f), "gain");
		long empty = fingerprint(List.of(PLANE), List.of(MATERIAL),
			List.of());
		assertTrue(base != empty);
		assertTrue(empty != fingerprint(null, List.of(MATERIAL), List.of()));
	}

	private static long fingerprint(List<CudaSpecularSolver.Plane> planes,
									List<AcousticMaterial> materials,
									List<CudaSpecularSolver.Speaker> speakers) {
		return CudaSpecularSolver.fingerprint(planes, materials, speakers);
	}

	private static void assertPlaneChanged(long base,
										   CudaSpecularSolver.Plane plane,
										   String label) {
		long changed = fingerprint(List.of(plane), List.of(MATERIAL),
			List.of(SPEAKER));
		assertTrue(base != changed, "plane " + label + " must change hash");
	}

	private static void assertMaterialChanged(long base,
											  AcousticMaterial material,
											  String label) {
		long changed = fingerprint(List.of(PLANE), List.of(material),
			List.of(SPEAKER));
		assertTrue(base != changed,
			"material " + label + " must change hash");
	}

	private static void assertSpeakerChanged(
		long base, CudaSpecularSolver.Speaker speaker, String label) {
		long changed = fingerprint(List.of(PLANE), List.of(MATERIAL),
			List.of(speaker));
		assertTrue(base != changed,
			"speaker " + label + " must change hash");
	}
}
