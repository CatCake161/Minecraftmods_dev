package com.example.cinema.client.media.audio.reflection;

/**
 * Immutable settings for the geometric late-reflection bus.
 *
 * <p>{@code wetGainDb} is the effective upload gain applied to the six wet
 * sources of the legacy discrete bus. It is the room/source-power calibration
 * plus the user trim; the geometric taps themselves already carry path gain,
 * speaker trim and the reflection FIR level.
 *
 * <p>{@code lateMatrixGainDb} is the separate trim for the unified R2/R4
 * matrix. The tap bake is already level-calibrated against the direct path,
 * so this defaults to 0 dB and must not inherit the discrete-bus trim.
 *
 * <p>The former FDN late reverb has been removed. Only the geometric
 * {@link LateReflectionBus} path remains, so RT60, pre-delay and high-pass
 * parameters no longer exist.
 */
public record LateReflectionSettings(boolean enabled, double wetGainDb,
									 double lateMatrixGainDb) {
	public static final double MIN_WET_GAIN_DB = -48.0;
	public static final double MAX_WET_GAIN_DB = 12.0;
	public static final double DEFAULT_WET_GAIN_DB = -12.0;
	public static final double MIN_LATE_MATRIX_GAIN_DB = -24.0;
	public static final double MAX_LATE_MATRIX_GAIN_DB = 12.0;
	public static final double DEFAULT_LATE_MATRIX_GAIN_DB = 0.0;

	public static final LateReflectionSettings OFF =
		new LateReflectionSettings(false, DEFAULT_WET_GAIN_DB);

	/** Backward-compatible: the unified matrix is calibrated at 0 dB. */
	public LateReflectionSettings(boolean enabled, double wetGainDb) {
		this(enabled, wetGainDb, DEFAULT_LATE_MATRIX_GAIN_DB);
	}

	public LateReflectionSettings {
		wetGainDb = Double.isFinite(wetGainDb)
			? Math.max(MIN_WET_GAIN_DB, Math.min(MAX_WET_GAIN_DB, wetGainDb))
			: DEFAULT_WET_GAIN_DB;
		lateMatrixGainDb = Double.isFinite(lateMatrixGainDb)
			? Math.max(MIN_LATE_MATRIX_GAIN_DB,
				Math.min(MAX_LATE_MATRIX_GAIN_DB, lateMatrixGainDb))
			: DEFAULT_LATE_MATRIX_GAIN_DB;
	}
}
