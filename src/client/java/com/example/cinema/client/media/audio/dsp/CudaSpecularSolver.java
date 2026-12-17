package com.example.cinema.client.media.audio.dsp;

import com.example.cinema.CinemaLog;
import com.example.cinema.client.media.audio.AcousticScale;
import com.example.cinema.client.media.audio.acoustics.geometry.AcousticVoxelGrid;
import com.example.cinema.client.media.audio.acoustics.room.AcousticMaterial;
import com.sun.jna.Memory;
import com.sun.jna.Native;

import java.lang.ref.Reference;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * CUDA port of the orders 2..4 specular image-source solver
 * ({@code ImageSourcePathSolver}).
 *
 * <p>The host enumerates candidate plane sequences once per room (no
 * consecutive equal plane), uploads the voxel occupancy, the planes, the
 * materials, the speakers and that catalog, and then runs one kernel in which
 * every thread owns one plane sequence and evaluates it for every speaker. The
 * kernel mirrors the source through the chain, backtracks the reflection
 * points, validates the plane u/v bounds and scans every leg with a voxel DDA,
 * exactly like the CPU solver, but in float on the GPU.
 *
 * <p>Per tap the kernel writes {@code (channel, delay, direction, gain,
 * order)} plus its catalog sequence, so the caller can rebuild the CPU path
 * key for diagnostics. Delays are relative to the direct sound:
 * {@code (pathMeters - directMeters) / c + directDelay}. The gain uses the
 * specular split {@code product(sqrt((1 - alpha) * (1 - scattering)))} and the
 * CPU {@code 1 / max(1 m, path)} distance rule.
 *
 * <p>This class is not wired into {@code CinemaAudioEngine} yet. The switch is
 * {@code -Dcinema.audio.cudaSpecular=true}, default off:
 * {@link #createIfEnabled()} returns null unless it is set. {@link #solve}
 * returns null on any failure so the caller can fall back to
 * {@link com.example.cinema.client.media.audio.acoustics.geometry.ImageSourcePathSolver}.
 */
public final class CudaSpecularSolver implements AutoCloseable {
	/** Enables the CUDA specular solver. Off by default. */
	public static final String ENABLED_PROPERTY = "cinema.audio.cudaSpecular";
	/** Default (and maximum) number of plane sequences the host enumerates. */
	public static final int DEFAULT_SEQUENCE_LIMIT = 1_048_576;
	public static final int MAX_SEQUENCE_LIMIT = 2_097_152;
	/** Lowest path order both the host catalog and kernel enumerate. */
	public static final int MIN_ORDER = 2;
	public static final int MAX_ORDER = 3;
	/** Bound on device/host output arrays; 64 speakers at 1M sequences is huge. */
	public static final int MAX_OUTPUT_TAPS = 262_144;
	public static final float DEFAULT_MAX_DELAY_SECONDS = 0.300f;
	/** Gain upper-bound prune; well below anything the late bus can use. */
	public static final float DEFAULT_MIN_GAIN = 1.0e-5f;
	public static final float SPEED_OF_SOUND = 343.0f;
	private static final int THREADS = 128;
	private static final int SEQ_STRIDE = 4;

	/**
	 * One axis-aligned mirror plane. {@code n} points to the interior side,
	 * {@code d} is the offset in block coordinates ({@code n . x = d}), and
	 * u/v follow {@code MirrorPlane.contains}: X -> (y, z), Y -> (x, z),
	 * Z -> (x, y).
	 */
	public record Plane(float nx, float ny, float nz, float d,
						float minU, float maxU, float minV, float maxV,
						int materialIndex) {
		public Plane {
			if (!Float.isFinite(nx) || !Float.isFinite(ny)
				|| !Float.isFinite(nz) || !Float.isFinite(d)) {
				throw new IllegalArgumentException("plane normal/offset");
			}
		}
	}

	/** One physical speaker. Speaker gain is folded into every tap. */
	public record Speaker(float x, float y, float z, int channel, float gain) {
	}

	/**
	 * One surviving path. {@code sequence} indexes the host catalog, so
	 * {@link #sequenceKey(int)} reconstructs the CPU path key.
	 */
	public record Tap(int channel, int speaker, float delaySeconds, float dirX,
					  float dirY, float dirZ, float gain, int order,
					  int sequence, float pointX, float pointY,
					  float pointZ) {
		/** Legacy form without the emitting-surface point. */
		public Tap(int channel, int speaker, float delaySeconds, float dirX,
				   float dirY, float dirZ, float gain, int order,
				   int sequence) {
			this(channel, speaker, delaySeconds, dirX, dirY, dirZ, gain,
				order, sequence, 0.0f, 0.0f, 0.0f);
		}
	}

	/**
	 * One solver run. {@code sequences} is the number of catalog rows with an
	 * order the run evaluated, {@code catalogSize} the full uploaded catalog.
	 * {@code truncationWarning} is null unless the sequence cap was hit; the
	 * same text is logged once per upload through {@link CinemaLog}.
	 */
	public record Result(List<Tap> taps, int sequences, int catalogSize,
						 boolean truncated, String truncationWarning,
						 double millis) {
		public Result {
			taps = taps == null ? List.of() : List.copyOf(taps);
		}
	}

	private final int sequenceLimit;

	private long dSolid;
	private long dPlaneN;
	private long dPlaneD;
	private long dPlaneMinU;
	private long dPlaneMaxU;
	private long dPlaneMinV;
	private long dPlaneMaxV;
	private long dPlaneMat;
	private long dMatAlpha;
	private long dMatSigma;
	private long dSpeakers;
	private long dSpeakerChannels;
	private long dSpeakerGains;
	private long dSeqOrder;
	private long dSeqPlanes;
	private long dOutDelay;
	private long dOutGain;
	private long dOutDir;
	private long dOutOrder;
	private long dOutChannel;
	private long dOutSpeaker;
	private long dOutSeq;
	private long dOutPoint;
	private long dOutCount;

	private int gridCells;
	private int planeCapacity;
	private int materialCapacity;
	private int speakerCapacity;
	private int catalogCapacity;
	private int outCapacity;
	private int planeCount;
	private int materialCount;
	private int speakerCount;
	private int catalogSize;
	private int sx;
	private int sy;
	private int sz;
	private float ox;
	private float oy;
	private float oz;

	private List<Plane> uploadedPlanes = List.of();
	private int[] catalogOrders = new int[0];
	private int[] catalogPlanes = new int[0];
	private final int[] orderCounts = new int[MAX_ORDER + 1];
	private boolean truncated;
	private String truncationWarning;
	private long uploadedRoomVersion = Long.MIN_VALUE;
	private long uploadedFingerprint;
	private boolean uploaded;
	private boolean warned;
	private volatile boolean closed;

	private CudaSpecularSolver(int sequenceLimit) {
		this.sequenceLimit = Math.max(1,
			Math.min(MAX_SEQUENCE_LIMIT, sequenceLimit));
	}

	public CudaSpecularSolver() {
		this(DEFAULT_SEQUENCE_LIMIT);
	}

	public static CudaSpecularSolver withSequenceLimit(int sequenceLimit) {
		return new CudaSpecularSolver(sequenceLimit);
	}

	/**
	 * Returns a solver only when {@code -Dcinema.audio.cudaSpecular=true};
	 * null otherwise, so the caller keeps using the CPU solver untouched.
	 */
	public static CudaSpecularSolver createIfEnabled() {
		if (!Boolean.parseBoolean(System.getProperty(ENABLED_PROPERTY,
			"false"))) {
			return null;
		}
		CudaSpecularSolver solver = new CudaSpecularSolver();
		if (!solver.available()) {
			solver.close();
			return null;
		}
		return solver;
	}

	/** True when the driver, shared context and rt_specular module work. */
	public static boolean available() {
		try {
			return CudaContext.ensureSpecularInitialized();
		} catch (Throwable t) {
			return false;
		}
	}

	public int sequenceLimit() {
		return sequenceLimit;
	}

	public int catalogSize() {
		return catalogSize;
	}

	public boolean truncated() {
		return truncated;
	}

	/** Null unless the sequence cap cut the catalog during the last upload. */
	public String truncationWarning() {
		return truncationWarning;
	}

	/**
	 * Uploads the room snapshot. Skipped when {@code roomVersion}, the plane
	 * count and the speaker count are unchanged, so a moving listener does not
	 * re-transfer the room. The caller must bump {@code roomVersion} whenever
	 * the geometry, materials or speakers change.
	 *
	 * @return true when the geometry is on the device
	 */
	public boolean upload(AcousticVoxelGrid grid, List<Plane> planes,
						  List<AcousticMaterial> materials,
						  List<Speaker> speakers, long roomVersion) {
		if (closed || !available() || grid == null || planes == null
			|| planes.size() < MIN_ORDER || speakers == null
			|| speakers.isEmpty()) {
			return false;
		}
		long fingerprint = fingerprint(planes, materials, speakers);
		if (uploaded && roomVersion == uploadedRoomVersion
			&& planeCount == planes.size()
			&& speakerCount == speakers.size()
			&& fingerprint == uploadedFingerprint) {
			return true;
		}
		Catalog catalog = buildCatalog(planes.size(), sequenceLimit,
			MAX_ORDER);
		int materialTotal = materials == null ? 0 : materials.size();
		CudaContext.lock();
		CudaContext.CudaDriver driver = null;
		boolean modified = false;
		try {
			if (closed) {
				return false;
			}
			CudaContext.setCurrent();
			driver = CudaContext.driver();
			modified = true;
			uploadGrid(driver, grid);
			uploadPlanes(driver, planes, materials, materialTotal);
			uploadSpeakers(driver, speakers);
			uploadCatalog(driver, catalog);
			uploadedPlanes = List.copyOf(planes);
			catalogOrders = catalog.orders;
			catalogPlanes = catalog.planes;
			catalogSize = catalog.size;
			java.util.Arrays.fill(orderCounts, 0);
			for (int i = 0; i < catalog.size; i++) {
				int order = catalog.orders[i];
				if (order >= MIN_ORDER && order <= MAX_ORDER) {
					orderCounts[order]++;
				}
			}
			truncated = catalog.truncated;
			truncationWarning = catalog.warning;
			uploadedRoomVersion = roomVersion;
			uploadedFingerprint = fingerprint;
			uploaded = true;
			if (truncated) {
				CinemaLog.warn(CinemaLog.AUDIO, "{}", truncationWarning);
			}
			return true;
		} catch (Throwable t) {
			uploaded = false;
			if (modified && driver != null) {
				releaseAll(driver);
			}
			resetUploadState();
			warn("CUDA specular upload failed: {}", t);
			return false;
		} finally {
			CudaContext.releaseCurrent();
			CudaContext.unlock();
		}
	}

	/** Convenience overload using the current error thresholds. */
	public Result solve(float listenerX, float listenerY, float listenerZ,
						int maxOrder) {
		return solve(listenerX, listenerY, listenerZ, maxOrder,
			DEFAULT_MAX_DELAY_SECONDS, DEFAULT_MIN_GAIN, 0.0f);
	}

	/**
	 * Runs the solver.
	 *
	 * @param maxOrder           highest order to evaluate (2..4)
	 * @param maxDelaySeconds    relative delay window upper bound, seconds
	 * @param minGain            gain upper-bound prune, linear
	 * @param directDelaySeconds added to every tap delay
	 * @return the tap list, or null on failure (the caller must fall back to
	 *         the CPU solver)
	 */
	public Result solve(float listenerX, float listenerY, float listenerZ,
						int maxOrder, float maxDelaySeconds, float minGain,
						float directDelaySeconds) {
		if (closed || !available() || !uploaded || speakerCount <= 0) {
			return null;
		}
		int order = Math.max(MIN_ORDER, Math.min(MAX_ORDER, maxOrder));
		int sequences = 0;
		for (int o = MIN_ORDER; o <= order; o++) {
			sequences += orderCounts[o];
		}
		if (sequences <= 0) {
			return new Result(List.of(), 0, catalogSize, truncated,
				truncationWarning, 0.0);
		}
		if (maxDelaySeconds <= 0.0f || !Float.isFinite(maxDelaySeconds)) {
			maxDelaySeconds = DEFAULT_MAX_DELAY_SECONDS;
		}
		if (!Float.isFinite(minGain)) {
			minGain = 0.0f;
		}
		minGain = Math.max(0.0f, minGain);
		if (!Float.isFinite(directDelaySeconds)) {
			directDelaySeconds = 0.0f;
		}
		long capacity = (long) sequences * speakerCount;
		boolean outputCapped = capacity > MAX_OUTPUT_TAPS;
		capacity = Math.min(capacity, MAX_OUTPUT_TAPS);
		if (outputCapped) {
			truncated = true;
			String message = "specular output cap " + MAX_OUTPUT_TAPS
				+ " taps";
			if (truncationWarning == null) {
				truncationWarning = message;
			} else if (!truncationWarning.contains(message)) {
				truncationWarning += "; " + message;
			}
		}
		if (capacity > Integer.MAX_VALUE) {
			return null;
		}
		long started = System.nanoTime();
		CudaContext.lock();
		try {
			if (closed || !uploaded) {
				return null;
			}
			CudaContext.setCurrent();
			CudaContext.CudaDriver driver = CudaContext.driver();
			ensureOutput(driver, (int) capacity);
			// Reset the atomic tap counter.
			Memory zero = new Memory(Integer.BYTES);
			zero.setInt(0, 0);
			CudaContext.check(driver.cuMemcpyHtoDV2(dOutCount, zero,
				Integer.BYTES), "cuMemcpyHtoD(outCount)");

			Memory argPlaneN = argLong(dPlaneN);
			Memory argPlaneD = argLong(dPlaneD);
			Memory argPlaneMinU = argLong(dPlaneMinU);
			Memory argPlaneMaxU = argLong(dPlaneMaxU);
			Memory argPlaneMinV = argLong(dPlaneMinV);
			Memory argPlaneMaxV = argLong(dPlaneMaxV);
			Memory argPlaneMat = argLong(dPlaneMat);
			Memory argMatAlpha = argLong(dMatAlpha);
			Memory argMatSigma = argLong(dMatSigma);
			Memory argMatCount = argInt(materialCount);
			Memory argSolid = argLong(dSolid);
			Memory argSx = argInt(sx);
			Memory argSy = argInt(sy);
			Memory argSz = argInt(sz);
			Memory argOx = argFloat(ox);
			Memory argOy = argFloat(oy);
			Memory argOz = argFloat(oz);
			Memory argLx = argFloat(listenerX);
			Memory argLy = argFloat(listenerY);
			Memory argLz = argFloat(listenerZ);
			Memory argSpPos = argLong(dSpeakers);
			Memory argSpChan = argLong(dSpeakerChannels);
			Memory argSpGain = argLong(dSpeakerGains);
			Memory argSpCount = argInt(speakerCount);
			Memory argMaxOrder = argInt(order);
			Memory argSeqOrder = argLong(dSeqOrder);
			Memory argSeqPlanes = argLong(dSeqPlanes);
			Memory argSeqCount = argInt(sequences);
			Memory argMaxDelay = argFloat(maxDelaySeconds);
			Memory argMinGain = argFloat(minGain);
			Memory argDirectDelay = argFloat(directDelaySeconds);
			Memory argMeters = argFloat(
				(float) AcousticScale.metersPerBlock());
			Memory argSpeed = argFloat(SPEED_OF_SOUND);
			Memory argOutDelay = argLong(dOutDelay);
			Memory argOutGain = argLong(dOutGain);
			Memory argOutDir = argLong(dOutDir);
			Memory argOutOrder = argLong(dOutOrder);
			Memory argOutChannel = argLong(dOutChannel);
			Memory argOutSpeaker = argLong(dOutSpeaker);
			Memory argOutSeq = argLong(dOutSeq);
			Memory argOutPoint = argLong(dOutPoint);
			Memory argOutCount = argLong(dOutCount);
			Memory argCapacity = argInt((int) capacity);
			Memory[] args = {argPlaneN, argPlaneD, argPlaneMinU, argPlaneMaxU,
				argPlaneMinV, argPlaneMaxV, argPlaneMat, argMatAlpha,
				argMatSigma, argMatCount, argSolid, argSx, argSy, argSz, argOx,
				argOy, argOz, argLx, argLy, argLz, argSpPos, argSpChan,
				argSpGain, argSpCount, argMaxOrder, argSeqOrder, argSeqPlanes,
				argSeqCount, argMaxDelay, argMinGain, argDirectDelay,
				argMeters, argSpeed, argOutDelay, argOutGain, argOutDir,
				argOutOrder, argOutChannel, argOutSpeaker, argOutSeq,
				argOutPoint, argOutCount, argCapacity};
			Memory pointers = pointerTable(args);
			int grid = (sequences + THREADS - 1) / THREADS;
			CudaContext.check(driver.cuLaunchKernel(
				CudaContext.specularFunction(), grid, 1, 1, THREADS, 1, 1, 0,
				null, pointers, null), "cuLaunchKernel(rt_specular)");
			CudaContext.check(driver.cuCtxSynchronize(),
				"cuCtxSynchronize(rt_specular)");
			Reference.reachabilityFence(args);

			Memory hCount = new Memory(Integer.BYTES);
			CudaContext.check(driver.cuMemcpyDtoHV2(hCount, dOutCount,
				Integer.BYTES), "cuMemcpyDtoH(outCount)");
			int count = Math.max(0, Math.min((int) capacity,
				hCount.getInt(0)));
			double millis = (System.nanoTime() - started) / 1.0e6;
			if (count == 0) {
				return new Result(List.of(), sequences, catalogSize,
					truncated, truncationWarning, millis);
			}
			Memory hDelay = new Memory((long) count * Float.BYTES);
			Memory hGain = new Memory((long) count * Float.BYTES);
			Memory hDir = new Memory((long) count * 3L * Float.BYTES);
			Memory hOrder = new Memory((long) count * Integer.BYTES);
			Memory hChannel = new Memory((long) count * Integer.BYTES);
			Memory hSpeaker = new Memory((long) count * Integer.BYTES);
			Memory hSeq = new Memory((long) count * Integer.BYTES);
			Memory hPoint = new Memory((long) count * 3L * Float.BYTES);
			CudaContext.check(driver.cuMemcpyDtoHV2(hDelay, dOutDelay,
				(long) count * Float.BYTES), "cuMemcpyDtoH(delay)");
			CudaContext.check(driver.cuMemcpyDtoHV2(hGain, dOutGain,
				(long) count * Float.BYTES), "cuMemcpyDtoH(gain)");
			CudaContext.check(driver.cuMemcpyDtoHV2(hDir, dOutDir,
				(long) count * 3L * Float.BYTES), "cuMemcpyDtoH(dir)");
			CudaContext.check(driver.cuMemcpyDtoHV2(hOrder, dOutOrder,
				(long) count * Integer.BYTES), "cuMemcpyDtoH(order)");
			CudaContext.check(driver.cuMemcpyDtoHV2(hChannel, dOutChannel,
				(long) count * Integer.BYTES), "cuMemcpyDtoH(channel)");
			CudaContext.check(driver.cuMemcpyDtoHV2(hSpeaker, dOutSpeaker,
				(long) count * Integer.BYTES), "cuMemcpyDtoH(speaker)");
			CudaContext.check(driver.cuMemcpyDtoHV2(hSeq, dOutSeq,
				(long) count * Integer.BYTES), "cuMemcpyDtoH(seq)");
			CudaContext.check(driver.cuMemcpyDtoHV2(hPoint, dOutPoint,
				(long) count * 3L * Float.BYTES), "cuMemcpyDtoH(point)");
			float[] delays = hDelay.getFloatArray(0, count);
			float[] gains = hGain.getFloatArray(0, count);
			float[] dirs = hDir.getFloatArray(0, count * 3);
			int[] orders = hOrder.getIntArray(0, count);
			int[] channels = hChannel.getIntArray(0, count);
			int[] speakerIds = hSpeaker.getIntArray(0, count);
			int[] seqs = hSeq.getIntArray(0, count);
			float[] points = hPoint.getFloatArray(0, count * 3);
			List<Tap> taps = new ArrayList<>(count);
			for (int i = 0; i < count; i++) {
				taps.add(new Tap(channels[i], speakerIds[i], delays[i],
					dirs[i * 3], dirs[i * 3 + 1], dirs[i * 3 + 2],
					gains[i], orders[i], seqs[i], points[i * 3],
					points[i * 3 + 1], points[i * 3 + 2]));
			}
			taps.sort(TAP_ORDER);
			return new Result(taps, sequences, catalogSize, truncated,
				truncationWarning, millis);
		} catch (Throwable t) {
			warn("CUDA specular solve failed: {}", t);
			return null;
		} finally {
			CudaContext.releaseCurrent();
			CudaContext.unlock();
		}
	}

	private static final Comparator<Tap> TAP_ORDER =
		Comparator.comparingInt(Tap::channel)
			.thenComparingInt(Tap::speaker)
			.thenComparingInt(Tap::order)
			.thenComparingDouble(Tap::delaySeconds)
			.thenComparingInt(Tap::sequence);

	/** Catalog plane indices for one sequence, or an empty array. */
	public int[] sequencePlanes(int sequence) {
		if (sequence < 0 || sequence >= catalogSize) {
			return new int[0];
		}
		int order = catalogOrders[sequence];
		int[] planes = new int[order];
		System.arraycopy(catalogPlanes, sequence * SEQ_STRIDE, planes, 0,
			order);
		return planes;
	}

	/** CPU-style path key ({@code X+1000>Z-9000}) for one sequence. */
	public String sequenceKey(int sequence) {
		if (sequence < 0 || sequence >= catalogSize) {
			return "";
		}
		int order = catalogOrders[sequence];
		StringBuilder builder = new StringBuilder();
		for (int i = 0; i < order; i++) {
			if (i > 0) {
				builder.append('>');
			}
			builder.append(planeKey(
				catalogPlanes[sequence * SEQ_STRIDE + i]));
		}
		return builder.toString();
	}

	/** Mirrors {@code MirrorPlane.key()} for an uploaded plane. */
	public String planeKey(int index) {
		if (index < 0 || index >= uploadedPlanes.size()) {
			return "";
		}
		Plane plane = uploadedPlanes.get(index);
		float nx = plane.nx();
		float ny = plane.ny();
		float nz = plane.nz();
		String axis;
		double coordinate;
		if (Math.abs(nx) >= Math.abs(ny) && Math.abs(nx) >= Math.abs(nz)) {
			axis = "X";
			coordinate = plane.d() / nx;
		} else if (Math.abs(ny) >= Math.abs(nz)) {
			axis = "Y";
			coordinate = plane.d() / ny;
		} else {
			axis = "Z";
			coordinate = plane.d() / nz;
		}
		boolean positive = (axis.equals("X") ? nx : axis.equals("Y") ? ny : nz)
			> 0.0f;
		long milliBlocks = Math.round(coordinate * 1000.0);
		return axis + (positive ? "+" : "-") + milliBlocks;
	}

	private void uploadGrid(CudaContext.CudaDriver driver,
							AcousticVoxelGrid grid) {
		int cells = grid.cellCount();
		if (dSolid == 0 || cells > gridCells) {
			CudaContext.freeQuietly(driver, dSolid);
			dSolid = 0;
			dSolid = alloc(driver, cells);
			gridCells = cells;
		}
		Memory hSolid = new Memory(cells);
		hSolid.write(0, grid.solid, 0, cells);
		CudaContext.check(driver.cuMemcpyHtoDV2(dSolid, hSolid, cells),
			"cuMemcpyHtoD(specular solid)");
		sx = grid.sizeX;
		sy = grid.sizeY;
		sz = grid.sizeZ;
		ox = grid.originX;
		oy = grid.originY;
		oz = grid.originZ;
	}

	private void uploadPlanes(CudaContext.CudaDriver driver,
							  List<Plane> planes,
							  List<AcousticMaterial> materials,
							  int materialTotal) {
		int count = planes.size();
		if (dPlaneN == 0 || count > planeCapacity) {
			freePlanes(driver);
			planeCapacity = Math.max(8, count);
			dPlaneN = alloc(driver, (long) planeCapacity * 3L * Float.BYTES);
			dPlaneD = alloc(driver, (long) planeCapacity * Float.BYTES);
			dPlaneMinU = alloc(driver,
				(long) planeCapacity * Float.BYTES);
			dPlaneMaxU = alloc(driver,
				(long) planeCapacity * Float.BYTES);
			dPlaneMinV = alloc(driver,
				(long) planeCapacity * Float.BYTES);
			dPlaneMaxV = alloc(driver,
				(long) planeCapacity * Float.BYTES);
			dPlaneMat = alloc(driver,
				(long) planeCapacity * Integer.BYTES);
		}
		Memory hN = new Memory((long) count * 3L * Float.BYTES);
		Memory hD = new Memory((long) count * Float.BYTES);
		Memory hMinU = new Memory((long) count * Float.BYTES);
		Memory hMaxU = new Memory((long) count * Float.BYTES);
		Memory hMinV = new Memory((long) count * Float.BYTES);
		Memory hMaxV = new Memory((long) count * Float.BYTES);
		Memory hMat = new Memory((long) count * Integer.BYTES);
		for (int i = 0; i < count; i++) {
			Plane plane = planes.get(i);
			hN.setFloat((long) i * 3L * Float.BYTES, plane.nx());
			hN.setFloat(((long) i * 3L + 1L) * Float.BYTES, plane.ny());
			hN.setFloat(((long) i * 3L + 2L) * Float.BYTES, plane.nz());
			hD.setFloat((long) i * Float.BYTES, plane.d());
			hMinU.setFloat((long) i * Float.BYTES, plane.minU());
			hMaxU.setFloat((long) i * Float.BYTES, plane.maxU());
			hMinV.setFloat((long) i * Float.BYTES, plane.minV());
			hMaxV.setFloat((long) i * Float.BYTES, plane.maxV());
			hMat.setInt((long) i * Integer.BYTES, plane.materialIndex());
		}
		CudaContext.check(driver.cuMemcpyHtoDV2(dPlaneN, hN,
			(long) count * 3L * Float.BYTES), "cuMemcpyHtoD(planeN)");
		CudaContext.check(driver.cuMemcpyHtoDV2(dPlaneD, hD,
			(long) count * Float.BYTES), "cuMemcpyHtoD(planeD)");
		CudaContext.check(driver.cuMemcpyHtoDV2(dPlaneMinU, hMinU,
			(long) count * Float.BYTES), "cuMemcpyHtoD(planeMinU)");
		CudaContext.check(driver.cuMemcpyHtoDV2(dPlaneMaxU, hMaxU,
			(long) count * Float.BYTES), "cuMemcpyHtoD(planeMaxU)");
		CudaContext.check(driver.cuMemcpyHtoDV2(dPlaneMinV, hMinV,
			(long) count * Float.BYTES), "cuMemcpyHtoD(planeMinV)");
		CudaContext.check(driver.cuMemcpyHtoDV2(dPlaneMaxV, hMaxV,
			(long) count * Float.BYTES), "cuMemcpyHtoD(planeMaxV)");
		CudaContext.check(driver.cuMemcpyHtoDV2(dPlaneMat, hMat,
			(long) count * Integer.BYTES), "cuMemcpyHtoD(planeMat)");
		planeCount = count;

		if (dMatAlpha == 0 || materialTotal > materialCapacity) {
			CudaContext.freeQuietly(driver, dMatAlpha);
			dMatAlpha = 0;
			CudaContext.freeQuietly(driver, dMatSigma);
			dMatSigma = 0;
			materialCapacity = Math.max(4, materialTotal);
			dMatAlpha = alloc(driver,
				(long) materialCapacity * Float.BYTES);
			dMatSigma = alloc(driver,
				(long) materialCapacity * Float.BYTES);
		}
		if (materialTotal > 0) {
			Memory hAlpha = new Memory((long) materialTotal * Float.BYTES);
			Memory hSigma = new Memory((long) materialTotal * Float.BYTES);
			for (int i = 0; i < materialTotal; i++) {
				AcousticMaterial material = materials.get(i);
				hAlpha.setFloat((long) i * Float.BYTES,
					(float) material.mid());
				hSigma.setFloat((long) i * Float.BYTES,
					(float) material.scatteringMid());
			}
			CudaContext.check(driver.cuMemcpyHtoDV2(dMatAlpha, hAlpha,
				(long) materialTotal * Float.BYTES),
				"cuMemcpyHtoD(matAlpha)");
			CudaContext.check(driver.cuMemcpyHtoDV2(dMatSigma, hSigma,
				(long) materialTotal * Float.BYTES),
				"cuMemcpyHtoD(matSigma)");
		}
		materialCount = materialTotal;
	}

	private void uploadSpeakers(CudaContext.CudaDriver driver,
								List<Speaker> speakers) {
		int count = speakers.size();
		if (dSpeakers == 0 || count > speakerCapacity) {
			freeSpeakers(driver);
			speakerCapacity = Math.max(8, count);
			dSpeakers = alloc(driver,
				(long) speakerCapacity * 3L * Float.BYTES);
			dSpeakerChannels = alloc(driver,
				(long) speakerCapacity * Integer.BYTES);
			dSpeakerGains = alloc(driver,
				(long) speakerCapacity * Float.BYTES);
		}
		Memory hPos = new Memory((long) count * 3L * Float.BYTES);
		Memory hChan = new Memory((long) count * Integer.BYTES);
		Memory hGain = new Memory((long) count * Float.BYTES);
		for (int i = 0; i < count; i++) {
			Speaker speaker = speakers.get(i);
			hPos.setFloat((long) i * 3L * Float.BYTES, speaker.x());
			hPos.setFloat(((long) i * 3L + 1L) * Float.BYTES, speaker.y());
			hPos.setFloat(((long) i * 3L + 2L) * Float.BYTES, speaker.z());
			hChan.setInt((long) i * Integer.BYTES, speaker.channel());
			hGain.setFloat((long) i * Float.BYTES, speaker.gain());
		}
		CudaContext.check(driver.cuMemcpyHtoDV2(dSpeakers, hPos,
			(long) count * 3L * Float.BYTES), "cuMemcpyHtoD(spPos)");
		CudaContext.check(driver.cuMemcpyHtoDV2(dSpeakerChannels, hChan,
			(long) count * Integer.BYTES), "cuMemcpyHtoD(spChan)");
		CudaContext.check(driver.cuMemcpyHtoDV2(dSpeakerGains, hGain,
			(long) count * Float.BYTES), "cuMemcpyHtoD(spGain)");
		speakerCount = count;
	}

	private void uploadCatalog(CudaContext.CudaDriver driver,
							   Catalog catalog) {
		int count = catalog.size;
		if (dSeqOrder == 0 || count > catalogCapacity) {
			CudaContext.freeQuietly(driver, dSeqOrder);
			dSeqOrder = 0;
			CudaContext.freeQuietly(driver, dSeqPlanes);
			dSeqPlanes = 0;
			catalogCapacity = Math.max(16, count);
			dSeqOrder = alloc(driver,
				(long) catalogCapacity * Integer.BYTES);
			dSeqPlanes = alloc(driver,
				(long) catalogCapacity * SEQ_STRIDE * Integer.BYTES);
		}
		if (count <= 0) {
			return;
		}
		Memory hOrder = new Memory((long) count * Integer.BYTES);
		hOrder.write(0, catalog.orders, 0, count);
		Memory hPlanes = new Memory(
			(long) count * SEQ_STRIDE * Integer.BYTES);
		hPlanes.write(0, catalog.planes, 0, count * SEQ_STRIDE);
		CudaContext.check(driver.cuMemcpyHtoDV2(dSeqOrder, hOrder,
			(long) count * Integer.BYTES), "cuMemcpyHtoD(seqOrder)");
		CudaContext.check(driver.cuMemcpyHtoDV2(dSeqPlanes, hPlanes,
			(long) count * SEQ_STRIDE * Integer.BYTES),
			"cuMemcpyHtoD(seqPlanes)");
	}

	private void ensureOutput(CudaContext.CudaDriver driver, int capacity) {
		if (dOutDelay != 0 && capacity <= outCapacity) {
			return;
		}
		freeOutput(driver);
		long delay = 0;
		long gain = 0;
		long dir = 0;
		long order = 0;
		long channel = 0;
		long speaker = 0;
		long seq = 0;
		long point = 0;
		long count = 0;
		try {
			delay = alloc(driver, (long) capacity * Float.BYTES);
			gain = alloc(driver, (long) capacity * Float.BYTES);
			dir = alloc(driver, (long) capacity * 3L * Float.BYTES);
			order = alloc(driver, (long) capacity * Integer.BYTES);
			channel = alloc(driver, (long) capacity * Integer.BYTES);
			speaker = alloc(driver, (long) capacity * Integer.BYTES);
			seq = alloc(driver, (long) capacity * Integer.BYTES);
			point = alloc(driver, (long) capacity * 3L * Float.BYTES);
			count = alloc(driver, Integer.BYTES);
		} catch (RuntimeException | Error t) {
			CudaContext.freeQuietly(driver, delay);
			CudaContext.freeQuietly(driver, gain);
			CudaContext.freeQuietly(driver, dir);
			CudaContext.freeQuietly(driver, order);
			CudaContext.freeQuietly(driver, channel);
			CudaContext.freeQuietly(driver, speaker);
			CudaContext.freeQuietly(driver, seq);
			CudaContext.freeQuietly(driver, point);
			CudaContext.freeQuietly(driver, count);
			throw t;
		}
		dOutDelay = delay;
		dOutGain = gain;
		dOutDir = dir;
		dOutOrder = order;
		dOutChannel = channel;
		dOutSpeaker = speaker;
		dOutSeq = seq;
		dOutPoint = point;
		dOutCount = count;
		outCapacity = capacity;
	}

	private static long alloc(CudaContext.CudaDriver driver, long bytes) {
		com.sun.jna.ptr.LongByReference reference =
			new com.sun.jna.ptr.LongByReference();
		CudaContext.check(driver.cuMemAllocV2(reference, Math.max(1, bytes)),
			"cuMemAlloc(" + bytes + ")");
		return reference.getValue();
	}

	private static Memory argLong(long value) {
		Memory memory = new Memory(Long.BYTES);
		memory.setLong(0, value);
		return memory;
	}

	private static Memory argInt(int value) {
		Memory memory = new Memory(Integer.BYTES);
		memory.setInt(0, value);
		return memory;
	}

	private static Memory argFloat(float value) {
		Memory memory = new Memory(Float.BYTES);
		memory.setFloat(0, value);
		return memory;
	}

	private static Memory pointerTable(Memory[] args) {
		int pointerSize = Native.POINTER_SIZE;
		Memory pointers = new Memory((long) pointerSize * args.length);
		for (int i = 0; i < args.length; i++) {
			pointers.setPointer((long) pointerSize * i, args[i]);
		}
		return pointers;
	}

	private void warn(String message, Throwable error) {
		if (warned) {
			return;
		}
		warned = true;
		CinemaLog.warn(CinemaLog.AUDIO, message, error.toString());
	}

	private void freePlanes(CudaContext.CudaDriver driver) {
		dPlaneN = free(driver, dPlaneN);
		dPlaneD = free(driver, dPlaneD);
		dPlaneMinU = free(driver, dPlaneMinU);
		dPlaneMaxU = free(driver, dPlaneMaxU);
		dPlaneMinV = free(driver, dPlaneMinV);
		dPlaneMaxV = free(driver, dPlaneMaxV);
		dPlaneMat = free(driver, dPlaneMat);
		planeCapacity = 0;
	}

	private void freeSpeakers(CudaContext.CudaDriver driver) {
		dSpeakers = free(driver, dSpeakers);
		dSpeakerChannels = free(driver, dSpeakerChannels);
		dSpeakerGains = free(driver, dSpeakerGains);
		speakerCapacity = 0;
	}

	private void freeOutput(CudaContext.CudaDriver driver) {
		dOutDelay = free(driver, dOutDelay);
		dOutGain = free(driver, dOutGain);
		dOutDir = free(driver, dOutDir);
		dOutOrder = free(driver, dOutOrder);
		dOutChannel = free(driver, dOutChannel);
		dOutSpeaker = free(driver, dOutSpeaker);
		dOutSeq = free(driver, dOutSeq);
		dOutPoint = free(driver, dOutPoint);
		dOutCount = free(driver, dOutCount);
		outCapacity = 0;
	}

	private static long free(CudaContext.CudaDriver driver, long pointer) {
		CudaContext.freeQuietly(driver, pointer);
		return 0;
	}

	private void releaseAll(CudaContext.CudaDriver driver) {
		CudaContext.freeQuietly(driver, dSolid);
		dSolid = 0;
		gridCells = 0;
		sx = 0;
		sy = 0;
		sz = 0;
		ox = 0.0f;
		oy = 0.0f;
		oz = 0.0f;
		freePlanes(driver);
		CudaContext.freeQuietly(driver, dMatAlpha);
		dMatAlpha = 0;
		CudaContext.freeQuietly(driver, dMatSigma);
		dMatSigma = 0;
		materialCapacity = 0;
		freeSpeakers(driver);
		CudaContext.freeQuietly(driver, dSeqOrder);
		dSeqOrder = 0;
		CudaContext.freeQuietly(driver, dSeqPlanes);
		dSeqPlanes = 0;
		catalogCapacity = 0;
		freeOutput(driver);
	}

	private void resetUploadState() {
		uploaded = false;
		uploadedRoomVersion = Long.MIN_VALUE;
		uploadedFingerprint = 0L;
		uploadedPlanes = List.of();
		catalogOrders = new int[0];
		catalogPlanes = new int[0];
		catalogSize = 0;
		planeCount = 0;
		materialCount = 0;
		speakerCount = 0;
		java.util.Arrays.fill(orderCounts, 0);
		truncated = false;
		truncationWarning = null;
	}

	@Override
	public void close() {
		if (closed) {
			return;
		}
		closed = true;
		if (!available()) {
			resetUploadState();
			return;
		}
		CudaContext.lock();
		try {
			CudaContext.setCurrent();
			CudaContext.CudaDriver driver = CudaContext.driver();
			releaseAll(driver);
			resetUploadState();
		} catch (Throwable t) {
			CinemaLog.warn(CinemaLog.AUDIO,
				"CUDA specular close failed: {}", t.toString());
		} finally {
			CudaContext.releaseCurrent();
			CudaContext.unlock();
		}
	}

	private static final class Catalog {
		private final int[] orders;
		private final int[] planes;
		private final int size;
		private final boolean truncated;
		private final String warning;

		private Catalog(int[] orders, int[] planes, int size,
						boolean truncated, String warning) {
			this.orders = orders;
			this.planes = planes;
			this.size = size;
			this.truncated = truncated;
			this.warning = warning;
		}
	}

	/**
	 * Order-major enumeration (2, then 3, then 4), so the first N rows are
	 * always a whole-order prefix. That lets a solve for a lower max order
	 * launch only the prefix without rebuilding the catalog.
	 */
	/**
	 * Content hash of everything that affects the uploaded specular catalog:
	 * plane geometry, complete material reflection data (not just names) and
	 * speaker layout. It is deterministic and independent of object identity.
	 */
	static long fingerprint(List<Plane> planes,
							List<AcousticMaterial> materials,
							List<Speaker> speakers) {
		long hash = 1125899906842597L;
		hash = 31L * hash + (planes == null ? -1 : planes.size());
		if (planes != null) {
			for (Plane plane : planes) {
				if (plane == null) {
					hash = 31L * hash + 0x9E3779B97F4A7C15L;
					continue;
				}
				hash = 31L * hash + Float.floatToIntBits(plane.nx());
				hash = 31L * hash + Float.floatToIntBits(plane.ny());
				hash = 31L * hash + Float.floatToIntBits(plane.nz());
				hash = 31L * hash + Float.floatToIntBits(plane.d());
				hash = 31L * hash + Float.floatToIntBits(plane.minU());
				hash = 31L * hash + Float.floatToIntBits(plane.maxU());
				hash = 31L * hash + Float.floatToIntBits(plane.minV());
				hash = 31L * hash + Float.floatToIntBits(plane.maxV());
				hash = 31L * hash + plane.materialIndex();
			}
		}
		hash = 31L * hash + (materials == null ? -1 : materials.size());
		if (materials != null) {
			for (AcousticMaterial material : materials) {
				if (material == null) {
					hash = 31L * hash + 0x9E3779B97F4A7C15L;
					continue;
				}
				hash = mixString(hash, material.name());
				hash = 31L * hash + Double.doubleToLongBits(material.low());
				hash = 31L * hash + Double.doubleToLongBits(material.mid());
				hash = 31L * hash + Double.doubleToLongBits(material.high());
				hash = 31L * hash
					+ Double.doubleToLongBits(material.scatteringLow());
				hash = 31L * hash
					+ Double.doubleToLongBits(material.scatteringMid());
				hash = 31L * hash
					+ Double.doubleToLongBits(material.scatteringHigh());
			}
		}
		hash = 31L * hash + (speakers == null ? -1 : speakers.size());
		if (speakers != null) {
			for (Speaker speaker : speakers) {
				if (speaker == null) {
					hash = 31L * hash + 0x9E3779B97F4A7C15L;
					continue;
				}
				hash = 31L * hash + Float.floatToIntBits(speaker.x());
				hash = 31L * hash + Float.floatToIntBits(speaker.y());
				hash = 31L * hash + Float.floatToIntBits(speaker.z());
				hash = 31L * hash + speaker.channel();
				hash = 31L * hash + Float.floatToIntBits(speaker.gain());
			}
		}
		return hash;
	}

	private static long mixString(long hash, String value) {
		if (value == null) {
			return 31L * hash + 0x9E3779B97F4A7C15L;
		}
		long mixed = hash ^ value.length();
		for (int i = 0; i < value.length(); i++) {
			mixed ^= value.charAt(i);
			mixed *= 0x100000001B3L;
		}
		return mixed;
	}

	private static Catalog buildCatalog(int planeCount, int limit,
										int maxOrder) {
		int capacity = Math.max(1, limit);
		int[] orders = new int[capacity];
		int[] planes = new int[capacity * SEQ_STRIDE];
		int[] path = new int[Math.max(1, maxOrder)];
		int[] state = {0, 0}; // size, truncatedOrder
		boolean cut = false;
		for (int order = MIN_ORDER; order <= maxOrder && !cut; order++) {
			cut = !enumerate(orders, planes, path, 0, order, planeCount,
				capacity, state);
		}
		int size = state[0];
		boolean truncated = state[1] != 0;
		String warning = truncated
			? "CUDA specular sequence cap " + limit + " reached at order "
				+ state[1] + " (planes=" + planeCount + "); catalog truncated"
			: null;
		return new Catalog(orders, planes, size, truncated, warning);
	}

	private static boolean enumerate(int[] orders, int[] planes, int[] path,
									 int depth, int order, int planeCount,
									 int limit, int[] state) {
		if (depth == order) {
			if (state[0] >= limit) {
				state[1] = order;
				return false;
			}
			int slot = state[0]++;
			orders[slot] = order;
			System.arraycopy(path, 0, planes, slot * SEQ_STRIDE, order);
			return true;
		}
		for (int plane = 0; plane < planeCount; plane++) {
			if (depth > 0 && path[depth - 1] == plane) {
				continue;
			}
			path[depth] = plane;
			if (!enumerate(orders, planes, path, depth + 1, order,
				planeCount, limit, state)) {
				return false;
			}
		}
		return true;
	}
}
