package com.example.cinema.client.media.audio.rir;

import com.example.cinema.client.media.audio.acousticfir.MaterialReflectionFilter;
import com.example.cinema.client.media.audio.acoustics.geometry.AcousticVoxelGrid;
import com.example.cinema.client.media.audio.acoustics.room.AcousticMaterial;
import com.example.cinema.client.media.audio.acoustics.room.AcousticMaterials;
import com.example.cinema.client.media.audio.acoustics.room.AcousticSurface;
import com.example.cinema.client.media.audio.dsp.CudaSpecularSolver;
import com.example.cinema.client.media.audio.playback.CinemaAudioEngine;
import com.example.cinema.client.media.audio.reflection.LateReflectionBus;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

/**
 * CUDA order 1-3 specular image-source path for the unified high-frequency RIR.
 *
 * <p>The room surfaces become mirror planes; the GPU solver walks plane chains
 * and emits exact specular taps. The host converts each tap's sequence back to
 * a plane material so the material PEQ and damping match the room.
 */
public final class CudaSpecularPath implements AutoCloseable {
	private CudaSpecularSolver solver;

	/** True when the CUDA driver and the embedded PTX are usable. */
	public static boolean available() {
		return CudaSpecularSolver.available();
	}

	/**
	 * Solves order 1-3 specular paths and returns late-bus taps ready for the
	 * unified matrix. Returns an empty list when CUDA or the upload fails.
	 */
	public List<LateReflectionBus.Tap> solve(AcousticVoxelGrid grid,
											 List<AcousticSurface> surfaces,
											 Vec3 listener,
											 List<CudaSpecularSolver.Speaker> speakers,
											 long roomVersion,
											 float maxDelaySeconds,
											 float minGain,
											 double temperatureC,
											 double humidityPercent,
											 double pressureKpa) {
		if (grid == null || surfaces == null || surfaces.isEmpty()
			|| listener == null || speakers == null || speakers.isEmpty()) {
			return List.of();
		}
		if (solver == null) {
			if (!CudaSpecularSolver.available()) {
				return List.of();
			}
			solver = new CudaSpecularSolver();
		}
		List<CudaSpecularSolver.Plane> planes = new ArrayList<>(surfaces.size());
		for (AcousticSurface surface : surfaces) {
			if (surface == null) {
				continue;
			}
			int material = materialIndex(grid, surface);
			planes.add(new CudaSpecularSolver.Plane(
				axisX(surface), axisY(surface), axisZ(surface),
				(float) (surface.coordinate() * surface.normal()),
				(float) surface.minU(), (float) surface.maxU(),
				(float) surface.minV(), (float) surface.maxV(), material));
		}
		if (planes.isEmpty()
			|| !solver.upload(grid, planes, grid.materials, speakers,
				roomVersion)) {
			return List.of();
		}
		CudaSpecularSolver.Result result = solver.solve(
			(float) listener.x, (float) listener.y, (float) listener.z,
			3, maxDelaySeconds, minGain, 0.0f);
		if (result == null || result.taps().isEmpty()) {
			return List.of();
		}
		List<LateReflectionBus.Tap> taps =
			new ArrayList<>(result.taps().size());
		for (CudaSpecularSolver.Tap tap : result.taps()) {
			AcousticMaterial material = materialOf(solver, planes, grid,
				tap.sequence());
			MaterialReflectionFilter filter = MaterialReflectionFilter.of(
				material, CinemaAudioEngine.SAMPLE_RATE);
			double pathMeters = Math.abs(tap.delaySeconds())
				* CudaSpecularSolver.SPEED_OF_SOUND;
			double damping = Math.max(2_000.0,
				12_000.0 - 150.0 * pathMeters);
			float[] bands = com.example.cinema.client.media.audio.dsp
				.HighFrequencyBands.relativeGains(material, pathMeters,
					temperatureC, humidityPercent, pressureKpa);
			String key = "spec:" + tap.order() + ":" + tap.sequence()
				+ ":" + tap.channel();
			taps.add(new LateReflectionBus.Tap(tap.channel(),
				tap.delaySeconds(), tap.gain(), damping,
				new float[]{tap.dirX(), tap.dirY(), tap.dirZ()},
				null, null, key, filter, tap.order(), bands));
		}
		return List.copyOf(taps);
	}

	private static float axisX(AcousticSurface surface) {
		return surface.axis() == AcousticSurface.Axis.X
			? (float) surface.normal() : 0.0f;
	}

	private static float axisY(AcousticSurface surface) {
		return surface.axis() == AcousticSurface.Axis.Y
			? (float) surface.normal() : 0.0f;
	}

	private static float axisZ(AcousticSurface surface) {
		return surface.axis() == AcousticSurface.Axis.Z
			? (float) surface.normal() : 0.0f;
	}

	private static int materialIndex(AcousticVoxelGrid grid,
									 AcousticSurface surface) {
		if (grid.materials == null || grid.materials.isEmpty()) {
			return 0;
		}
		int index = grid.materials.indexOf(surface.material());
		if (index >= 0) {
			return index;
		}
		Vec3 center = surface.center();
		return materialIndexAt(grid, center.x, center.y, center.z);
	}

	private static int materialIndexAt(AcousticVoxelGrid grid,
									   double x, double y, double z) {
		int ix = (int) Math.floor(x - grid.originX);
		int iy = (int) Math.floor(y - grid.originY);
		int iz = (int) Math.floor(z - grid.originZ);
		if (ix < 0 || iy < 0 || iz < 0 || ix >= grid.sizeX
			|| iy >= grid.sizeY || iz >= grid.sizeZ) {
			return 0;
		}
		int index = (iy * grid.sizeZ + iz) * grid.sizeX + ix;
		int material = grid.materialId[index];
		return material >= 0 && material < grid.materials.size()
			? material : 0;
	}

	private static AcousticMaterial materialOf(CudaSpecularSolver solver,
											   List<CudaSpecularSolver.Plane> planes,
											   AcousticVoxelGrid grid,
											   int sequence) {
		int[] sequencePlanes = solver.sequencePlanes(sequence);
		for (int i = sequencePlanes.length - 1; i >= 0; i--) {
			int plane = sequencePlanes[i];
			if (plane < 0 || plane >= planes.size()) {
				continue;
			}
			int material = planes.get(plane).materialIndex();
			if (grid.materials != null && material >= 0
				&& material < grid.materials.size()) {
				return grid.materials.get(material);
			}
		}
		return AcousticMaterials.defaultMaterial();
	}

	@Override
	public void close() {
		if (solver != null) {
			solver.close();
			solver = null;
		}
	}
}
