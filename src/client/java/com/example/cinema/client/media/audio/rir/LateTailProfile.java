package com.example.cinema.client.media.audio.rir;

import com.example.cinema.client.media.audio.dsp.HighFrequencyBands;

import java.util.Arrays;

/**
 * Per-input, per-band late-field decay measured by the GPU EDR.
 *
 * <p>The ray tracer writes {@code channel x timeBin x band} energy into a flat
 * grid. The previous composer collapsed every time bin into one static tilt, so
 * all bands shared a single global decay even though the EDR already carried
 * their individual decay rates. This profile keeps the time axis: the composer
 * can synthesise one band-limited noise stream per band, each with its own
 * envelope.
 *
 * <p>Immutable; the energy grid is copied on construction. Energies are
 * relative (the GPU normalization is arbitrary), so consumers normalize the
 * summed tail to their own target level.
 */
public final class LateTailProfile {
	public static final int BANDS = HighFrequencyBands.COUNT;
	private static final double MIN_ENERGY = 1.0e-20;
	private static final double MIN_BIN_SECONDS = 1.0e-4;

	private final double binSeconds;
	/** {@code [input][band][timeBin]}; a null input has no EDR data. */
	private final float[][][] energy;
	/** Static relative tilt derived from the summed bins. */
	private final float[][] tilt;
	/** Last non-zero bin and its decay ratio, per input/band. */
	private final int[][] lastBin;
	private final double[][] decayRatio;
	/** Late-window exponential fit: start bin, per-bin ratio, anchor. */
	private final int[][] fitStart;
	private final double[][] fitRatio;
	private final double[][] fitAnchor;

	private LateTailProfile(double binSeconds, float[][][] energy) {
		this.binSeconds = binSeconds;
		this.energy = energy;
		this.tilt = deriveTilt(energy);
		this.lastBin = new int[energy.length][];
		this.decayRatio = new double[energy.length][];
		this.fitStart = new int[energy.length][];
		this.fitRatio = new double[energy.length][];
		this.fitAnchor = new double[energy.length][];
		for (int input = 0; input < energy.length; input++) {
			if (energy[input] == null) {
				continue;
			}
			int bands = energy[input].length;
			lastBin[input] = new int[bands];
			decayRatio[input] = new double[bands];
			fitStart[input] = new int[bands];
			fitRatio[input] = new double[bands];
			fitAnchor[input] = new double[bands];
			for (int band = 0; band < bands; band++) {
				int last = lastNonZero(energy[input][band]);
				lastBin[input][band] = last;
				decayRatio[input][band] = decayRatio(energy[input][band],
					last);
				double[] fit = lateFit(energy[input][band], last);
				fitStart[input][band] = (int) fit[0];
				fitRatio[input][band] = fit[1];
				fitAnchor[input][band] = fit[2];
			}
		}
	}

	/**
	 * Fits log energy over the late EDR window. The first bins contain early
	 * order-1/2 NEE and would otherwise bias the tail decay short.
	 */
	private double[] lateFit(float[] values, int last) {
		if (last < 0) {
			return new double[]{0, 1.0, 0.0};
		}
		int start = Math.max(1, (int) Math.round(0.16 / binSeconds));
		int end = Math.min(last, Math.max(start,
			(int) Math.round(0.80 / binSeconds)));
		start = Math.min(start, last);
		double sx = 0.0;
		double sy = 0.0;
		double sxx = 0.0;
		double sxy = 0.0;
		int points = 0;
		for (int bin = start; bin <= end; bin++) {
			if (values[bin] <= MIN_ENERGY) {
				continue;
			}
			double y = Math.log10(values[bin]);
			sx += bin;
			sy += y;
			sxx += bin * (double) bin;
			sxy += bin * y;
			points++;
		}
		if (points < 3) {
			return new double[]{last, decayRatio(values, last),
				values[last]};
		}
		double denominator = points * sxx - sx * sx;
		if (Math.abs(denominator) < 1.0e-12) {
			return new double[]{last, decayRatio(values, last),
				values[last]};
		}
		double slope = (points * sxy - sx * sy) / denominator;
		if (!(slope < 0.0)) {
			slope = Math.log10(Math.max(1.0e-6,
				decayRatio(values, last)));
		}
		double intercept = (sy - slope * sx) / points;
		double ratio = Math.pow(10.0,
			Math.max(-6.0, Math.min(0.0, slope)));
		double anchor = Math.pow(10.0, intercept + slope * start);
		return new double[]{start, ratio, Math.max(MIN_ENERGY, anchor)};
	}

	private static int lastNonZero(float[] values) {
		for (int i = values.length - 1; i >= 0; i--) {
			if (values[i] > MIN_ENERGY) {
				return i;
			}
		}
		return -1;
	}

	private static double decayRatio(float[] values, int last) {
		if (last <= 0) {
			return 1.0;
		}
		int previous = last - 1;
		while (previous >= 0 && values[previous] <= MIN_ENERGY) {
			previous--;
		}
		if (previous < 0 || values[previous] <= MIN_ENERGY) {
			return 1.0;
		}
		return Math.max(0.0, Math.min(1.0,
			values[last] / values[previous]));
	}

	/**
	 * Builds a profile from the flat EDR layout
	 * {@code (input * timeBins + bin) * bands + band}.
	 *
	 * @return {@code null} when the grid has no usable energy
	 */
	public static LateTailProfile fromEdr(float[] edr, int timeBins,
										  double binSeconds, int inputs,
										  int bands) {
		if (edr == null || inputs <= 0 || bands <= 0 || timeBins <= 0
			|| edr.length < inputs * timeBins * bands
			|| !(binSeconds > 0.0)) {
			return null;
		}
		double bin = Math.max(MIN_BIN_SECONDS, binSeconds);
		float[][][] copy = new float[inputs][][];
		boolean any = false;
		for (int input = 0; input < inputs; input++) {
			float[][] channel = new float[bands][timeBins];
			boolean channelEnergy = false;
			for (int band = 0; band < bands; band++) {
				boolean bandEnergy = false;
				for (int timeBin = 0; timeBin < timeBins; timeBin++) {
					int base = (input * timeBins + timeBin) * bands;
					double value = edr[base + band];
					float clamped = (float) (Double.isFinite(value)
						? Math.max(0.0, Math.min(1.0e12, value)) : 0.0);
					channel[band][timeBin] = clamped;
					bandEnergy |= clamped > MIN_ENERGY;
				}
				if (bandEnergy) {
					smoothBins(channel[band]);
					channelEnergy = true;
				}
			}
			if (channelEnergy) {
				copy[input] = channel;
				any = true;
			}
		}
		if (!any) {
			return null;
		}
		return new LateTailProfile(bin, copy);
	}

	private static void smoothBins(float[] values) {
		if (values.length < 3) {
			return;
		}
		float[] source = values.clone();
		for (int i = 1; i < values.length - 1; i++) {
			values[i] = 0.25f * source[i - 1] + 0.5f * source[i]
				+ 0.25f * source[i + 1];
		}
	}

	private static float[][] deriveTilt(float[][][] energy) {
		float[][] result = new float[energy.length][];
		for (int input = 0; input < energy.length; input++) {
			if (energy[input] == null) {
				continue;
			}
			double reference = 0.0;
			double[] sums = new double[energy[input].length];
			for (int band = 0; band < energy[input].length; band++) {
				for (int bin = 0; bin < energy[input][band].length; bin++) {
					sums[band] += energy[input][band][bin];
				}
			}
			reference = sums.length > 0 ? sums[0] : 0.0;
			if (!(reference > MIN_ENERGY)) {
				continue;
			}
			float[] bands = new float[sums.length];
			for (int band = 0; band < sums.length; band++) {
				bands[band] = (float) Math.max(1.0e-3,
					Math.min(8.0, Math.sqrt(Math.max(0.0, sums[band])
						/ reference)));
			}
			result[input] = bands;
		}
		return result;
	}

	public int inputs() {
		return energy.length;
	}

	public int bands() {
		for (float[][] channel : energy) {
			if (channel != null) {
				return channel.length;
			}
		}
		return 0;
	}

	public int bins() {
		for (float[][] channel : energy) {
			if (channel != null && channel.length > 0
				&& channel[0] != null) {
				return channel[0].length;
			}
		}
		return 0;
	}

	public double binSeconds() {
		return binSeconds;
	}

	public boolean hasInput(int input) {
		return input >= 0 && input < energy.length && energy[input] != null;
	}

	/** Static relative tilt for one input; null when unmeasured. */
	public float[] tilt(int input) {
		if (input < 0 || input >= tilt.length) {
			return null;
		}
		return tilt[input];
	}

	/** Flattens the profile back into the kernel EDR layout for debug dumps. */
	public float[] toEdr() {
		int inputs = inputs();
		int bands = bands();
		int bins = bins();
		float[] flat = new float[inputs * bins * bands];
		for (int input = 0; input < inputs; input++) {
			if (!hasInput(input)) {
				continue;
			}
			for (int bin = 0; bin < bins; bin++) {
				for (int band = 0; band < bands; band++) {
					flat[(input * bins + bin) * bands + band]
						= energy[input][band][bin];
				}
			}
		}
		return flat;
	}

	/** Copy of the full static tilt grid, ready for legacy consumers. */
	public float[][] toTilt() {
		float[][] copy = new float[tilt.length][];
		for (int i = 0; i < tilt.length; i++) {
			copy[i] = tilt[i] == null ? null : tilt[i].clone();
		}
		return copy;
	}

	/**
	 * Relative band energy at {@code seconds}, interpolated between bin
	 * centres. Bins cover {@code [0, bins * binSeconds)}; after the last bin
	 * the final decay ratio is extrapolated so short EDR grids still reach the
	 * full RIR length.
	 */
	public double energyAt(int input, int band, double seconds) {
		double value = rawEnergyAt(input, band, seconds);
		return Double.isFinite(value) ? Math.max(0.0, value) : 0.0;
	}

	private double rawEnergyAt(int input, int band, double seconds) {
		if (!hasInput(input) || band < 0 || band >= energy[input].length) {
			return 0.0;
		}
		float[] values = energy[input][band];
		if (values.length == 0) {
			return 0.0;
		}
		if (!(seconds > 0.0)) {
			return values[0];
		}
		int last = lastBin[input][band];
		if (last < 0) {
			return 0.0;
		}
		double position = seconds / binSeconds - 0.5;
		if (position <= 0.0) {
			return values[0];
		}
		int start = fitStart[input][band];
		if (position > start) {
			return fitAnchor[input][band]
				* Math.pow(fitRatio[input][band], position - start);
		}
		double ratio = decayRatio[input][band];
		if (position >= last) {
			return values[last] * Math.pow(ratio, position - last);
		}
		int index = (int) Math.floor(position);
		double next = values[index + 1];
		if (next <= MIN_ENERGY && values[index] > MIN_ENERGY) {
			return values[index] * Math.pow(ratio, position - index);
		}
		double fraction = position - index;
		return values[index] * (1.0 - fraction) + next * fraction;
	}

	@Override
	public boolean equals(Object other) {
		if (this == other) {
			return true;
		}
		if (!(other instanceof LateTailProfile profile)) {
			return false;
		}
		return Double.compare(binSeconds, profile.binSeconds) == 0
			&& Arrays.deepEquals(energy, profile.energy);
	}

	@Override
	public int hashCode() {
		return 31 * Double.hashCode(binSeconds) + Arrays.deepHashCode(energy);
	}

	@Override
	public String toString() {
		return "LateTailProfile[inputs=" + inputs() + ", bands=" + bands()
			+ ", bins=" + bins() + ", binSeconds=" + binSeconds + "]";
	}
}
