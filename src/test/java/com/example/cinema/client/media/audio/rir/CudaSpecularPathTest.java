package com.example.cinema.client.media.audio.rir;

import com.example.cinema.client.media.audio.dsp.CudaSpecularSolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;

class CudaSpecularPathTest {
	@AfterEach
	void clearProperty() {
		System.clearProperty(CudaSpecularSolver.ENABLED_PROPERTY);
	}

	@Test
	void gpuSpecularStaysOffByDefault() {
		System.clearProperty(CudaSpecularSolver.ENABLED_PROPERTY);
		assertFalse(CudaSpecularPath.available());
	}
}
