package com.example.cinema.client.media.audio.dsp;

import com.example.cinema.CinemaLog;
import com.example.cinema.client.media.audio.acoustics.geometry.AcousticVoxelGrid;
import com.sun.jna.Memory;
import com.sun.jna.Native;

import java.util.List;
import java.lang.ref.Reference;

/**
 * CUDA port of the listener-centered voxel ray tracer used for the order-3/4
 * late field.
 *
 * <p>Each pass launches one kernel over a Fibonacci sphere; the per-pass
 * {@code rayOffset} rotates that sphere, so several passes can be accumulated
 * without an RNG. The kernel writes one record per (ray, bounce). Only the
 * diffuse lobe is evaluated:
 * at every wall hit the kernel performs next-event estimation against the
 * speakers, so a record carries the channel power of that hit. The exact image
 * solver keeps owning the specular part, so the two never double count.
 *
 * <p>The geometry stays on the device and is re-uploaded only when the room
 * version changes. Results are plain data, so the caller can accumulate them
 * over several passes ({@code RtLateFieldBins}) without touching the GPU again.
 */
public final class CudaRayTracer implements AutoCloseable {
	/** One speaker target for next-event estimation. */
	public record Speaker(float x, float y, float z, int channel, float gain) {
	}

	/**
	 * One hit. {@code channel}/{@code gain} are the strongest channel, kept as
	 * a diagnostic convenience only; production folding walks all six entries
	 * of {@link #channelGains()} with the matching {@link #channelDelays()}.
	 * {@code channelDelay} is the full listener -> hit -> speaker flight time,
	 * so it already contains the last NEE segment. {@code delaySeconds} is the
	 * travelled path up to the hit (diagnostics). {@code bands} is the
	 * eight-band spectral tilt of the path relative to its scalar coefficient,
	 * or {@code null} when the tracer ran without band data. Per-speaker arrays
	 * preserve the physical speaker identity and its exact full-path delay;
	 * {@code hitX/Y/Z} is the last reflection point in world space.
	 */
	public record Hit(float delaySeconds, float dirX, float dirY, float dirZ,
					  float energy, int channel, float gain, int order,
					  float high, int material, float[] channelGains,
					  float[] channelDelays, float[] bands,
					  float hitX, float hitY, float hitZ,
					  float[] speakerGains, float[] speakerDelays) {

		public Hit {
			bands = bands == null ? null : bands.clone();
			speakerGains = speakerGains == null ? new float[0]
				: speakerGains.clone();
			speakerDelays = speakerDelays == null ? new float[0]
				: speakerDelays.clone();
		}

		/** Record without per-band or per-speaker data. */
		public Hit(float delaySeconds, float dirX, float dirY, float dirZ,
				   float energy, int channel, float gain, int order,
				   float high, int material, float[] channelGains,
				   float[] channelDelays) {
			this(delaySeconds, dirX, dirY, dirZ, energy, channel, gain, order,
				high, material, channelGains, channelDelays, null,
				0.0f, 0.0f, 0.0f, null, null);
		}

		/** Record with band data but without per-speaker data. */
		public Hit(float delaySeconds, float dirX, float dirY, float dirZ,
				   float energy, int channel, float gain, int order,
				   float high, int material, float[] channelGains,
				   float[] channelDelays, float[] bands) {
			this(delaySeconds, dirX, dirY, dirZ, energy, channel, gain, order,
				high, material, channelGains, channelDelays, bands,
				0.0f, 0.0f, 0.0f, null, null);
		}

		/** Legacy single-channel record: the winner doubles as the only channel. */
		public Hit(float delaySeconds, float dirX, float dirY, float dirZ,
				   float energy, int channel, float gain, int order,
				   float high, int material) {
			this(delaySeconds, dirX, dirY, dirZ, energy, channel, gain, order,
				high, material, null, null, null, 0.0f, 0.0f, 0.0f,
				null, null);
		}

		/** Amplitude of one speaker channel, 0 when this hit fed no such channel. */
		public float channelGain(int channel) {
			if (channel < 0 || channel >= 6) {
				return 0.0f;
			}
			if (channelGains == null) {
				return channel == this.channel ? gain : 0.0f;
			}
			return channelGains[channel];
		}

		/** Full listener -> hit -> speaker flight time for one channel. */
		public float channelDelay(int channel) {
			if (channel < 0 || channel >= 6) {
				return delaySeconds;
			}
			if (channelDelays == null) {
				return delaySeconds;
			}
			return channelDelays[channel];
		}

		/** Relative six-band gain, 1.0 when this hit carries no band data. */
		public float bandGain(int band) {
			if (bands == null || band < 0 || band >= bands.length) {
				return 1.0f;
			}
			return bands[band];
		}

		/** True when the tracer emitted per-physical-speaker data. */
		public boolean hasSpeakerData() {
			return speakerGains.length > 0;
		}

		/** Amplitude this hit fed to one physical speaker, 0 when absent. */
		public float speakerGain(int speaker) {
			if (speaker < 0 || speaker >= speakerGains.length) {
				return 0.0f;
			}
			return speakerGains[speaker];
		}

		/** Full listener -> hit -> speaker flight time for one speaker. */
		public float speakerDelay(int speaker) {
			if (speaker < 0 || speaker >= speakerDelays.length) {
				return delaySeconds;
			}
			return speakerDelays[speaker];
		}
	}

	private static final int THREADS = 128;
	private static final float SPEED_OF_SOUND = 343.0f;
	/**
	 * Production amplitude normalization: sqrt(4*pi/rays), i.e. the energy
	 * weight 4*pi/rays. A listener-centred ray sample stands for 4*pi/rays of
	 * solid angle, which is what the discrete image taps also integrate over.
	 */
	public static final int NORM_FOUR_PI_OVER_RAYS = 0;
	/** Measurement only: 1/rays. */
	public static final int NORM_INV_RAYS = 1;
	/** Measurement only: no normalization (amplitude 1). */
	public static final int NORM_UNITY = 2;
	/** First reflection order production lets next-event estimation feed. */
	public static final int DEFAULT_MIN_ORDER = 3;
	/** EDR delay bins covering the 2.56 s late-field window. */
	public static final int EDR_TIME_BINS = 32;
	public static final float EDR_BIN_SECONDS = 0.080f;
	/** Flat EDR layout: channel x timeBin x band. */
	public static final int EDR_VALUES = 6 * EDR_TIME_BINS
		* HighFrequencyBands.COUNT;

	/** One trace pass: the per-hit records plus the GPU EDR grid. */
	public record TraceResult(Hit[] hits, float[] edr) {
		public TraceResult {
			hits = hits == null ? new Hit[0] : hits;
			edr = edr == null ? new float[EDR_VALUES] : edr;
		}
	}

	private long dSolid;
	private long dReflect;
	private long dScatter;
	private long dHigh;
	private long dMaterialGrid;
	private long dMatBand;
	private long dMaterialOut;
	private long dDelay;
	private long dDir;
	private long dEnergy;
	private long dChan;
	private long dChanDelay;
	private long dHighOut;
	private long dOutBands;
	private long dHit;
	private long dSpk;
	private long dSpkDelay;
	private long dAirAlpha;
	private long dEdr;
	private long dSpeakers;
	private long dSpeakerChannels;
	private long dSpeakerGains;
	private int gridCells;
	private int matBandCount;
	private int speakerCapacity;
	private int speakerOutStride;
	private int outSlots;
	private int sx;
	private int sy;
	private int sz;
	private float ox;
	private float oy;
	private float oz;
	private boolean warned;
	private volatile boolean closed;

	/** True when the driver, context and RT module are all usable. */
	public static boolean available() {
		try {
			return CudaContext.ensureRtInitialized();
		} catch (Throwable t) {
			return false;
		}
	}

	/** Uploads the voxel occupancy, reflectivity and scattering grids. */
	public void upload(AcousticVoxelGrid grid) {
		if (grid == null || closed || !available()) {
			return;
		}
		int cells = grid.cellCount();
		CudaContext.lock();
		try {
			if (closed) {
				return;
			}
			CudaContext.setCurrent();
			CudaContext.CudaDriver driver = CudaContext.driver();
			boolean modified = false;
			try {
				if (dSolid == 0 || cells > gridCells) {
					freeGrid(driver);
					modified = true;
					dSolid = alloc(driver, cells);
					dReflect = alloc(driver, (long) cells * Float.BYTES);
					dScatter = alloc(driver, (long) cells * Float.BYTES);
					dHigh = alloc(driver, (long) cells * Float.BYTES);
					dMaterialGrid = alloc(driver, (long) cells * Integer.BYTES);
					gridCells = cells;
				} else {
					modified = true;
				}
				Memory hSolid = new Memory(cells);
				hSolid.write(0, grid.solid, 0, cells);
				CudaContext.check(driver.cuMemcpyHtoDV2(dSolid, hSolid, cells),
					"cuMemcpyHtoD(solid)");
				Memory hReflect = new Memory((long) cells * Float.BYTES);
				hReflect.write(0, grid.reflect, 0, cells);
				CudaContext.check(driver.cuMemcpyHtoDV2(dReflect, hReflect,
					(long) cells * Float.BYTES), "cuMemcpyHtoD(reflect)");
				Memory hScatter = new Memory((long) cells * Float.BYTES);
				hScatter.write(0, grid.scatter, 0, cells);
				CudaContext.check(driver.cuMemcpyHtoDV2(dScatter, hScatter,
					(long) cells * Float.BYTES), "cuMemcpyHtoD(scatter)");
				Memory hHigh = new Memory((long) cells * Float.BYTES);
				hHigh.write(0, grid.high, 0, cells);
				CudaContext.check(driver.cuMemcpyHtoDV2(dHigh, hHigh,
					(long) cells * Float.BYTES), "cuMemcpyHtoD(high)");
				Memory hMaterial = new Memory((long) cells * Integer.BYTES);
				hMaterial.write(0, grid.materialId, 0, cells);
				CudaContext.check(driver.cuMemcpyHtoDV2(dMaterialGrid, hMaterial,
					(long) cells * Integer.BYTES),
					"cuMemcpyHtoD(material)");
				uploadMaterialBands(driver, grid);
				this.sx = grid.sizeX;
				this.sy = grid.sizeY;
				this.sz = grid.sizeZ;
				this.ox = grid.originX;
				this.oy = grid.originY;
				this.oz = grid.originZ;
			} catch (RuntimeException | Error t) {
				if (modified) {
					freeGrid(driver);
				}
				throw t;
			}
		} finally {
			CudaContext.releaseCurrent();
			CudaContext.unlock();
		}
	}

	/** True after a grid has been uploaded. */
	public boolean hasGrid() {
		return dSolid != 0;
	}

	/**
	 * Uploads the per-material six-band reflection table. Keeping it per
	 * material instead of per cell avoids a 6x voxel array; the kernel looks it
	 * up with the cell's material id and falls back to the scalar reflection
	 * when the id is invalid.
	 */
	private void uploadMaterialBands(CudaContext.CudaDriver driver,
									 AcousticVoxelGrid grid) {
		if (dMatBand != 0) {
			CudaContext.freeQuietly(driver, dMatBand);
			dMatBand = 0;
		}
		matBandCount = 0;
		int count = grid.materials == null ? 0 : grid.materials.size();
		if (count <= 0) {
			return;
		}
		long floats = (long) count * HighFrequencyBands.COUNT;
		dMatBand = alloc(driver, floats * Float.BYTES);
		Memory table = new Memory(floats * Float.BYTES);
		for (int material = 0; material < count; material++) {
			float[] gains = HighFrequencyBands.materialGains(
				grid.materials.get(material));
			for (int band = 0; band < HighFrequencyBands.COUNT; band++) {
				table.setFloat((material * (long) HighFrequencyBands.COUNT
					+ band) * Float.BYTES, gains[band]);
			}
		}
		CudaContext.check(driver.cuMemcpyHtoDV2(dMatBand, table,
			floats * Float.BYTES), "cuMemcpyHtoD(matBand)");
		matBandCount = count;
	}

	/**
	 * Traces {@code rays} directions from the listener and returns
	 * {@code rays * bounces} records. Hits that reached no speaker have
	 * {@code channel == -1} and {@code gain == 0}.
	 *
	 * @param maxDistanceMeters longest segment per bounce, in real metres
	 */
	public Hit[] trace(float listenerX, float listenerY, float listenerZ,
					   int rays, int bounces, float maxDistanceMeters,
					   float metersPerBlock, List<Speaker> speakers) {
		return trace(listenerX, listenerY, listenerZ, rays, bounces,
			maxDistanceMeters, metersPerBlock, speakers, 0.0f,
			DEFAULT_MIN_ORDER);
	}

	/**
	 * Same as {@link #trace(float, float, float, int, int, float, float, List)}
	 * but with a per-pass rotation of the Fibonacci sphere.
	 *
	 * <p>{@code rayOffset} is a phase in {@code [0,1)} that rotates the spiral
	 * and shifts the z lattice by less than half a step. Offset {@code 0}
	 * reproduces the base set exactly; advancing it by the golden ratio every
	 * pass yields a low-discrepancy sequence of ray sets, so accumulating
	 * several passes averages the same field instead of the same noise.
	 */
	public Hit[] trace(float listenerX, float listenerY, float listenerZ,
					   int rays, int bounces, float maxDistanceMeters,
					   float metersPerBlock, List<Speaker> speakers,
					   float rayOffset) {
		return trace(listenerX, listenerY, listenerZ, rays, bounces,
			maxDistanceMeters, metersPerBlock, speakers, rayOffset,
			DEFAULT_MIN_ORDER);
	}

	/**
	 * Same as {@link #trace(float, float, float, int, int, float, float, List,
	 * float)} but with an explicit next-event-estimation threshold.
	 *
	 * @param minOrder first reflection order that feeds the speaker channels;
	 *                 production passes {@value #DEFAULT_MIN_ORDER} so the
	 *                 exact image solver keeps orders 1-2
	 */
	public Hit[] trace(float listenerX, float listenerY, float listenerZ,
					   int rays, int bounces, float maxDistanceMeters,
					   float metersPerBlock, List<Speaker> speakers,
					   float rayOffset, int minOrder) {
		return trace(listenerX, listenerY, listenerZ, rays, bounces,
			maxDistanceMeters, metersPerBlock, speakers, rayOffset, minOrder,
			NORM_FOUR_PI_OVER_RAYS);
	}

	/**
	 * Full form, adding the amplitude normalization selector. The extra modes
	 * exist only so {@code RtLevelCalibrationTest} can measure the level drop
	 * the production normalization introduces; production always uses
	 * {@link #NORM_FOUR_PI_OVER_RAYS}.
	 */
	public Hit[] trace(float listenerX, float listenerY, float listenerZ,
					   int rays, int bounces, float maxDistanceMeters,
					   float metersPerBlock, List<Speaker> speakers,
					   float rayOffset, int minOrder, int normMode) {
		return trace(listenerX, listenerY, listenerZ, rays, bounces,
			maxDistanceMeters, metersPerBlock, speakers, rayOffset, minOrder,
			normMode, null);
	}

	/**
	 * Full form with per-band air absorption. {@code airAlpha[band]} is the
	 * amplitude attenuation in nepers per metre; {@code null} means zero. The
	 * kernel accumulates the six material/air band gains along every path, so
	 * the caller should pass the same array to the CPU reference when diffing.
	 */
	public Hit[] trace(float listenerX, float listenerY, float listenerZ,
					   int rays, int bounces, float maxDistanceMeters,
					   float metersPerBlock, List<Speaker> speakers,
					   float rayOffset, int minOrder, int normMode,
					   float[] airAlpha) {
		return traceInternal(listenerX, listenerY, listenerZ, rays, bounces,
			maxDistanceMeters, metersPerBlock, speakers, rayOffset, minOrder,
			normMode, airAlpha).hits();
	}

	/**
	 * Same as {@link #trace(float, float, float, int, int, float, float, List,
	 * float, int, int, float[])} but also returns the GPU energy-decay relief
	 * grid ({@code channel x timeBin x band}, row-major). The grid is reset at
	 * the start of every call, so the caller accumulates passes itself.
	 */
	public TraceResult traceWithEdr(float listenerX, float listenerY,
									float listenerZ,
									int rays, int bounces,
									float maxDistanceMeters,
									float metersPerBlock,
									List<Speaker> speakers,
									float rayOffset, int minOrder,
									int normMode, float[] airAlpha) {
		return traceInternal(listenerX, listenerY, listenerZ, rays, bounces,
			maxDistanceMeters, metersPerBlock, speakers, rayOffset, minOrder,
			normMode, airAlpha);
	}

	private TraceResult traceInternal(float listenerX, float listenerY,
									  float listenerZ,
									  int rays, int bounces,
									  float maxDistanceMeters,
									  float metersPerBlock,
									  List<Speaker> speakers,
									  float rayOffset, int minOrder,
									  int normMode, float[] airAlpha) {
		if (closed) {
			return new TraceResult(new Hit[0], null);
		}
		if (!hasGrid() || !available() || rays <= 0 || bounces <= 0) {
			return new TraceResult(new Hit[0], null);
		}
		int slots = rays * bounces;
		if (maxDistanceMeters <= 0.0f || !Float.isFinite(maxDistanceMeters)) {
			maxDistanceMeters = 64.0f;
		}
		if (!Float.isFinite(rayOffset)) {
			rayOffset = 0.0f;
		}
		rayOffset -= (float) Math.floor(rayOffset);
		float maxDistanceBlocks = maxDistanceMeters
			/ Math.max(1.0e-4f, metersPerBlock);
		int count = speakers == null ? 0 : speakers.size();
		Hit[] hits = new Hit[slots];
		CudaContext.lock();
		try {
			if (closed || !hasGrid()) {
				return new TraceResult(new Hit[0], null);
			}
			CudaContext.setCurrent();
			CudaContext.CudaDriver driver = CudaContext.driver();
			ensureOutput(driver, slots, count);
			uploadSpeakers(driver, speakers, count);
			uploadAirAlpha(driver, airAlpha);
			long edrBytes = (long) EDR_VALUES * Float.BYTES;
			Memory hEdr = new Memory(edrBytes);
			hEdr.clear();
			CudaContext.check(driver.cuMemcpyHtoDV2(dEdr, hEdr, edrBytes),
				"cuMemcpyHtoD(edr-zero)");

			Memory argSolid = argLong(dSolid);
			Memory argReflect = argLong(dReflect);
			Memory argScatter = argLong(dScatter);
			Memory argHighGrid = argLong(dHigh);
			Memory argMaterialGrid = argLong(dMaterialGrid);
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
			Memory argSpCount = argInt(count);
			Memory argRays = argInt(rays);
			Memory argBounces = argInt(bounces);
			Memory argMax = argFloat(maxDistanceBlocks);
			Memory argMinOrder = argInt(minOrder);
			Memory argNormMode = argInt(normMode);
			Memory argOffset = argFloat(rayOffset);
			Memory argMeters = argFloat(metersPerBlock);
			Memory argSpeed = argFloat(SPEED_OF_SOUND);
			Memory argDelay = argLong(dDelay);
			Memory argDir = argLong(dDir);
			Memory argEnergy = argLong(dEnergy);
			Memory argChan = argLong(dChan);
			Memory argChanDelay = argLong(dChanDelay);
			Memory argHighOut = argLong(dHighOut);
			Memory argMaterialOut = argLong(dMaterialOut);
			Memory argMatBand = argLong(dMatBand);
			Memory argMatBandCount = argInt(matBandCount);
			Memory argAirAlpha = argLong(dAirAlpha);
			Memory argBands = argLong(dOutBands);
			Memory argEdr = argLong(dEdr);
			Memory argEdrBins = argInt(EDR_TIME_BINS);
			Memory argEdrBinSeconds = argFloat(EDR_BIN_SECONDS);
			Memory argHit = argLong(dHit);
			Memory argSpk = argLong(dSpk);
			Memory argSpkDelay = argLong(dSpkDelay);
			Memory argSpkStride = argInt(speakerOutStride);
			Memory[] args = {argSolid, argReflect, argScatter, argHighGrid,
				argMaterialGrid,
				argSx, argSy,
				argSz, argOx, argOy, argOz, argLx, argLy, argLz, argSpPos,
				argSpChan, argSpGain, argSpCount, argRays, argBounces, argMax,
				argMinOrder, argNormMode,
				argOffset, argMeters, argSpeed, argDelay, argDir, argEnergy,
				argChan, argChanDelay, argHighOut, argMaterialOut, argMatBand,
				argMatBandCount, argAirAlpha, argBands, argEdr, argEdrBins,
				argEdrBinSeconds, argHit, argSpk, argSpkDelay, argSpkStride};
			Memory pointers = pointerTable(args);
			int grid = (rays + THREADS - 1) / THREADS;
			CudaContext.check(driver.cuLaunchKernel(CudaContext.rtFunction(),
				grid, 1, 1, THREADS, 1, 1, 0, null, pointers, null),
				"cuLaunchKernel(rt_trace)");
			CudaContext.check(driver.cuCtxSynchronize(), "cuCtxSynchronize(rt)");
			// Keep the JNA argument table alive until the synchronous pass
			// returns; the cleaner may otherwise free it mid-kernel.
			Reference.reachabilityFence(args);
			Reference.reachabilityFence(pointers);

			Memory hDelay = new Memory((long) slots * Float.BYTES);
			Memory hDir = new Memory((long) slots * 3L * Float.BYTES);
			Memory hEnergy = new Memory((long) slots * Float.BYTES);
			Memory hChan = new Memory((long) slots * 6L * Float.BYTES);
			Memory hChanDelay = new Memory((long) slots * 6L * Float.BYTES);
			Memory hHit = new Memory((long) slots * 3L * Float.BYTES);
			Memory hSpk = new Memory((long) slots * speakerOutStride
				* Float.BYTES);
			Memory hSpkDelay = new Memory((long) slots * speakerOutStride
				* Float.BYTES);
			Memory hHigh = new Memory((long) slots * Float.BYTES);
			Memory hMaterial = new Memory((long) slots * Integer.BYTES);
			Memory hBands = new Memory((long) slots
				* HighFrequencyBands.COUNT * Float.BYTES);
			CudaContext.check(driver.cuMemcpyDtoHV2(hDelay, dDelay,
				(long) slots * Float.BYTES), "cuMemcpyDtoH(delay)");
			CudaContext.check(driver.cuMemcpyDtoHV2(hDir, dDir,
				(long) slots * 3L * Float.BYTES), "cuMemcpyDtoH(dir)");
			CudaContext.check(driver.cuMemcpyDtoHV2(hEnergy, dEnergy,
				(long) slots * Float.BYTES), "cuMemcpyDtoH(energy)");
			CudaContext.check(driver.cuMemcpyDtoHV2(hChan, dChan,
				(long) slots * 6L * Float.BYTES), "cuMemcpyDtoH(chan)");
			CudaContext.check(driver.cuMemcpyDtoHV2(hChanDelay, dChanDelay,
				(long) slots * 6L * Float.BYTES), "cuMemcpyDtoH(chanDelay)");
			CudaContext.check(driver.cuMemcpyDtoHV2(hHit, dHit,
				(long) slots * 3L * Float.BYTES), "cuMemcpyDtoH(hit)");
			CudaContext.check(driver.cuMemcpyDtoHV2(hSpk, dSpk,
				(long) slots * speakerOutStride * Float.BYTES),
				"cuMemcpyDtoH(spk)");
			CudaContext.check(driver.cuMemcpyDtoHV2(hSpkDelay, dSpkDelay,
				(long) slots * speakerOutStride * Float.BYTES),
				"cuMemcpyDtoH(spkDelay)");
			CudaContext.check(driver.cuMemcpyDtoHV2(hHigh, dHighOut,
				(long) slots * Float.BYTES), "cuMemcpyDtoH(high)");
			CudaContext.check(driver.cuMemcpyDtoHV2(hMaterial, dMaterialOut,
				(long) slots * Integer.BYTES), "cuMemcpyDtoH(material)");
			CudaContext.check(driver.cuMemcpyDtoHV2(hBands, dOutBands,
				(long) slots * HighFrequencyBands.COUNT * Float.BYTES),
				"cuMemcpyDtoH(bands)");
			CudaContext.check(driver.cuMemcpyDtoHV2(hEdr, dEdr, edrBytes),
				"cuMemcpyDtoH(edr)");
			float[] delays = hDelay.getFloatArray(0, slots);
			float[] dirs = hDir.getFloatArray(0, slots * 3);
			float[] energies = hEnergy.getFloatArray(0, slots);
			float[] channels = hChan.getFloatArray(0, slots * 6);
			float[] channelDelays = hChanDelay.getFloatArray(0, slots * 6);
			float[] hitPositions = hHit.getFloatArray(0, slots * 3);
			float[] speakerGainsRaw = hSpk.getFloatArray(0,
				slots * speakerOutStride);
			float[] speakerDelaysRaw = hSpkDelay.getFloatArray(0,
				slots * speakerOutStride);
			float[] highs = hHigh.getFloatArray(0, slots);
			int[] materials = hMaterial.getIntArray(0, slots);
			float[] bands = hBands.getFloatArray(0,
				slots * HighFrequencyBands.COUNT);
			for (int i = 0; i < slots; i++) {
				float[] gains = new float[6];
				float[] channelDelay = new float[6];
				float[] hitBands = new float[HighFrequencyBands.COUNT];
				float best = 0.0f;
				int bestChannel = -1;
				for (int c = 0; c < 6; c++) {
					float power = channels[i * 6 + c];
					gains[c] = power;
					channelDelay[c] = channelDelays[i * 6 + c];
					if (power > best) {
						best = power;
						bestChannel = c;
					}
				}
				for (int band = 0;
					 band < HighFrequencyBands.COUNT; band++) {
					hitBands[band] = bands[
						i * HighFrequencyBands.COUNT + band];
				}
				boolean hasBands = energies[i] > 0.0f;
				float gain = best > 1.0e-9f ? best : 0.0f;
				float[] perSpeakerGains = new float[count];
				float[] perSpeakerDelays = new float[count];
				for (int s = 0; s < count; s++) {
					perSpeakerGains[s] = speakerGainsRaw[
						i * speakerOutStride + s];
					perSpeakerDelays[s] = speakerDelaysRaw[
						i * speakerOutStride + s];
				}
				hits[i] = new Hit(delays[i], dirs[i * 3], dirs[i * 3 + 1],
					dirs[i * 3 + 2], energies[i],
					gain > 0.0f ? bestChannel : -1, gain,
					(i % bounces) + 1, highs[i], materials[i], gains,
					channelDelay, hasBands ? hitBands : null,
					hitPositions[i * 3], hitPositions[i * 3 + 1],
					hitPositions[i * 3 + 2], perSpeakerGains, perSpeakerDelays);
			}
			return new TraceResult(hits, hEdr.getFloatArray(0, EDR_VALUES));
		} catch (Throwable t) {
			if (!warned) {
				warned = true;
				CinemaLog.warn(CinemaLog.AUDIO,
					"CUDA ray tracing failed: {}", t.toString());
			}
			return new TraceResult(new Hit[0], null);
		} finally {
			CudaContext.releaseCurrent();
			CudaContext.unlock();
		}
	}

	/** Uploads the six per-band attenuation coefficients (nepers per metre). */
	private void uploadAirAlpha(CudaContext.CudaDriver driver,
								float[] airAlpha) {
		Memory hAir = new Memory((long) HighFrequencyBands.COUNT
			* Float.BYTES);
		for (int band = 0; band < HighFrequencyBands.COUNT; band++) {
			float value = 0.0f;
			if (airAlpha != null && band < airAlpha.length
				&& Float.isFinite(airAlpha[band])) {
				value = Math.max(0.0f, airAlpha[band]);
			}
			hAir.setFloat((long) band * Float.BYTES, value);
		}
		CudaContext.check(driver.cuMemcpyHtoDV2(dAirAlpha, hAir,
			(long) HighFrequencyBands.COUNT * Float.BYTES),
			"cuMemcpyHtoD(airAlpha)");
	}

	private void uploadSpeakers(CudaContext.CudaDriver driver,
								List<Speaker> speakers, int count) {		if (count <= 0) {
			return;
		}
		if (dSpeakers == 0 || count > speakerCapacity) {
			freeSpeakers(driver);
			int capacity = Math.max(32, count);
			long posPtr = 0;
			long chanPtr = 0;
			long gainPtr = 0;
			try {
				posPtr = alloc(driver, (long) capacity * 3L * Float.BYTES);
				chanPtr = alloc(driver, (long) capacity * Integer.BYTES);
				gainPtr = alloc(driver, (long) capacity * Float.BYTES);
			} catch (RuntimeException | Error t) {
				CudaContext.freeQuietly(driver, posPtr);
				CudaContext.freeQuietly(driver, chanPtr);
				CudaContext.freeQuietly(driver, gainPtr);
				throw t;
			}
			dSpeakers = posPtr;
			dSpeakerChannels = chanPtr;
			dSpeakerGains = gainPtr;
			speakerCapacity = capacity;
		}
		try {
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
		} catch (RuntimeException | Error t) {
			freeSpeakers(driver);
			throw t;
		}
	}

	private void ensureOutput(CudaContext.CudaDriver driver, int slots,
							  int speakers) {
		int stride = Math.max(1, speakers);
		if (dDelay != 0 && slots <= outSlots
			&& stride <= speakerOutStride) {
			return;
		}
		freeOutput(driver);
		long delay = 0;
		long dir = 0;
		long energy = 0;
		long chan = 0;
		long chanDelay = 0;
		long hit = 0;
		long spk = 0;
		long spkDelay = 0;
		long highOut = 0;
		long materialOut = 0;
		long outBands = 0;
		long airAlpha = 0;
		long edr = 0;
		try {
			delay = alloc(driver, (long) slots * Float.BYTES);
			dir = alloc(driver, (long) slots * 3L * Float.BYTES);
			energy = alloc(driver, (long) slots * Float.BYTES);
			chan = alloc(driver, (long) slots * 6L * Float.BYTES);
			chanDelay = alloc(driver, (long) slots * 6L * Float.BYTES);
			hit = alloc(driver, (long) slots * 3L * Float.BYTES);
			spk = alloc(driver, (long) slots * stride * Float.BYTES);
			spkDelay = alloc(driver, (long) slots * stride * Float.BYTES);
			highOut = alloc(driver, (long) slots * Float.BYTES);
			materialOut = alloc(driver, (long) slots * Integer.BYTES);
			outBands = alloc(driver, (long) slots
				* HighFrequencyBands.COUNT * Float.BYTES);
			airAlpha = alloc(driver,
				(long) HighFrequencyBands.COUNT * Float.BYTES);
			edr = alloc(driver, (long) EDR_VALUES * Float.BYTES);
		} catch (RuntimeException | Error t) {
			CudaContext.freeQuietly(driver, delay);
			CudaContext.freeQuietly(driver, dir);
			CudaContext.freeQuietly(driver, energy);
			CudaContext.freeQuietly(driver, chan);
			CudaContext.freeQuietly(driver, chanDelay);
			CudaContext.freeQuietly(driver, hit);
			CudaContext.freeQuietly(driver, spk);
			CudaContext.freeQuietly(driver, spkDelay);
			CudaContext.freeQuietly(driver, highOut);
			CudaContext.freeQuietly(driver, materialOut);
			CudaContext.freeQuietly(driver, outBands);
			CudaContext.freeQuietly(driver, airAlpha);
			CudaContext.freeQuietly(driver, edr);
			throw t;
		}
		dDelay = delay;
		dDir = dir;
		dEnergy = energy;
		dChan = chan;
		dChanDelay = chanDelay;
		dHit = hit;
		dSpk = spk;
		dSpkDelay = spkDelay;
		dHighOut = highOut;
		dMaterialOut = materialOut;
		dOutBands = outBands;
		dAirAlpha = airAlpha;
		dEdr = edr;
		outSlots = slots;
		speakerOutStride = stride;
	}

	private static long alloc(CudaContext.CudaDriver driver, long bytes) {
		com.sun.jna.ptr.LongByReference reference =
			new com.sun.jna.ptr.LongByReference();
		CudaContext.check(driver.cuMemAllocV2(reference, bytes),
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

	private void freeGrid(CudaContext.CudaDriver driver) {
		CudaContext.freeQuietly(driver, dSolid);
		dSolid = 0;
		CudaContext.freeQuietly(driver, dReflect);
		dReflect = 0;
		CudaContext.freeQuietly(driver, dScatter);
		dScatter = 0;
		CudaContext.freeQuietly(driver, dHigh);
		dHigh = 0;
		CudaContext.freeQuietly(driver, dMaterialGrid);
		dMaterialGrid = 0;
		CudaContext.freeQuietly(driver, dMatBand);
		dMatBand = 0;
		matBandCount = 0;
		gridCells = 0;
		sx = 0;
		sy = 0;
		sz = 0;
		ox = 0.0f;
		oy = 0.0f;
		oz = 0.0f;
	}

	private void freeOutput(CudaContext.CudaDriver driver) {
		CudaContext.freeQuietly(driver, dDelay);
		dDelay = 0;
		CudaContext.freeQuietly(driver, dDir);
		dDir = 0;
		CudaContext.freeQuietly(driver, dEnergy);
		dEnergy = 0;
		CudaContext.freeQuietly(driver, dChan);
		dChan = 0;
		CudaContext.freeQuietly(driver, dChanDelay);
		dChanDelay = 0;
		CudaContext.freeQuietly(driver, dHighOut);
		dHighOut = 0;
		CudaContext.freeQuietly(driver, dMaterialOut);
		dMaterialOut = 0;
		CudaContext.freeQuietly(driver, dOutBands);
		dOutBands = 0;
		CudaContext.freeQuietly(driver, dHit);
		dHit = 0;
		CudaContext.freeQuietly(driver, dSpk);
		dSpk = 0;
		CudaContext.freeQuietly(driver, dSpkDelay);
		dSpkDelay = 0;
		CudaContext.freeQuietly(driver, dAirAlpha);
		dAirAlpha = 0;
		CudaContext.freeQuietly(driver, dEdr);
		dEdr = 0;
		outSlots = 0;
		speakerOutStride = 0;
	}

	private void freeSpeakers(CudaContext.CudaDriver driver) {
		CudaContext.freeQuietly(driver, dSpeakers);
		dSpeakers = 0;
		CudaContext.freeQuietly(driver, dSpeakerChannels);
		dSpeakerChannels = 0;
		CudaContext.freeQuietly(driver, dSpeakerGains);
		dSpeakerGains = 0;
		speakerCapacity = 0;
	}

	@Override
	public void close() {
		if (closed) {
			return;
		}
		closed = true;
		if (!available()) {
			return;
		}
		CudaContext.lock();
		try {
			CudaContext.setCurrent();
			CudaContext.CudaDriver driver = CudaContext.driver();
			freeGrid(driver);
			freeOutput(driver);
			freeSpeakers(driver);
		} catch (Throwable t) {
			CinemaLog.warn(CinemaLog.AUDIO, "CUDA ray tracer close failed: {}",
				t.toString());
		} finally {
			CudaContext.releaseCurrent();
			CudaContext.unlock();
		}
	}
}
