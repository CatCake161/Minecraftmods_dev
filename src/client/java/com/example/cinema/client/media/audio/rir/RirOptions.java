package com.example.cinema.client.media.audio.rir;

/**
 * Options for one wave-RIR solve. The request carries the geometry/listener/
 * speakers; options only select the backend and its limits.
 */
public record RirOptions(String engine, int taps, boolean requireGpu) {
	public static final String ENGINE_FDTD = "fdtd";
	public static final String ENGINE_ARD = "ard";
	public static final RirOptions FDTD =
		new RirOptions(ENGINE_FDTD, 0, false);

	public RirOptions {
		engine = engine == null || engine.isBlank() ? ENGINE_FDTD : engine;
		taps = Math.max(0, taps);
	}
}
