package com.example.cinema.client.media.audio.rir;

/**
 * Low/mid-frequency wave solver contract.
 *
 * <p>Implementations run off the audio thread. {@link #solve} may block for
 * seconds or minutes; the caller must not hold audio-thread state. The result
 * is an immutable {@link SpatialRir} that can be published with
 * {@code PartitionedConvolver.swap()} after a hybrid compose.
 */
public interface WaveRirSolver {
	SpatialRir solve(RirRequest request);

	String id();

	boolean available();
}
