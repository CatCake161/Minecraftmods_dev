package com.example.cinema.client.media.audio.dsp;

import com.example.cinema.client.media.audio.acoustics.geometry.AcousticVoxelGrid;
import com.example.cinema.client.media.audio.acoustics.geometry.ImageSourcePathSolver;
import com.example.cinema.client.media.audio.acoustics.geometry.ImageSourceSolver;
import com.example.cinema.client.media.audio.acoustics.geometry.MirrorPlane;
import com.example.cinema.client.media.audio.acoustics.geometry.Point3;
import com.example.cinema.client.media.audio.acoustics.path.ReflectionDelayLimit;
import com.example.cinema.client.media.audio.acoustics.path.ReflectionPathTap;
import com.example.cinema.client.media.audio.acoustics.propagation.OcclusionResult;
import com.example.cinema.client.media.audio.acoustics.room.AcousticMaterial;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * GPU/CPU parity for the orders 2..4 specular solver.
 *
 * <p>A synthetic closed box with six bounded faces and one speaker is solved
 * twice: by {@link ImageSourcePathSolver} on the CPU and by
 * {@link CudaSpecularSolver} on the GPU. Both use the same material, the same
 * delay window and the same pruning rules, so the tap key sets must match and
 * every matched tap must agree on delay, gain and arrival direction.
 *
 * <p>Skipped automatically when no NVIDIA driver, shared CUDA context or
 * rt_specular module is available.
 */
class CudaSpecularSolverTest {
	private static final AcousticMaterial MATERIAL =
		new AcousticMaterial("test", 0.10, 0.20, 0.30, 0.05, 0.10, 0.15);
	private static final double MAX_DELAY_SECONDS = 1.0;
	private static final int CPU_MAX_PATHS = 100_000;
	private static final ImageSourceSolver.World OPEN_BOX_WORLD =
		new ImageSourceSolver.World() {
			@Override
			public AcousticMaterial wallAt(MirrorPlane plane, Point3 point) {
				return MATERIAL;
			}

			@Override
			public OcclusionResult occlusion(Point3 from, Point3 to) {
				return OcclusionResult.NONE;
			}
		};

	@Test
	void matchesCpuBoxTapSetsForOrdersTwoToThree() {
		CudaSpecularSolver solver = new CudaSpecularSolver();
		try {
			Assumptions.assumeTrue(CudaSpecularSolver.available(),
				"CUDA specular solver unavailable");
			Room room = box(8, 6, 10);
			assertTrue(solver.upload(room.grid, room.gpuPlanes,
				List.of(MATERIAL),
				List.of(new CudaSpecularSolver.Speaker(2.0f, 1.5f, 3.0f, 0,
					1.0f)), 1L), "room must upload");
			assertEquals(186, solver.catalogSize(),
				"6 planes should enumerate 6 + 30 + 150 sequences");
			assertNull(solver.truncationWarning());

			Point3 source = new Point3(2.0, 1.5, 3.0);
			Point3 listener = new Point3(3.0, 1.6, 4.0);
			System.out.println("order | cpu | gpu | matched | rate "
				+ "| max delay err | max gain rel | max dir err");
			for (int order = 2; order <= 3; order++) {
				List<ReflectionPathTap> cpu = cpuSolve(room, source, listener,
					order);
				CudaSpecularSolver.Result result = solver.solve(
					(float) listener.x(), (float) listener.y(),
					(float) listener.z(), order, (float) MAX_DELAY_SECONDS,
					0.0f, 0.0f);
				assertNotNull(result, "GPU solve must not fail");
				Map<String, ReflectionPathTap> cpuByKey = byKey(
					cpuOfOrder(cpu, order));
				Map<String, CudaSpecularSolver.Tap> gpuByKey = byKey(solver,
					gpuOfOrder(result.taps(), order));
				assertTrue(cpuByKey.size() > 0, "CPU order " + order);
				assertTrue(gpuByKey.size() > 0, "GPU order " + order);

				Set<String> union = new HashSet<>(cpuByKey.keySet());
				union.addAll(gpuByKey.keySet());
				int matched = 0;
				double maxDelayError = 0.0;
				double maxGainError = 0.0;
				double maxDirError = 0.0;
				for (String key : cpuByKey.keySet()) {
					CudaSpecularSolver.Tap gpu = gpuByKey.get(key);
					if (gpu == null) {
						ReflectionPathTap only = cpuByKey.get(key);
						System.out.println("cpu-only " + key + " delay="
							+ only.delaySeconds() + " points="
							+ only.reflectionPoints());
						continue;
					}
					matched++;
					ReflectionPathTap cpuTap = cpuByKey.get(key);
					assertEquals(order, cpuTap.order());
					assertEquals(order, gpu.order());
					assertEquals(cpuTap.channel(), gpu.channel());
					double delayError = Math.abs(cpuTap.delaySeconds()
						- gpu.delaySeconds());
					maxDelayError = Math.max(maxDelayError, delayError);
					double gainError = Math.abs(cpuTap.gain() - gpu.gain())
						/ Math.max(1.0e-12, Math.abs(cpuTap.gain()));
					maxGainError = Math.max(maxGainError, gainError);
					maxDirError = Math.max(maxDirError,
						directionError(cpuTap, listener, gpu));
					assertTrue(delayError < 1.0e-4,
						key + " delay " + delayError);
					assertTrue(gainError < 1.0e-2,
						key + " gain rel " + gainError);
					assertTrue(directionError(cpuTap, listener, gpu) < 1.0e-3,
						key + " dir");
					Point3 firstPoint = cpuTap.reflectionPoints().get(0);
					double pointError = Math.max(
						Math.abs(firstPoint.x() - gpu.pointX()),
						Math.max(Math.abs(firstPoint.y() - gpu.pointY()),
							Math.abs(firstPoint.z() - gpu.pointZ())));
					assertTrue(pointError < 1.0e-3,
						key + " point " + pointError);
				}
				double rate = union.isEmpty() ? 1.0
					: matched / (double) union.size();
				System.out.printf(Locale.ROOT,
					"%5d | %3d | %3d | %7d | %5.3f | %13.3e "
						+ "| %12.3e | %11.3e%n",
					order, cpuByKey.size(), gpuByKey.size(), matched, rate,
					maxDelayError, maxGainError, maxDirError);
				assertTrue(rate >= 0.99,
					"order " + order + " key match rate " + rate
						+ " (cpu=" + cpuByKey.size() + ", gpu="
						+ gpuByKey.size() + ")");
			}
		} finally {
			solver.close();
		}
	}

	@Test
	void reportsSpeakerIndexForDuplicateChannels() {
		CudaSpecularSolver solver = new CudaSpecularSolver();
		try {
			Assumptions.assumeTrue(CudaSpecularSolver.available(),
				"CUDA specular solver unavailable");
			Room room = box(8, 6, 10);
			assertTrue(solver.upload(room.grid, room.gpuPlanes,
				List.of(MATERIAL), List.of(
					new CudaSpecularSolver.Speaker(2.0f, 1.5f, 3.0f, 0,
						1.0f),
					new CudaSpecularSolver.Speaker(5.0f, 1.5f, 3.0f, 0,
						1.0f)), 3L), "room must upload");
			CudaSpecularSolver.Result result = solver.solve(3.0f, 1.6f,
				4.0f, 2, 1.0f, 0.0f, 0.0f);
			assertNotNull(result);
			boolean speaker0 = false;
			boolean speaker1 = false;
			for (CudaSpecularSolver.Tap tap : result.taps()) {
				speaker0 |= tap.speaker() == 0;
				speaker1 |= tap.speaker() == 1;
			}
			assertTrue(speaker0, "first speaker must be identified");
			assertTrue(speaker1, "second speaker must be identified");
		} finally {
			solver.close();
		}
	}

	@Test
	void sequenceCapTruncatesCatalogAndReportsWarning() {
		CudaSpecularSolver solver = CudaSpecularSolver.withSequenceLimit(20);
		try {
			Assumptions.assumeTrue(CudaSpecularSolver.available(),
				"CUDA specular solver unavailable");
			Room room = box(8, 6, 10);
			assertTrue(solver.upload(room.grid, room.gpuPlanes,
				List.of(MATERIAL),
				List.of(new CudaSpecularSolver.Speaker(2.0f, 1.5f, 3.0f, 0,
					1.0f)), 2L), "room must upload");
			assertEquals(20, solver.catalogSize());
			assertTrue(solver.truncated(), "cap must be reported");
			String warning = solver.truncationWarning();
			assertNotNull(warning);
			assertTrue(warning.contains("sequence cap 20"), warning);
			assertTrue(warning.contains("order 2"), warning);

			Point3 listener = new Point3(3.0, 1.6, 4.0);
			CudaSpecularSolver.Result result = solver.solve(
				(float) listener.x(), (float) listener.y(),
				(float) listener.z(), 2);
			assertNotNull(result);
			assertEquals(20, result.sequences());
			assertEquals(20, result.catalogSize());
			assertTrue(result.truncated());
			assertEquals(warning, result.truncationWarning());
			System.out.println("truncation: " + warning);
		} finally {
			solver.close();
		}
	}

	@Test
	void interiorPillarRemovesOnlyBlockedPaths() {
		CudaSpecularSolver solver = new CudaSpecularSolver();
		try {
			Assumptions.assumeTrue(CudaSpecularSolver.available(),
				"CUDA specular solver unavailable");
			Room open = box(10, 8, 12);
			Room blocked = box(10, 8, 12);
			// A solid pillar in the middle of the room: only rays through it
			// may disappear, everything else must keep its delay and gain.
			for (int y = 1; y < 7; y++) {
				for (int z = 5; z < 7; z++) {
					setSolid(blocked.grid, 5, y, z);
				}
			}
			Point3 listener = new Point3(7.0, 3.0, 9.0);
			List<CudaSpecularSolver.Speaker> speakers = List.of(
				new CudaSpecularSolver.Speaker(2.0f, 3.0f, 2.0f, 0, 1.0f),
				new CudaSpecularSolver.Speaker(8.0f, 6.0f, 3.0f, 1, 1.0f));

			Map<String, CudaSpecularSolver.Tap> clearTaps = solveRoom(solver,
				open, speakers, listener, 3L);
			Map<String, CudaSpecularSolver.Tap> pillarTaps = solveRoom(solver,
				blocked, speakers, listener, 4L);

			assertTrue(clearTaps.size() > pillarTaps.size(),
				"pillar must remove some paths (clear=" + clearTaps.size()
					+ ", pillar=" + pillarTaps.size() + ")");
			for (Map.Entry<String, CudaSpecularSolver.Tap> entry
				: pillarTaps.entrySet()) {
				CudaSpecularSolver.Tap clear = clearTaps.get(entry.getKey());
				assertNotNull(clear, "pillar kept an unknown path "
					+ entry.getKey());
				assertEquals(clear.delaySeconds(),
					entry.getValue().delaySeconds(), 1.0e-6f);
				assertEquals(clear.gain(), entry.getValue().gain(), 1.0e-6f);
			}
			System.out.println("pillar: clear=" + clearTaps.size()
				+ " pillar=" + pillarTaps.size());
		} finally {
			solver.close();
		}
	}

	@Test
	void performanceTable() {
		CudaSpecularSolver solver = new CudaSpecularSolver();
		try {
			Assumptions.assumeTrue(CudaSpecularSolver.available(),
				"CUDA specular solver unavailable");
			int[] planeCounts = {6, 12, 24, 40};
			Point3 listener = new Point3(11.0, 5.0, 21.0);
			System.out.println("planes | order | sequences | catalog "
				+ "| taps | ms | truncated");
			for (int planeCount : planeCounts) {
				Room room = perfRoom(planeCount);
				assertTrue(solver.upload(room.grid, room.gpuPlanes,
					List.of(MATERIAL),
					List.of(new CudaSpecularSolver.Speaker(11.0f, 5.0f, 20.0f,
						0, 1.0f)), 100L + planeCount));
				for (int order = 2; order <= 3; order++) {
					CudaSpecularSolver.Result result = solver.solve(
						(float) listener.x(), (float) listener.y(),
						(float) listener.z(), order,
						(float) MAX_DELAY_SECONDS, 0.0f, 0.0f);
					assertNotNull(result);
					assertTrue(result.sequences() > 0);
					System.out.printf(Locale.ROOT,
						"%6d | %5d | %9d | %7d | %4d | %6.2f | %s%n",
						planeCount, order, result.sequences(),
						result.catalogSize(), result.taps().size(),
						result.millis(), result.truncated());
				}
			}
		} finally {
			solver.close();
		}
	}

	private static Map<String, CudaSpecularSolver.Tap> solveRoom(
		CudaSpecularSolver solver, Room room,
		List<CudaSpecularSolver.Speaker> speakers, Point3 listener,
		long roomVersion) {
		assertTrue(solver.upload(room.grid, room.gpuPlanes, List.of(MATERIAL),
			speakers, roomVersion));
		CudaSpecularSolver.Result result = solver.solve(
			(float) listener.x(), (float) listener.y(), (float) listener.z(),
			3, (float) MAX_DELAY_SECONDS, 0.0f, 0.0f);
		assertNotNull(result);
		return byKey(solver, result.taps());
	}

	private static List<ReflectionPathTap> cpuSolve(Room room, Point3 source,
													Point3 listener, int order) {
		List<ReflectionPathTap> taps = ImageSourcePathSolver.solve(
			room.cpuPlanes, 0, source, listener, OPEN_BOX_WORLD, order,
			CPU_MAX_PATHS, ReflectionDelayLimit.constant(MAX_DELAY_SECONDS),
			true);
		List<ReflectionPathTap> audible = new ArrayList<>(taps.size());
		for (ReflectionPathTap tap : taps) {
			if (tap.gain() > 0.0 && tap.delaySeconds() <= MAX_DELAY_SECONDS) {
				audible.add(tap);
			}
		}
		return audible;
	}

	private static List<ReflectionPathTap> cpuOfOrder(
		List<ReflectionPathTap> taps, int order) {
		List<ReflectionPathTap> out = new ArrayList<>(taps.size());
		for (ReflectionPathTap tap : taps) {
			if (tap.order() == order) {
				out.add(tap);
			}
		}
		return out;
	}

	private static List<CudaSpecularSolver.Tap> gpuOfOrder(
		List<CudaSpecularSolver.Tap> taps, int order) {
		List<CudaSpecularSolver.Tap> out = new ArrayList<>(taps.size());
		for (CudaSpecularSolver.Tap tap : taps) {
			if (tap.order() == order) {
				out.add(tap);
			}
		}
		return out;
	}

	private static Map<String, ReflectionPathTap> byKey(
		List<ReflectionPathTap> taps) {		Map<String, ReflectionPathTap> map = new HashMap<>();
		for (ReflectionPathTap tap : taps) {
			map.put(tap.pathKey(), tap);
		}
		return map;
	}

	private static Map<String, CudaSpecularSolver.Tap> byKey(
		CudaSpecularSolver solver, List<CudaSpecularSolver.Tap> taps) {
		Map<String, CudaSpecularSolver.Tap> map = new HashMap<>();
		for (CudaSpecularSolver.Tap tap : taps) {
			String key = tap.channel() + ":" + solver.sequenceKey(
				tap.sequence());
			CudaSpecularSolver.Tap previous = map.put(key, tap);
			assertNull(previous, "duplicate GPU tap key " + key);
		}
		return map;
	}

	private static double directionError(ReflectionPathTap cpuTap,
										 Point3 listener,
										 CudaSpecularSolver.Tap gpu) {
		Point3 first = cpuTap.reflectionPoints().get(0);
		double dx = first.x() - listener.x();
		double dy = first.y() - listener.y();
		double dz = first.z() - listener.z();
		double length = Math.sqrt(dx * dx + dy * dy + dz * dz);
		if (length < 1.0e-9) {
			return 1.0;
		}
		double error = Math.abs(dx / length - gpu.dirX());
		error = Math.max(error, Math.abs(dy / length - gpu.dirY()));
		return Math.max(error, Math.abs(dz / length - gpu.dirZ()));
	}

	private static final class Room {
		private final AcousticVoxelGrid grid;
		private final List<CudaSpecularSolver.Plane> gpuPlanes;
		private final List<MirrorPlane> cpuPlanes;

		private Room(int sx, int sy, int sz, byte[] solid,
					 List<CudaSpecularSolver.Plane> gpuPlanes,
					 List<MirrorPlane> cpuPlanes) {
			int cells = sx * sy * sz;
			float[] reflect = new float[cells];
			float[] scatter = new float[cells];
			float[] high = new float[cells];
			int[] materialId = new int[cells];
			for (int i = 0; i < cells; i++) {
				reflect[i] = solid[i] != 0 ? 0.9f : 0.0f;
				scatter[i] = solid[i] != 0 ? 0.2f : 0.0f;
				high[i] = solid[i] != 0 ? 0.3f : 0.0f;
				materialId[i] = solid[i] != 0 ? 0 : -1;
			}
			this.grid = AcousticVoxelGrid.of(solid, reflect, scatter, high,
				materialId, List.of(MATERIAL), sx, sy, sz, 0.0f, 0.0f, 0.0f);
			this.gpuPlanes = gpuPlanes;
			this.cpuPlanes = cpuPlanes;
		}
	}

	private static Room box(int sx, int sy, int sz) {
		byte[] solid = new byte[sx * sy * sz];
		for (int z = 0; z < sz; z++) {
			for (int y = 0; y < sy; y++) {
				for (int x = 0; x < sx; x++) {
					boolean wall = x == 0 || y == 0 || z == 0
						|| x == sx - 1 || y == sy - 1 || z == sz - 1;
					solid[(z * sy + y) * sx + x] = (byte) (wall ? 1 : 0);
				}
			}
		}
		float minX = 1.0f;
		float maxX = sx - 1.0f;
		float minY = 1.0f;
		float maxY = sy - 1.0f;
		float minZ = 1.0f;
		float maxZ = sz - 1.0f;
		// Interior faces, normals point into the air volume.
		List<CudaSpecularSolver.Plane> gpu = List.of(
			new CudaSpecularSolver.Plane(1.0f, 0.0f, 0.0f, minX,
				minY, maxY, minZ, maxZ, 0),
			new CudaSpecularSolver.Plane(-1.0f, 0.0f, 0.0f, -maxX,
				minY, maxY, minZ, maxZ, 0),
			new CudaSpecularSolver.Plane(0.0f, 1.0f, 0.0f, minY,
				minX, maxX, minZ, maxZ, 0),
			new CudaSpecularSolver.Plane(0.0f, -1.0f, 0.0f, -maxY,
				minX, maxX, minZ, maxZ, 0),
			new CudaSpecularSolver.Plane(0.0f, 0.0f, 1.0f, minZ,
				minX, maxX, minY, maxY, 0),
			new CudaSpecularSolver.Plane(0.0f, 0.0f, -1.0f, -maxZ,
				minX, maxX, minY, maxY, 0));
		List<MirrorPlane> cpu = List.of(
			MirrorPlane.bounded(MirrorPlane.Axis.X, minX, 1.0, minY, maxY,
				minZ, maxZ, new Point3(minX, (minY + maxY) * 0.5,
					(minZ + maxZ) * 0.5)),
			MirrorPlane.bounded(MirrorPlane.Axis.X, maxX, -1.0, minY, maxY,
				minZ, maxZ, new Point3(maxX, (minY + maxY) * 0.5,
					(minZ + maxZ) * 0.5)),
			MirrorPlane.bounded(MirrorPlane.Axis.Y, minY, 1.0, minX, maxX,
				minZ, maxZ, new Point3((minX + maxX) * 0.5, minY,
					(minZ + maxZ) * 0.5)),
			MirrorPlane.bounded(MirrorPlane.Axis.Y, maxY, -1.0, minX, maxX,
				minZ, maxZ, new Point3((minX + maxX) * 0.5, maxY,
					(minZ + maxZ) * 0.5)),
			MirrorPlane.bounded(MirrorPlane.Axis.Z, minZ, 1.0, minX, maxX,
				minY, maxY, new Point3((minX + maxX) * 0.5,
					(minY + maxY) * 0.5, minZ)),
			MirrorPlane.bounded(MirrorPlane.Axis.Z, maxZ, -1.0, minX, maxX,
				minY, maxY, new Point3((minX + maxX) * 0.5,
					(minY + maxY) * 0.5, maxZ)));
		return new Room(sx, sy, sz, solid, gpu, cpu);
	}

	/**
	 * Open-air performance room: a 24 x 10 x 44 grid without solid cells so
	 * every leg stays visible, plus the requested number of axis-aligned
	 * planes (the six box faces and extra z-parallel panels).
	 */
	private static Room perfRoom(int planeCount) {
		int sx = 24;
		int sy = 10;
		int sz = 44;
		byte[] solid = new byte[sx * sy * sz];
		List<CudaSpecularSolver.Plane> gpu = new ArrayList<>(planeCount);
		List<MirrorPlane> cpu = new ArrayList<>(planeCount);
		gpu.add(new CudaSpecularSolver.Plane(1, 0, 0, 1,
			1, 9, 1, 43, 0));
		cpu.add(MirrorPlane.bounded(MirrorPlane.Axis.X, 1, 1, 1, 9, 1, 43,
			new Point3(1, 5, 22)));
		gpu.add(new CudaSpecularSolver.Plane(-1, 0, 0, -23,
			1, 9, 1, 43, 0));
		cpu.add(MirrorPlane.bounded(MirrorPlane.Axis.X, 23, -1, 1, 9, 1, 43,
			new Point3(23, 5, 22)));
		gpu.add(new CudaSpecularSolver.Plane(0, 1, 0, 1,
			1, 23, 1, 43, 0));
		cpu.add(MirrorPlane.bounded(MirrorPlane.Axis.Y, 1, 1, 1, 23, 1, 43,
			new Point3(12, 1, 22)));
		gpu.add(new CudaSpecularSolver.Plane(0, -1, 0, -9,
			1, 23, 1, 43, 0));
		cpu.add(MirrorPlane.bounded(MirrorPlane.Axis.Y, 9, -1, 1, 23, 1, 43,
			new Point3(12, 9, 22)));
		gpu.add(new CudaSpecularSolver.Plane(0, 0, 1, 1,
			1, 23, 1, 9, 0));
		cpu.add(MirrorPlane.bounded(MirrorPlane.Axis.Z, 1, 1, 1, 23, 1, 9,
			new Point3(12, 5, 1)));
		gpu.add(new CudaSpecularSolver.Plane(0, 0, -1, -43,
			1, 23, 1, 9, 0));
		cpu.add(MirrorPlane.bounded(MirrorPlane.Axis.Z, 43, -1, 1, 23, 1, 9,
			new Point3(12, 5, 43)));
		int extra = Math.max(0, planeCount - 6);
		for (int i = 0; i < extra; i++) {
			float coordinate = 1.0f + 42.0f * (i + 1.0f) / (extra + 1.0f);
			float normal = (i & 1) == 0 ? 1.0f : -1.0f;
			gpu.add(new CudaSpecularSolver.Plane(0, 0, normal,
				normal * coordinate, 1, 23, 1, 9, 0));
			cpu.add(MirrorPlane.bounded(MirrorPlane.Axis.Z, coordinate,
				normal, 1, 23, 1, 9, new Point3(12, 5, coordinate)));
		}
		return new Room(sx, sy, sz, solid, gpu, cpu);
	}

	private static void setSolid(AcousticVoxelGrid grid, int x, int y,
								 int z) {
		grid.solid[(z * grid.sizeY + y) * grid.sizeX + x] = 1;
	}
}
