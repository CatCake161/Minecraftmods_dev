package com.example.cinema.client.media.audio.dsp;

/**
 * Six-band amplitude EQ built from the R4 band measurements.
 *
 * <p>The bands are relative amplitudes versus the 1 kHz band. Instead of
 * cascading six peaking filters (which would boost a plateau such as the
 * identical 4/8/16/20 kHz material coefficient four times), the curve is
 * represented as five high-shelf transitions at the geometric band boundaries:
 * each section only carries {@code band[k+1] / band[k]}. The cumulative
 * response then follows the measured curve, and a plateau contributes no
 * section at all.
 */
public final class HighFrequencyBandEq {
	public static final double DEFAULT_Q = 0.9;
	/** Ignore shelf steps smaller than this. */
	public static final double MIN_STEP_DB = 0.05;
	/** Per-section design limit; the band amplitudes are already clamped. */
	public static final double MAX_STEP_DB = 18.0;
	/** Sections at or above this fraction of the sample rate are skipped. */
	public static final double MAX_FREQUENCY_FRACTION = 0.49;
	private static final double MIN_AMPLITUDE = 1.0e-4;

	private HighFrequencyBandEq() {
	}

	/**
	 * Designs the band transitions. Entries are {@code null} when adjacent
	 * bands are equal or the boundary is above Nyquist.
	 */
	public static Biquad[] sections(float[] bands, double sampleRate) {
		int count = HighFrequencyBands.COUNT - 1;
		Biquad[] sections = new Biquad[count];
		if (bands == null || bands.length < HighFrequencyBands.COUNT
			|| !(sampleRate > 0.0)) {
			return sections;
		}
		double previousDb = bandDb(bands[0]);
		for (int band = 1; band < HighFrequencyBands.COUNT; band++) {
			double currentDb = bandDb(bands[band]);
			double delta = Math.max(-MAX_STEP_DB,
				Math.min(MAX_STEP_DB, currentDb - previousDb));
			double edge = Math.sqrt(HighFrequencyBands.FREQUENCIES_HZ[band - 1]
				* HighFrequencyBands.FREQUENCIES_HZ[band]);
			if (Math.abs(delta) >= MIN_STEP_DB
				&& edge < sampleRate * MAX_FREQUENCY_FRACTION) {
				sections[band - 1] = Biquad.highShelf(edge, DEFAULT_Q,
					delta, sampleRate);
			}
			previousDb = currentDb;
		}
		return sections;
	}

	public static double bandDb(double amplitude) {
		return 20.0 * Math.log10(Math.max(MIN_AMPLITUDE, amplitude));
	}
}
