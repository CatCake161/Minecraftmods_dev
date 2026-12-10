package com.example.cinema.client.media.audio.rir;

import com.example.cinema.client.media.audio.AcousticScale;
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
	private static final int MAX_PATH_TAPS = 8_192;
	private CudaSpecularSolver solver;

	/**
	 * Physical-speaker directivity evaluated at the emitting surface. The
	 * solver knows the speaker index and first reflection point of every path,
	 * so the client can supply its speaker-profile model without the audio
	 * package depending on UI settings.
	 */
	@FunctionalInterface
	public interface Directivity {
		double gain(int speaker, float x, float y, float z,
					double pathMeters, AcousticMaterial material);
	}

	/** True when the opt-in switch is on and the CUDA path is usable. */
	public static boolean available() {
		return Boolean.parseBoolean(System.getProperty(
			CudaSpecularSolver.ENABLED_PROPERTY, "false"))
			&& CudaSpecularSolver.available();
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
		return solve(grid, surfaces, listener, speakers, roomVersion,
			maxDelaySeconds, minGain, temperatureC, humidityPercent,
			pressureKpa, null);
	}

	/** Same as above, with physical-speaker directivity on every tap. */
	public List<LateReflectionBus.Tap> solve(AcousticVoxelGrid grid,
											 List<AcousticSurface> surfaces,
											 Vec3 listener,
											 List<CudaSpecularSolver.Speaker> speakers,
											 long roomVersion,
											 float maxDelaySeconds,
											 float minGain,
											 double temperatureC,
											 double humidityPercent,
											 double pressureKpa,
											 Directivity directivity) {
		if (grid == null || surfaces == null || surfaces.isEmpty()
			|| listener == null || speakers == null || speakers.isEmpty()) {
			return List.of();
		}
		if (solver == null) {
			solver = CudaSpecularSolver.createIfEnabled();
			if (solver == null) {
				return List.of();
			}
		}
		List<CudaSpecularSolver.Plane> planes = new ArrayList<>(surfaces.size());
		for (AcousticSurface surface : surfaces) {
			if (surface == null || surface.samples() <= 0) {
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
		List<CudaSpecularSolver.Tap> sourceTaps =
			new ArrayList<>(result.taps());
		sourceTaps.sort(java.util.Comparator.comparingDouble(
			CudaSpecularSolver.Tap::gain).reversed());
		if (sourceTaps.size() > MAX_PATH_TAPS) {
			sourceTaps = sourceTaps.subList(0, MAX_PATH_TAPS);
		}
		List<LateReflectionBus.Tap> taps =
			new ArrayList<>(sourceTaps.size());
		for (CudaSpecularSolver.Tap tap : sourceTaps) {
			AcousticMaterial material = materialOf(solver, planes, grid,
				tap.sequence());
			MaterialReflectionFilter filter = MaterialReflectionFilter.of(
				material, CinemaAudioEngine.SAMPLE_RATE);
			double pathMeters = pathMeters(tap, speakers, listener,
				CudaSpecularSolver.SPEED_OF_SOUND);
			double directDelay = directDelaySeconds(tap, speakers, listener,
				CudaSpecularSolver.SPEED_OF_SOUND);
			double directivityGain = directivity == null ? 1.0
				: directivity.gain(tap.speaker(), tap.pointX(), tap.pointY(),
					tap.pointZ(), pathMeters, material);
			double damping = Math.max(2_000.0,
				12_000.0 - 150.0 * pathMeters);
			float[] bands = com.example.cinema.client.media.audio.dsp
				.HighFrequencyBands.relativeGains(material, pathMeters,
					temperatureC, humidityPercent, pressureKpa);
			String key = "spec:" + tap.order() + ":" + tap.sequence()
				+ ":" + tap.speaker() + ":" + tap.channel();
			taps.add(new LateReflectionBus.Tap(tap.channel(),
				tap.delaySeconds() + directDelay, tap.gain() * directivityGain,
				damping,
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
		Vec3 solidSide = surface.center().subtract(
			surface.normalVector().scale(0.5));
		return materialIndexAt(grid, solidSide.x, solidSide.y, solidSide.z);
	}

	private static int materialIndexAt(AcousticVoxelGrid grid,
									   double x, double y, double z) {
		int ix = (int) Math.floor(x - grid.originX);
		int iy = (int) Math.floor(y - grid.originY);
		int iz = (int) Math.floor(z - grid.originZ);
		int material = grid.materialIdAt(ix, iy, iz);
		return material >= 0 && material < grid.materials.size()
			? material : 0;
	}

	private static AcousticMaterial materialOf(CudaSpecularSolver solver,
											   List<CudaSpecularSolver.Plane> planes,
											   AcousticVoxelGrid grid,
											   int sequence) {
		int[] sequencePlanes = solver.sequencePlanes(sequence);
		List<AcousticMaterial> materials = new ArrayList<>();
		for (int planeIndex : sequencePlanes) {
			if (planeIndex < 0 || planeIndex >= planes.size()) {
				continue;
			}
			int material = planes.get(planeIndex).materialIndex();
			if (grid.materials != null && material >= 0
				&& material < grid.materials.size()) {
				materials.add(grid.materials.get(material));
			}
		}
		if (materials.isEmpty()) {
			return AcousticMaterials.defaultMaterial();
		}
		return com.example.cinema.client.media.audio.acoustics.path
			.AcousticScattering.specularMaterial("specular-path", materials);
	}

	/**
	 * The kernel stores the delay relative to the direct sound. Recover the
	 * full path length from the first speaker on the tap's channel.
	 */
	private static double pathMeters(CudaSpecularSolver.Tap tap,
									 List<CudaSpecularSolver.Speaker> speakers,
									 Vec3 listener, float speedOfSound) {
		CudaSpecularSolver.Speaker speaker = speakerFor(tap, speakers);
		return (speaker == null ? 0.0 : directMeters(speaker, listener))
			+ Math.abs(tap.delaySeconds()) * speedOfSound;
	}

	private static double directDelaySeconds(CudaSpecularSolver.Tap tap,
											 List<CudaSpecularSolver.Speaker> speakers,
											 Vec3 listener, float speedOfSound) {
		CudaSpecularSolver.Speaker speaker = speakerFor(tap, speakers);
		if (speaker == null || speakers.isEmpty()) {
			return 0.0;
		}
		double nearest = Double.POSITIVE_INFINITY;
		for (CudaSpecularSolver.Speaker candidate : speakers) {
			nearest = Math.min(nearest, directMeters(candidate, listener));
		}
		return Math.max(0.0,
			(directMeters(speaker, listener) - nearest) / speedOfSound);
	}

	private static CudaSpecularSolver.Speaker speakerFor(
		CudaSpecularSolver.Tap tap,
		List<CudaSpecularSolver.Speaker> speakers) {
		int index = tap.speaker();
		return index >= 0 && index < speakers.size()
			? speakers.get(index) : null;
	}

	private static double directMeters(CudaSpecularSolver.Speaker speaker,
									   Vec3 listener) {
		return AcousticScale.blocksToMeters(listener.distanceTo(
			new Vec3(speaker.x(), speaker.y(), speaker.z())));
	}

	@Override
	public void close() {
		if (solver != null) {
			solver.close();
			solver = null;
		}
	}
}
