package com.example.cinema.client.media.audio.dsp;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Splits the ray-traced late field into structural peaks and a diffuse bed.
 *
 * <p>R4 keeps strong specular clusters (parallel-wall flutter, rear-wall
 * slaps, long-corridor echoes) as discrete peak taps, while the rest becomes
 * the EDR/diffuse bed. The split is amplitude-based and does not need another
 * CUDA pass: it works on the already merged {@link RtLateFieldBins.BinTap}
 * list.
 *
 * <p>A tap is a peak when its gain is at least {@code thresholdDb} above the
 * median tap gain and its delay is within {@code maxPeakDelaySeconds}. Peaks
 * are capped and sorted strongest-first; every tap ends up in exactly one
 * output list.
 */
public final class RtPeakSplit {
	public record Params(int maxPeaks, double thresholdDb,
						  double maxPeakDelaySeconds,
						  double specularScatterMax) {
		public Params(int maxPeaks, double thresholdDb,
					  double maxPeakDelaySeconds) {
			this(maxPeaks, thresholdDb, maxPeakDelaySeconds, 0.35);
		}

		public Params {
			maxPeaks = Math.max(0, maxPeaks);
			thresholdDb = Double.isFinite(thresholdDb) ? thresholdDb : 12.0;
			maxPeakDelaySeconds = Double.isFinite(maxPeakDelaySeconds)
				? Math.max(0.0, maxPeakDelaySeconds) : 0.25;
			specularScatterMax = Double.isFinite(specularScatterMax)
				? Math.max(0.0, Math.min(1.0, specularScatterMax)) : 0.35;
		}

		public static Params defaults() {
			return new Params(64, 12.0, 0.25, 0.35);
		}
	}

	public record Result(List<RtLateFieldBins.BinTap> peaks,
						 List<RtLateFieldBins.BinTap> diffuse) {
		public Result {
			peaks = peaks == null ? List.of() : List.copyOf(peaks);
			diffuse = diffuse == null ? List.of() : List.copyOf(diffuse);
		}
	}

	private RtPeakSplit() {
	}

	public static Result split(List<RtLateFieldBins.BinTap> taps,
							   Params params) {
		if (taps == null || taps.isEmpty()) {
			return new Result(List.of(), List.of());
		}
		Params p = params == null ? Params.defaults() : params;
		double[] gains = new double[taps.size()];
		for (int i = 0; i < taps.size(); i++) {
			gains[i] = Math.max(0.0, taps.get(i).gain());
		}
		double median = median(gains);
		double threshold = median * Math.pow(10.0, p.thresholdDb() / 20.0);
		List<RtLateFieldBins.BinTap> peaks = new ArrayList<>();
		List<RtLateFieldBins.BinTap> diffuse = new ArrayList<>();
		for (RtLateFieldBins.BinTap tap : taps) {
			boolean strong = tap.gain() >= threshold;
			boolean early = tap.delaySeconds() <= p.maxPeakDelaySeconds();
			boolean specular = tap.scatter() <= p.specularScatterMax();
			if (strong && (early || specular)) {
				peaks.add(tap);
			} else {
				diffuse.add(tap);
			}
		}
		peaks.sort(Comparator.comparingDouble(
			(RtLateFieldBins.BinTap tap) -> -tap.gain()));
		if (peaks.size() > p.maxPeaks()) {
			List<RtLateFieldBins.BinTap> kept =
				new ArrayList<>(peaks.subList(0, p.maxPeaks()));
			diffuse.addAll(peaks.subList(p.maxPeaks(), peaks.size()));
			peaks = kept;
		}
		return new Result(peaks, diffuse);
	}

	private static double median(double[] values) {
		if (values.length == 0) {
			return 0.0;
		}
		double[] sorted = values.clone();
		java.util.Arrays.sort(sorted);
		int middle = sorted.length / 2;
		return sorted.length % 2 == 0
			? 0.5 * (sorted[middle - 1] + sorted[middle]) : sorted[middle];
	}
}
