package com.example.cinema.client.media.audio.reflection;

/**
 * Listener-relative diagnostics for the geometric late field.
 *
 * <p>The late bus no longer applies a relative dB gate or an RT60-derived
 * delay cap. Taps are bounded only by the history capacity and the per-solver
 * path/tap caps. Direct power is still computed for diagnostics and
 * room-constant calibration.
 *
 * <p>All values are in the pre-master digital domain: direct amplitude and tap
 * amplitude both exclude the receiver volume and channel gain.
 */
public final class LateReflectionAudibility {
	private LateReflectionAudibility() {
	}

	/**
	 * Total direct power at the listener. Each amplitude already includes
	 * speaker gain, directivity/FIR level, occlusion and the 1/max(1,d)
	 * distance rule; entries are summed incoherently because separate physical
	 * speakers do not share a fixed phase reference.
	 */
	public static double directPower(double[] amplitudes) {
		if (amplitudes == null) {
			return 0.0;
		}
		double power = 0.0;
		for (double amplitude : amplitudes) {
			if (Double.isFinite(amplitude) && amplitude > 0.0) {
				power += amplitude * amplitude;
			}
		}
		return Double.isFinite(power) ? power : 0.0;
	}

	/** Diagnostics helper: amplitude to dB, or a stable sentinel for zero. */
	public static double amplitudeDb(double amplitude) {
		if (amplitude == Double.POSITIVE_INFINITY) {
			return Double.POSITIVE_INFINITY;
		}
		return amplitude > 0.0 && Double.isFinite(amplitude)
			? 20.0 * Math.log10(amplitude) : Double.NEGATIVE_INFINITY;
	}
}
