package com.example.cinema.client.media.audio.rir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Per-source low-frequency RIRs from one M0 bundle.
 *
 * <p>Reads {@code sim/srcN/R001_out_normalised.wav} for N = 1.. until no more
 * files exist. Source order matches {@code pffdtd/model.json}; the playback
 * side maps it onto the physical direct-source order.
 */
public record LowRirSet(Path bundle, List<Entry> entries) {
	public record Entry(int source, Path file, SpatialRir rir) {
	}

	public LowRirSet {
		entries = entries == null ? List.of() : List.copyOf(entries);
	}

	/** In-memory per-source set, used by the R5 ARD solver. */
	public static LowRirSet of(List<SpatialRir> rirs) {
		List<Entry> entries = new ArrayList<>();
		for (int i = 0; i < rirs.size(); i++) {
			entries.add(new Entry(i + 1, null, rirs.get(i)));
		}
		return new LowRirSet(null, entries);
	}

	/** Global first-arrival sample, used to align all sources to t=0. */
	public int firstArrivalFrame() {
		int first = Integer.MAX_VALUE;
		for (Entry entry : entries) {
			SpatialRir rir = entry.rir();
			for (float[] channel : rir.samples()) {
				for (int i = 0; i < channel.length; i++) {
					if (Math.abs(channel[i]) > 1.0e-4f) {
						first = Math.min(first, i);
						break;
					}
				}
			}
		}
		return first == Integer.MAX_VALUE ? 0 : first;
	}

	public int sampleRate() {
		return entries.isEmpty() ? 0 : entries.get(0).rir().sampleRate();
	}

	public int frames() {
		int frames = 0;
		for (Entry entry : entries) {
			frames = Math.max(frames, entry.rir().frames());
		}
		return frames;
	}
}
