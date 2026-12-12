package com.example.cinema.client.media.audio.dsp;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import com.example.cinema.client.media.audio.acoustics.room.AcousticMaterial;

/**
 * Host-side accumulator for the ray-traced order &gt;= 3 late field.
 *
 * <p>The CUDA tracer returns one record per (ray, bounce); a single pass of a
 * few thousand rays is far too noisy to publish directly, so several passes
 * with different ray sets are merged here before they reach
 * {@code LateReflectionBus}. Records are folded into a fixed grid of
 * {@code 6 channels x 256 delay bins x 576 direction bins}:
 *
 * <ul>
 *   <li>delay bins are {@value #DELAY_BIN_SECONDS} s wide, so the 2.56 s
 *       window covers the whole late-bus delay range the bus consumes;</li>
 *   <li>direction bins use an octahedral map, so the 576 bins span the whole
 *       sphere without polar clustering (a bin is roughly 4.8 degrees across,
 *       which is below the 15 degree premium de-duplication angle).</li>
 * </ul>
 *
 * <p>Each bin keeps the energy sum, plus energy-weighted sums of delay,
 * direction, high-band coefficient and order, so the published tap is the
 * energy centroid of everything that landed in the bin instead of an arbitrary
 * representative hit. Two top-K speaker slots keep the physical speaker and
 * its own path delay, so equal-energy speakers in the same bin both publish.
 *
 * <p>Limitation: the late field keeps the two strongest speakers per bin, not
 * every speaker that contributed. If more than two speakers land in the same
 * delay and direction bin, the weakest slot is evicted. The order-1/2 early
 * field is exact per speaker; this top-K vote is the bounded-memory
 * approximation used for the late field (a full speaker dimension would
 * multiply the always-on accumulator far beyond its memory budget).
 *
 * <p>Energy normalization is an unbiased pass average: a bin that saw energy
 * {@code E} over {@code P} accumulated passes publishes an amplitude
 * {@code sqrt(E / P)}, i.e. the RMS of the per-pass amplitudes. Summing the
 * passes would raise the level with the pass count; dividing the amplitudes
 * by {@code P} would scale with the square root and lose energy. Merging bins
 * (several hits in one bin) uses {@code sqrt(sum of gain^2)} because the
 * diffuse tail is incoherent, so powers add.
 */
public final class RtLateFieldBins {
	public static final int CHANNELS = 6;
	/** 10 ms per bin, 256 bins = 2.56 s, above the late-bus delay ceiling. */
	public static final int DELAY_BINS = 256;
	public static final double DELAY_BIN_SECONDS = 0.010;
	/**
	 * Octahedral grid edge length. 24 keeps the accumulator at ~60.8 MiB;
	 * 32 (~3.6 degrees per cell) would need ~90 MiB for 1024 cells, so the
	 * coarser 24 x 24 grid is the memory-bounded choice.
	 */
	public static final int DIR_GRID = 24;
	/** {@value} octahedral cells over the sphere (~4.8 degrees across). */
	public static final int DIR_BINS = DIR_GRID * DIR_GRID;
	public static final int BIN_COUNT = CHANNELS * DELAY_BINS * DIR_BINS;
	/**
	 * Per-bin speaker slots. Two equal-energy speakers in the same delay and
	 * direction bin both survive with their own delay; further speakers fall
	 * back to the strongest two. This is a bounded top-K accumulator, not a
	 * full speaker dimension (which would multiply the always-on memory).
	 */
	public static final int SPEAKERS_PER_BIN = 2;
	/** Longest delay a bin can hold, in seconds. */
	public static final double MAX_DELAY_SECONDS = DELAY_BINS * DELAY_BIN_SECONDS;
	/**
	 * Heap bytes one bin costs: {@code energy} is a double; nine per-bin
	 * floats (delay, three direction sums, high, scatter, order, material
	 * peak, hit distance) plus one int (material), and two speaker slots of
	 * {@code int speaker + float energy + float delay}.
	 */
	public static final int BIN_BYTES = Double.BYTES + 9 * Float.BYTES
		+ Integer.BYTES
		+ SPEAKERS_PER_BIN * (Integer.BYTES + 2 * Float.BYTES);
	/** Total heap footprint of the always-on bin arrays, in bytes. */
	public static final long BIN_MEMORY_BYTES = (long) BIN_COUNT * BIN_BYTES;
	/**
	 * Extra heap the six-band accumulator costs once the first banded hit
	 * arrives: six weighted sums plus one power weight per bin. It is allocated
	 * lazily, so a run without band data never pays for it.
	 */
	public static final long BAND_MEMORY_BYTES = (long) BIN_COUNT
		* (HighFrequencyBands.COUNT + 1) * Float.BYTES;

	/**
	 * One merged late tap: the energy centroid of a bin. {@code direction} is
	 * the world-space listener-to-hit unit vector, like
	 * {@code LateReflectionBus.Tap#direction()}.
	 */
	public record BinTap(int channel, double delaySeconds, double gain,
						 float[] direction, double high, int material,
						 double scatter, int order, float[] bands,
						 int speaker, double speakerDelaySeconds,
						 double hitDistanceBlocks) {
		public BinTap {
			bands = bands == null ? null : bands.clone();
		}

		public BinTap(int channel, double delaySeconds, double gain,
					  float[] direction, double high, int material,
					  double scatter, int order) {
			this(channel, delaySeconds, gain, direction, high, material,
				scatter, order, null, -1, delaySeconds, 0.0);
		}

		public BinTap(int channel, double delaySeconds, double gain,
					  float[] direction, double high, int material, int order) {
			this(channel, delaySeconds, gain, direction, high, material, 1.0,
				order, null, -1, delaySeconds, 0.0);
		}
	}

	/** Sum of {@code gain^2} over every accumulated hit in the bin. */
	private final double[] energy = new double[BIN_COUNT];
	private final float[] delaySum = new float[BIN_COUNT];
	private final float[] dirX = new float[BIN_COUNT];
	private final float[] dirY = new float[BIN_COUNT];
	private final float[] dirZ = new float[BIN_COUNT];
	private final float[] highSum = new float[BIN_COUNT];
	private final float[] scatterSum = new float[BIN_COUNT];
	private final float[] orderSum = new float[BIN_COUNT];
	/** Material of the strongest single hit; the bin's material vote. */
	private final int[] material = new int[BIN_COUNT];
	private final float[] materialPeak = new float[BIN_COUNT];
	/** Energy-weighted hit distance, for the per-slot directivity point. */
	private final float[] distanceSum = new float[BIN_COUNT];
	/**
	 * Top-K speaker slots per bin. {@code slotSpeaker} is -1 for an empty slot;
	 * {@code slotEnergy} is the speaker's power sum and {@code slotDelaySum} its
	 * power-weighted delay sum.
	 */
	private final int[] slotSpeaker = new int[BIN_COUNT * SPEAKERS_PER_BIN];
	private final float[] slotEnergy = new float[BIN_COUNT * SPEAKERS_PER_BIN];
	private final float[] slotDelaySum = new float[BIN_COUNT * SPEAKERS_PER_BIN];
	/**
	 * Energy-weighted six-band sums and their power weight, allocated on the
	 * first banded hit. {@code bands[k * BIN_COUNT + index]}.
	 */
	private float[] bandSum;
	private float[] bandPower;
	private int passes;

	public RtLateFieldBins() {
		Arrays.fill(material, -1);
		Arrays.fill(slotSpeaker, -1);
	}

	/** Clears every bin and the pass count. */
	public void reset() {
		Arrays.fill(energy, 0.0);
		Arrays.fill(delaySum, 0.0f);
		Arrays.fill(dirX, 0.0f);
		Arrays.fill(dirY, 0.0f);
		Arrays.fill(dirZ, 0.0f);
		Arrays.fill(highSum, 0.0f);
		Arrays.fill(scatterSum, 0.0f);
		Arrays.fill(orderSum, 0.0f);
		Arrays.fill(material, -1);
		Arrays.fill(materialPeak, 0.0f);
		Arrays.fill(distanceSum, 0.0f);
		Arrays.fill(slotSpeaker, -1);
		Arrays.fill(slotEnergy, 0.0f);
		Arrays.fill(slotDelaySum, 0.0f);
		if (bandSum != null) {
			Arrays.fill(bandSum, 0.0f);
		}
		if (bandPower != null) {
			Arrays.fill(bandPower, 0.0f);
		}
		passes = 0;
	}

	/** Number of completed passes folded into the bins. */
	public int passes() {
		return passes;
	}

	/** Sum of every bin's energy; equals {@code passes * mean energy}. */
	public double rawEnergy() {
		double sum = 0.0;
		for (double value : energy) {
			sum += value;
		}
		return sum;
	}

	/** Pass-averaged energy of the whole field. */
	public double meanEnergy() {
		return passes <= 0 ? 0.0 : rawEnergy() / passes;
	}

	/**
	 * Folds one speaker channel of a hit into the bins. Production folds every
	 * channel with {@code gain > 1e-9}; {@code delaySeconds} must already
	 * include the last segment (hit -> speaker).
	 *
	 * @param gain amplitude in the {@code LateReflectionBus.Tap.gain()} domain
	 * @return false when the channel or delay is outside the window
	 */
	public boolean add(int channel, double delaySeconds, float dx,
					   float dy, float dz, float gain, float high,
					   int order, int materialIndex) {
		return add(channel, delaySeconds, dx, dy, dz, gain, high, order,
			materialIndex, 1.0);
	}

	public boolean add(int channel, double delaySeconds, float dx,
					   float dy, float dz, float gain, float high,
					   int order, int materialIndex, double scatter) {
		return add(channel, delaySeconds, dx, dy, dz, gain, high, order,
			materialIndex, scatter, null);
	}

	/**
	 * Same as above plus the hit's six-band spectral tilt (relative to the
	 * scalar path). The bands are weighted by the hit power, so the published
	 * tap keeps the energy centroid of the bin.
	 */
	public boolean add(int channel, double delaySeconds, float dx,
					   float dy, float dz, float gain, float high,
					   int order, int materialIndex, double scatter,
					   float[] bands) {
		return add(channel, delaySeconds, dx, dy, dz, gain, high, order,
			materialIndex, scatter, bands, -1, delaySeconds, 0.0);
	}

	/**
	 * Full form carrying the physical speaker that received the hit and its
	 * exact path, so the published tap can keep per-speaker identity instead
	 * of collapsing into the 5.1 channel centroid.
	 */
	public boolean add(int channel, double delaySeconds, float dx,
					   float dy, float dz, float gain, float high,
					   int order, int materialIndex, double scatter,
					   float[] bands, int speakerIndex,
					   double speakerDelaySeconds, double hitDistanceBlocks) {
		if (channel < 0 || channel >= CHANNELS) {
			return false;
		}
		if (!(gain > 0.0f) || !Float.isFinite(gain)) {
			return false;
		}
		if (!Double.isFinite(delaySeconds) || delaySeconds < 0.0) {
			return false;
		}
		int delayBin = (int) Math.floor(delaySeconds / DELAY_BIN_SECONDS);
		if (delayBin < 0 || delayBin >= DELAY_BINS) {
			return false;
		}
		int index = index(channel, delayBin,
			directionBin(dx, dy, dz));
		double power = (double) gain * gain;
		energy[index] += power;
		delaySum[index] += (float) (power * delaySeconds);
		dirX[index] += (float) (power * dx);
		dirY[index] += (float) (power * dy);
		dirZ[index] += (float) (power * dz);
		highSum[index] += (float) (power * high);
		scatterSum[index] += (float) (power * scatter);
		orderSum[index] += (float) (power * order);
		if (power > materialPeak[index]) {
			materialPeak[index] = (float) power;
			material[index] = materialIndex;
		}
		distanceSum[index] += (float) (power * Math.max(0.0,
			hitDistanceBlocks));
		if (speakerIndex >= 0) {
			addSpeakerSlot(index, speakerIndex, (float) power,
				(float) speakerDelaySeconds);
		}
		if (bands != null && bands.length >= HighFrequencyBands.COUNT) {
			if (bandSum == null) {
				bandSum = new float[HighFrequencyBands.COUNT * BIN_COUNT];
				bandPower = new float[BIN_COUNT];
			}
			for (int band = 0; band < HighFrequencyBands.COUNT; band++) {
				double value = bands[band];
				if (!Double.isFinite(value)) {
					value = 0.0;
				}
				value = Math.max(0.0, Math.min(8.0, value));
				bandSum[band * BIN_COUNT + index] += (float) (power * value);
			}
			bandPower[index] += (float) power;
		}
		return true;
	}

	/**
	 * Adds one hit power to the bin's top-K speaker slots. A slot is reused by
	 * speaker id; otherwise the first empty slot is taken, and only when both
	 * slots are occupied does a stronger hit evict the weaker slot. Equal
	 * energy speakers therefore both survive with their own delay sums.
	 */
	private void addSpeakerSlot(int bin, int speakerIndex, float power,
								float delaySeconds) {
		int base = bin * SPEAKERS_PER_BIN;
		int empty = -1;
		int weakest = 0;
		float weakestEnergy = Float.POSITIVE_INFINITY;
		for (int slot = 0; slot < SPEAKERS_PER_BIN; slot++) {
			int current = slotSpeaker[base + slot];
			if (current == speakerIndex) {
				slotEnergy[base + slot] += power;
				slotDelaySum[base + slot] += power * delaySeconds;
				return;
			}
			if (current < 0 && empty < 0) {
				empty = slot;
			}
			if (slotEnergy[base + slot] < weakestEnergy) {
				weakestEnergy = slotEnergy[base + slot];
				weakest = slot;
			}
		}
		int target = empty >= 0 ? empty : weakest;
		if (empty < 0 && power <= weakestEnergy) {
			return;
		}
		slotSpeaker[base + target] = speakerIndex;
		slotEnergy[base + target] = power;
		slotDelaySum[base + target] = power * delaySeconds;
	}

	/**
	 * Folds one hit into the bins using only its strongest channel. Kept for
	 * callers that predate the per-channel path; the playback host uses
	 * {@link #add} for all six channels.
	 *
	 * @param delaySeconds listener-relative delay the bus will use, in seconds
	 * @return false when the hit was rejected (no speaker, no energy, or
	 *         outside the delay window)
	 */
	public boolean accumulate(CudaRayTracer.Hit hit, double delaySeconds) {
		if (hit == null) {
			return false;
		}
		return add(hit.channel(), delaySeconds, hit.dirX(), hit.dirY(),
			hit.dirZ(), hit.gain(), hit.high(), hit.order(), hit.material(),
			1.0, hit.bands());
	}

	/** Marks the folded hits as one complete pass. */
	public void finishPass() {
		passes++;
	}

	/** Converts every non-empty bin into a pass-averaged late tap. */
	public List<BinTap> taps(double minGain) {
		return taps(minGain, null, 0.0, 0.0, 0.0);
	}

	/**
	 * Converts every non-empty bin into a late tap. When the bin received
	 * per-hit six-band data from the CUDA tracer, the tap carries the
	 * power-weighted spectral tilt; otherwise the material/air model fills it
	 * from {@code materials} and the listener-relative delay.
	 */
	public List<BinTap> taps(double minGain, List<AcousticMaterial> materials,
							 double temperatureC, double humidityPercent,
							 double pressureKpa) {
		if (passes <= 0) {
			return List.of();
		}
		double floor = Math.max(0.0, minGain);
		List<BinTap> taps = new ArrayList<>();
		for (int channel = 0; channel < CHANNELS; channel++) {
			for (int delayBin = 0; delayBin < DELAY_BINS; delayBin++) {
				for (int dirBin = 0; dirBin < DIR_BINS; dirBin++) {
					int index = index(channel, delayBin, dirBin);
					double binEnergy = energy[index];
					if (binEnergy <= 0.0) {
						continue;
					}
					// Unbiased pass average: the bin's amplitude is the RMS of
					// the per-pass amplitudes, so N passes do not raise level.
					double gain = Math.sqrt(binEnergy / passes);
					if (!(gain > floor)) {
						continue;
					}
					float sx = dirX[index];
					float sy = dirY[index];
					float sz = dirZ[index];
					// The accumulated vector scales with the bin's power, so a
					// quiet bin must be compared after dividing by its energy.
					// Testing the raw sum against 1e-9 silently dropped every
					// quiet bin (measurably ~8% of the late-field power).
					double cx = sx / binEnergy;
					double cy = sy / binEnergy;
					double cz = sz / binEnergy;
					double length = Math.sqrt(cx * cx + cy * cy + cz * cz);
					if (!(length > 1.0e-9)) {
						continue;
					}
					double delay = delaySum[index] / binEnergy;
					double high = highSum[index] / binEnergy;
					double scatter = scatterSum[index] / binEnergy;
					int order = (int) Math.round(orderSum[index] / binEnergy);
					float[] bands = null;
					if (bandSum != null && bandPower[index] > 0.0f) {
						float weight = bandPower[index];
						bands = new float[HighFrequencyBands.COUNT];
						for (int band = 0;
							 band < HighFrequencyBands.COUNT; band++) {
							bands[band] = bandSum[band * BIN_COUNT + index]
								/ weight;
						}
					} else if (materials != null) {
						int materialIndex = material[index];
						if (materialIndex >= 0
							&& materialIndex < materials.size()) {
							double pathMeters = Math.max(0.0, delay) * 343.0;
							bands = HighFrequencyBands.relativeGains(
								materials.get(materialIndex), pathMeters,
								temperatureC, humidityPercent, pressureKpa);
						}
					}
					double hitDistanceMeters = binEnergy > 0.0
						? distanceSum[index] / binEnergy : 0.0;
					float[] direction = new float[]{(float) (cx / length),
						(float) (cy / length), (float) (cz / length)};
					int base = index * SPEAKERS_PER_BIN;
					boolean slotPublished = false;
					for (int slot = 0; slot < SPEAKERS_PER_BIN; slot++) {
						int slotId = slotSpeaker[base + slot];
						double slotPower = slotEnergy[base + slot];
						if (slotId < 0 || !(slotPower > 0.0)) {
							continue;
						}
						double slotGain = Math.sqrt(slotPower / passes);
						if (!(slotGain > floor)) {
							continue;
						}
						double slotDelaySeconds = slotDelaySum[base + slot] / slotPower;
						taps.add(new BinTap(channel,
							Math.max(0.0, Math.min(MAX_DELAY_SECONDS,
								slotDelaySeconds)),
							slotGain, direction.clone(),
							Math.max(0.0, Math.min(1.0, high)),
							material[index],
							Math.max(0.0, Math.min(1.0, scatter)),
							Math.max(0, Math.min(5, order)), bands, slotId,
							Math.max(0.0, Math.min(MAX_DELAY_SECONDS,
								slotDelaySeconds)),
							Math.max(0.0, hitDistanceMeters)));
						slotPublished = true;
					}
					if (!slotPublished) {
						taps.add(new BinTap(channel,
							Math.max(0.0, Math.min(MAX_DELAY_SECONDS, delay)),
							gain, direction,
							Math.max(0.0, Math.min(1.0, high)),
							material[index],
							Math.max(0.0, Math.min(1.0, scatter)),
							Math.max(0, Math.min(5, order)), bands, -1,
							Math.max(0.0, Math.min(MAX_DELAY_SECONDS, delay)),
							Math.max(0.0, hitDistanceMeters)));
					}
				}
			}
		}
		return taps;
	}

	/** Pass-averaged energy of one bin, for diagnostics and tests. */
	public double meanBinEnergy(int channel, int delayBin, int dirBin) {
		if (passes <= 0) {
			return 0.0;
		}
		return energy[index(channel, delayBin, dirBin)] / passes;
	}

	/** Flat bin index: {@code (channel * DELAY_BINS + delayBin) * DIR_BINS + dirBin}. */
	public static int index(int channel, int delayBin, int dirBin) {
		return (channel * DELAY_BINS + delayBin) * DIR_BINS + dirBin;
	}

	/**
	 * Octahedral direction quantization (Meyer et al.). Poles map to the four
	 * corners of the square, so no cell degenerates at the sphere's top or
	 * bottom.
	 */
	public static int directionBin(float x, float y, float z) {
		float sum = Math.abs(x) + Math.abs(y) + Math.abs(z);
		if (!(sum > 1.0e-9f) || !Float.isFinite(sum)) {
			return 0;
		}
		float u = x / sum;
		float v = y / sum;
		if (z < 0.0f) {
			float au = Math.abs(u);
			float av = Math.abs(v);
			u = (1.0f - av) * (u >= 0.0f ? 1.0f : -1.0f);
			v = (1.0f - au) * (v >= 0.0f ? 1.0f : -1.0f);
		}
		int iu = (int) Math.floor((u * 0.5f + 0.5f) * DIR_GRID);
		int iv = (int) Math.floor((v * 0.5f + 0.5f) * DIR_GRID);
		iu = Math.max(0, Math.min(DIR_GRID - 1, iu));
		iv = Math.max(0, Math.min(DIR_GRID - 1, iv));
		return iv * DIR_GRID + iu;
	}
}
