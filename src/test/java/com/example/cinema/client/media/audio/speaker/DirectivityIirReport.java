package com.example.cinema.client.media.audio.speaker;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Runs the directivity-IIR feasibility study and prints a Markdown report.
 *
 * <p>Analysis only: no game bootstrap and no production code path changes.
 * Target curves come from the real
 * {@link SpeakerDataProfile#gainDb(double, double, double)}.
 *
 * <p>The measured profiles describe directivity as a separable H + V product
 * (the profile sums the two cuts in dB), so the study fits one cascade per
 * angle on each axis. A direct 2D fit is run on a subset to confirm that the
 * separable composition is equivalent.
 */
public final class DirectivityIirReport {
	private static final double[] EVAL_FREQUENCIES =
		DirectivityIirFit.logGrid(DirectivityIirFit.MIN_HZ, DirectivityIirFit.MAX_HZ,
			DirectivityIirFit.EVAL_PER_OCTAVE);
	private static final double[] FIT_FREQUENCIES =
		DirectivityIirFit.decimate(EVAL_FREQUENCIES, DirectivityIirFit.FIT_STRIDE);
	private static final int DEFAULT_SECTIONS = DirectivityIirFit.MAX_SECTIONS;
	private static final double LOW_BAND_HZ = 100.0;
	private static final double HIGH_BAND_HZ = 10_000.0;

	private record Curve(int profileIndex, double horizontal, double vertical,
						 double[] target, double[][] residualsByCount,
						 double[] millisByCount) {
	}

	private record BucketRow(int step, double millis, double fitRms, double fitP95,
							 double fitMax, double holdRms, double holdP95,
							 double holdMax) {
	}

	private final List<SpeakerDataProfile> profiles;
	private final int maxSections;
	private final double smoothOctaves;
	private final List<Curve> horizontalCurves = new ArrayList<>();
	private final List<Curve> verticalCurves = new ArrayList<>();
	private final List<BucketRow> bucketRows = new ArrayList<>();
	private final List<Curve> direct2dCurves = new ArrayList<>();

	private DirectivityIirReport(List<SpeakerDataProfile> profiles, int maxSections,
								 double smoothOctaves) {
		this.profiles = profiles;
		this.maxSections = maxSections;
		this.smoothOctaves = smoothOctaves;
	}

	public static void main(String[] args) throws IOException {
		Path directory = Path.of("run", "cinema", "speaker_data", "profiles");
		int limit = 0;
		int denseProfiles = 0;
		int maxSections = DEFAULT_SECTIONS;
		double smoothOctaves = 0.0;
		int direct2dProfiles = 0;
		Path out = Path.of("build", "reports", "directivity-iir-budget.md");
		for (int i = 0; i < args.length; i++) {
			switch (args[i]) {
				case "--profiles" -> directory = Path.of(args[++i]);
				case "--limit" -> limit = Integer.parseInt(args[++i]);
				case "--dense-profiles" -> denseProfiles = Integer.parseInt(args[++i]);
				case "--direct-2d-profiles" -> direct2dProfiles = Integer.parseInt(args[++i]);
				case "--max-sections" -> maxSections = Integer.parseInt(args[++i]);
				case "--smooth-octaves" -> smoothOctaves = Double.parseDouble(args[++i]);
				case "--out" -> out = Path.of(args[++i]);
				default -> throw new IllegalArgumentException("unknown argument: " + args[i]);
			}
		}
		if (!Files.isDirectory(directory)) {
			System.err.println("no speaker profile directory: " + directory.toAbsolutePath());
			return;
		}
		List<SpeakerDataProfile> profiles = DirectivityIirFit.loadProfiles(directory);
		profiles.removeIf(profile -> profile.pattern() == SpeakerDataProfile.Pattern.OMNI
			|| profile.pattern() == SpeakerDataProfile.Pattern.UNMEASURED);
		if (limit > 0 && profiles.size() > limit) {
			profiles = new ArrayList<>(profiles.subList(0, limit));
		}
		DirectivityIirReport report = new DirectivityIirReport(profiles,
			Math.max(1, Math.min(12, maxSections)), Math.max(0.0, smoothOctaves));
		report.runCoarseScan();
		if (direct2dProfiles > 0) {
			report.runDirect2dScan(direct2dProfiles);
		}
		if (denseProfiles > 0) {
			report.runDenseScan(denseProfiles);
		}
		String markdown = report.render(directory, denseProfiles, direct2dProfiles);
		System.out.println(markdown);
		Files.createDirectories(out.toAbsolutePath().getParent());
		Files.writeString(out, markdown, StandardCharsets.UTF_8);
	}

	// ------------------------------------------------------------------
	// Coarse scan: every profile, 30 degree angle grid.
	// ------------------------------------------------------------------

	private void runCoarseScan() {
		int count = profiles.size();
		Curve[][] horizontal = new Curve[count][];
		Curve[][] vertical = new Curve[count][];
		java.util.stream.IntStream.range(0, count).parallel().forEach(index -> {
			Curve[] h = new Curve[13];
			Curve[] v = new Curve[7];
			int hi = 0;
			for (int angle = -180; angle <= 180; angle += 30) {
				h[hi++] = fitCurve(index, angle, 0.0);
			}
			int vi = 0;
			for (int angle = -90; angle <= 90; angle += 30) {
				v[vi++] = fitCurve(index, 0.0, angle);
			}
			horizontal[index] = h;
			vertical[index] = v;
		});
		for (int i = 0; i < count; i++) {
			java.util.Collections.addAll(horizontalCurves, horizontal[i]);
			java.util.Collections.addAll(verticalCurves, vertical[i]);
		}
		System.err.println("coarse: " + count + " profiles");
	}

	private Curve fitCurve(int profileIndex, double horizontal, double vertical) {
		SpeakerDataProfile profile = profiles.get(profileIndex);
		double[] fitTarget = targetCurve(profile, horizontal, vertical, FIT_FREQUENCIES);
		DirectivityIirFit.Fit fit = DirectivityIirFit.fitCurve(
			fitTarget, FIT_FREQUENCIES, maxSections);
		double[] target = targetCurve(profile, horizontal, vertical, EVAL_FREQUENCIES);
		double[][] residuals = new double[maxSections][];
		for (int k = 1; k <= maxSections; k++) {
			residuals[k - 1] = predictResiduals(fit.sectionsByCount[k - 1], target);
		}
		return new Curve(profileIndex, horizontal, vertical, target, residuals,
			fit.millisByCount);
	}

	private static double[] predictResiduals(DirectivityIirFit.Section[] sections,
											 double[] target) {
		DirectivityIirFit.GridTables tables =
			DirectivityIirFit.tables(EVAL_FREQUENCIES);
		double[] errors = new double[EVAL_FREQUENCIES.length];
		for (int i = 0; i < EVAL_FREQUENCIES.length; i++) {
			errors[i] = DirectivityIirFit.cascadeDb(sections, tables, i) - target[i];
		}
		return errors;
	}

	private double[] targetCurve(SpeakerDataProfile profile, double horizontal,
								 double vertical, double[] frequencies) {
		double[] target = new double[frequencies.length];
		for (int i = 0; i < frequencies.length; i++) {
			target[i] = profile.gainDb(horizontal, vertical, frequencies[i]);
		}
		if (smoothOctaves <= 0.0) {
			return target;
		}
		return smooth(target, frequencies, smoothOctaves);
	}

	/** Boxcar smoothing over a bandwidth in octaves; removes measurement ripple. */
	private static double[] smooth(double[] values, double[] frequencies,
								   double octaves) {
		double halfWidth = octaves / 2.0;
		double[] result = new double[values.length];
		for (int i = 0; i < values.length; i++) {
			double sum = 0.0;
			int count = 0;
			for (int j = 0; j < values.length; j++) {
				double distance = Math.log(frequencies[j] / frequencies[i])
					/ Math.log(2.0);
				if (Math.abs(distance) <= halfWidth) {
					sum += values[j];
					count++;
				}
			}
			result[i] = count > 0 ? sum / count : values[i];
		}
		return result;
	}

	// ------------------------------------------------------------------
	// Direct 2D fits: validates the separable composition.
	// ------------------------------------------------------------------

	private void runDirect2dScan(int subsetSize) {
		int count = Math.min(subsetSize, profiles.size());
		Curve[][] results = new Curve[count][];
		java.util.stream.IntStream.range(0, count).parallel().forEach(p -> {
			List<Curve> curves = new ArrayList<>();
			for (int h = -180; h < 180; h += 45) {
				for (int v = -90; v <= 90; v += 45) {
					curves.add(fitCurve(p, h, v));
				}
			}
			results[p] = curves.toArray(new Curve[0]);
		});
		for (Curve[] result : results) {
			java.util.Collections.addAll(direct2dCurves, result);
		}
		System.err.println("2d: " + count + " profiles");
	}

	// ------------------------------------------------------------------
	// Dense scan: all buckets at 5 and 2 degrees on a profile subset.
	// ------------------------------------------------------------------

	private void runDenseScan(int subsetSize) {
		int count = Math.min(subsetSize, profiles.size());
		java.util.concurrent.atomic.AtomicReferenceArray<List<BucketRow>> results =
			new java.util.concurrent.atomic.AtomicReferenceArray<>(count);
		java.util.stream.IntStream.range(0, count).parallel().forEach(p -> {
			List<BucketRow> rows = new ArrayList<>();
			for (int step : new int[]{5, 2}) {
				for (int angle = 0; angle < 360; angle += step) {
					double center = angle > 180 ? angle - 360 : angle;
					rows.add(fitBucket(p, center, 0.0, step, true));
				}
				for (int angle = -90; angle <= 90; angle += step) {
					rows.add(fitBucket(p, 0.0, angle, step, false));
				}
			}
			results.set(p, rows);
		});
		for (int p = 0; p < count; p++) {
			bucketRows.addAll(results.get(p));
		}
		System.err.println("dense: " + count + " profiles");
	}

	private BucketRow fitBucket(int profileIndex, double horizontal, double vertical,
							   int step, boolean horizontalAxis) {
		Curve curve = fitCurve(profileIndex, horizontal, vertical);
		double[] residuals = curve.residualsByCount()[maxSections - 1];
		double[] centerTarget = targetCurve(profiles.get(profileIndex), horizontal,
			vertical, EVAL_FREQUENCIES);
		// Hold error: the bucket caches the filter designed at its centre and
		// applies it to the inner directions of the bucket.
		double[] hold = new double[EVAL_FREQUENCIES.length];
		for (int offset = -step / 2; offset <= step / 2; offset++) {
			if (offset == 0) {
				continue;
			}
			double h = horizontalAxis ? horizontal + offset : horizontal;
			double v = horizontalAxis ? vertical : vertical + offset;
			double[] inner = targetCurve(profiles.get(profileIndex), h, v,
				EVAL_FREQUENCIES);
			for (int i = 0; i < hold.length; i++) {
				double fit = residuals[i] + centerTarget[i];
				hold[i] = Math.max(hold[i], Math.abs(fit - inner[i]));
			}
		}
		return new BucketRow(step, curve.millisByCount()[maxSections - 1],
			DirectivityIirFit.rms(residuals),
			DirectivityIirFit.percentile(abs(residuals), 0.95), maxAbs(residuals),
			DirectivityIirFit.rms(hold),
			DirectivityIirFit.percentile(hold, 0.95), maxAbs(hold));
	}

	// ------------------------------------------------------------------
	// Rendering.
	// ------------------------------------------------------------------

	private String render(Path directory, int denseProfiles, int direct2dProfiles) {
		StringBuilder out = new StringBuilder();
		out.append("# Directivity IIR budget (RBJ biquad feasibility)\n\n");
		out.append("Generated by `").append(DirectivityIirReport.class.getSimpleName())
			.append("` from `").append(directory.toAbsolutePath()).append("`.\n\n");
		out.append("- Profiles analysed: **").append(profiles.size());
		out.append("** measured profiles (omni/unmeasured are exactly 0 dB)\n");
		out.append("- Target: `SpeakerDataProfile.gainDb(h, v, f)`, ").append(
			EVAL_FREQUENCIES.length).append(" log-spaced points from ")
			.append(fmt(1, DirectivityIirFit.MIN_HZ)).append(" Hz to ")
			.append(fmt(0, DirectivityIirFit.MAX_HZ))
			.append(" Hz, 48 kHz sample rate\n");
		out.append("- Fit: RBJ peaking / low-shelf / high-shelf, least squares in dB, ")
			.append("1..").append(maxSections).append(" sections per chain\n");
		out.append("- Coarse grid: H every 30 deg (-180..180), V every 30 deg ")
			.append("(-90..90)\n");
		if (smoothOctaves > 0.0) {
			out.append("- Target smoothed with a boxcar of ")
				.append(fmt(3, smoothOctaves)).append(" octave sigma\n");
		}
		out.append('\n');

		out.append("## 1. Error vs section count (one H or V cut)\n\n");
		out.append("| sections | samples | RMS dB | p95 dB | max dB | >6 dB | >10 dB | ")
			.append("design ms | p95<1 & max<2 | median sections to target (")
			.append(maxSections + 1).append(" = not met) |\n");
		out.append("|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|\n");
		for (int k = 1; k <= maxSections; k++) {
			double[] errors = axisErrors(k);
			out.append(String.format(Locale.ROOT,
				"| %d | %d | %.3f | %.3f | %.3f | %.2f%% | %.3f%% | %.1f | %.1f%% | %.1f |%n",
				k, errors.length, DirectivityIirFit.rms(errors),
				DirectivityIirFit.percentile(abs(errors), 0.95), maxAbs(errors),
				shareAbove(errors, 6.0) * 100.0, shareAbove(errors, 10.0) * 100.0,
				meanMillis(k), meetingPercent(k) * 100.0, medianSectionsToTarget()));
		}

		out.append("\nSame table restricted to the ").append(fmt(0, LOW_BAND_HZ))
			.append(" Hz - ").append(fmt(0, HIGH_BAND_HZ)).append(" Hz band:\n\n");
		out.append("| sections | samples | RMS dB | p95 dB | max dB | p95<1 & max<2 |\n");
		out.append("|---:|---:|---:|---:|---:|---:|\n");
		for (int k = 1; k <= maxSections; k++) {
			double[] errors = bandErrors(k, firstIndexAtOrAbove(LOW_BAND_HZ),
				lastIndexAtOrBelow(HIGH_BAND_HZ));
			out.append(String.format(Locale.ROOT,
				"| %d | %d | %.3f | %.3f | %.3f | %.1f%% |%n",
				k, errors.length, DirectivityIirFit.rms(errors),
				DirectivityIirFit.percentile(abs(errors), 0.95), maxAbs(errors),
				meetingPercentInBand(k, LOW_BAND_HZ, HIGH_BAND_HZ) * 100.0));
		}

		out.append("\n## 2. Where the error lives (4 sections per cut)\n\n");
		out.append("| band | RMS dB | p95 dB | max dB |\n");
		out.append("|---|---:|---:|---:|\n");
		double[] errors4 = axisErrors(4);
		int lowIndex = firstIndexAtOrAbove(LOW_BAND_HZ);
		int highIndex = lastIndexAtOrBelow(HIGH_BAND_HZ);
		out.append(String.format(Locale.ROOT, "| 20 Hz - 20 kHz | %.3f | %.3f | %.3f |%n",
			DirectivityIirFit.rms(errors4),
			DirectivityIirFit.percentile(abs(errors4), 0.95), maxAbs(errors4)));
		double[] inBand = bandErrors(4, lowIndex, highIndex);
		out.append(String.format(Locale.ROOT, "| %.0f Hz - %.0f Hz | %.3f | %.3f | %.3f |%n",
			LOW_BAND_HZ, HIGH_BAND_HZ, DirectivityIirFit.rms(inBand),
			DirectivityIirFit.percentile(abs(inBand), 0.95), maxAbs(inBand)));
		double[] lowBand = bandErrors(4, 0, firstIndexAtOrAbove(200.0));
		out.append(String.format(Locale.ROOT, "| 20 Hz - 200 Hz | %.3f | %.3f | %.3f |%n",
			DirectivityIirFit.rms(lowBand),
			DirectivityIirFit.percentile(abs(lowBand), 0.95), maxAbs(lowBand)));
		double[] topBand = bandErrors(4, firstIndexAtOrAbove(10_000.0),
			EVAL_FREQUENCIES.length - 1);
		out.append(String.format(Locale.ROOT, "| 10 kHz - 20 kHz | %.3f | %.3f | %.3f |%n",
			DirectivityIirFit.rms(topBand),
			DirectivityIirFit.percentile(abs(topBand), 0.95), maxAbs(topBand)));

		out.append("\nRestricted to the audible directivity region (")
			.append(fmt(0, LOW_BAND_HZ)).append(" Hz - ").append(fmt(0, HIGH_BAND_HZ))
			.append(" Hz and target >= -20 dB, i.e. directions that radiate):\n\n");
		out.append("| sections | samples | RMS dB | p95 dB | max dB |\n");
		out.append("|---:|---:|---:|---:|---:|\n");
		for (int k = 1; k <= maxSections; k++) {
			double[] errors = audibleErrors(k, -20.0);
			out.append(String.format(Locale.ROOT, "| %d | %d | %.3f | %.3f | %.3f |%n",
				k, errors.length, DirectivityIirFit.rms(errors),
				DirectivityIirFit.percentile(abs(errors), 0.95), maxAbs(errors)));
		}

		out.append("\n## 3. Per speaker type (one H or V cut)\n\n");
		out.append("| type | profiles | RMS@4 | p95@4 | max@4 | p95@6 | max@6 | ")
			.append("meets target@6 |\n");
		out.append("|---|---:|---:|---:|---:|---:|---:|---:|\n");
		for (String type : new String[]{"bookshelf", "center", "floorstanding", "subwoofer"}) {
			double[] typeErrors4 = axisErrorsForType(4, type);
			if (typeErrors4.length == 0) {
				continue;
			}
			double[] typeErrors6 = axisErrorsForType(maxSections, type);
			out.append(String.format(Locale.ROOT,
				"| %s | %d | %.3f | %.3f | %.3f | %.3f | %.3f | %.1f%% |%n",
				type, countType(type), DirectivityIirFit.rms(typeErrors4),
				DirectivityIirFit.percentile(abs(typeErrors4), 0.95),
				maxAbs(typeErrors4),
				DirectivityIirFit.percentile(abs(typeErrors6), 0.95),
				maxAbs(typeErrors6),
				meetingPercentForType(maxSections, type) * 100.0));
		}

		out.append("\n## 4. Composite 2D error (separable H + V chains)\n\n");
		out.append("| H sections | V sections | total | RMS dB | p95 dB | max dB |\n");
		out.append("|---:|---:|---:|---:|---:|---:|\n");
		int[][] budgets = {{1, 1}, {2, 1}, {3, 1}, {2, 2}, {3, 2}, {3, 3}, {4, 4},
			{5, 5}, {6, 6}};
		for (int[] budget : budgets) {
			if (budget[0] > maxSections || budget[1] > maxSections) {
				continue;
			}
			double[] errors = composeErrors(budget[0], budget[1]);
			out.append(String.format(Locale.ROOT,
				"| %d | %d | %d | %.3f | %.3f | %.3f |%n",
				budget[0], budget[1], budget[0] + budget[1],
				DirectivityIirFit.rms(errors),
				DirectivityIirFit.percentile(abs(errors), 0.95), maxAbs(errors)));
		}
		if (direct2dProfiles > 0 && !direct2dCurves.isEmpty()) {
			double[] direct6 = direct2dErrors(maxSections);
			double[] direct4 = direct2dErrors(4);
			out.append('\n');
			out.append("Direct 2D fits on ").append(Math.min(direct2dProfiles,
				profiles.size())).append(" profiles (H x V grid, 45 deg):\n\n");
			out.append("| mode | sections | curves | RMS dB | p95 dB | max dB |\n");
			out.append("|---|---:|---:|---:|---:|---:|\n");
			out.append(String.format(Locale.ROOT,
				"| direct 2D | 4 | %d | %.3f | %.3f | %.3f |%n", direct2dCurves.size(),
				DirectivityIirFit.rms(direct4),
				DirectivityIirFit.percentile(abs(direct4), 0.95), maxAbs(direct4)));
			out.append(String.format(Locale.ROOT,
				"| direct 2D | 6 | %d | %.3f | %.3f | %.3f |%n", direct2dCurves.size(),
				DirectivityIirFit.rms(direct6),
				DirectivityIirFit.percentile(abs(direct6), 0.95), maxAbs(direct6)));
		}

		out.append("\n## 5. Worst speakers (horizontal cuts, 4 sections)\n\n");
		out.append("| profile | type | RMS dB | p95 dB | max dB |\n");
		out.append("|---|---|---:|---:|---:|\n");
		for (String row : worstProfiles(4)) {
			out.append(row).append('\n');
		}

		out.append("\n## 6. Cache and angular binning\n\n");
		int cache5 = profiles.size() * (72 + 37);
		int cache2 = profiles.size() * (180 + 91);
		out.append("- Separable cache at 5 deg: ").append(profiles.size())
			.append(" profiles x (72 H + 37 V) = **").append(cache5).append("** chains");
		out.append(" (a 2D cache would be ").append(profiles.size())
			.append(" x 2664 = ").append(profiles.size() * 2664).append(")\n");
		out.append("- Separable cache at 2 deg: ").append(profiles.size())
			.append(" profiles x (180 H + 91 V) = **").append(cache2).append("** chains");
		out.append(" (a 2D cache would be ").append(profiles.size())
			.append(" x 16380 = ").append(profiles.size() * 16380).append(")\n");
		out.append("- Each chain stores ").append(maxSections)
			.append(" x 5 coefficients + state = ")
			.append(maxSections * 5 * 8).append(" bytes of coefficients + ")
			.append(maxSections * 4 * 8).append(" bytes of state per tap\n\n");
		if (denseProfiles > 0 && !bucketRows.isEmpty()) {
			out.append("Dense scan over ").append(Math.min(denseProfiles,
				profiles.size())).append(" profiles. Hold = filter designed at the")
				.append(" bucket centre vs the exact target at +-half-step.\n\n");
			out.append("| bucket | chains | fit RMS | fit p95 | fit max | hold RMS");
			out.append(" | hold p95 | hold max | design ms |\n");
			out.append("|---:|---:|---:|---:|---:|---:|---:|---:|---:|\n");
			for (int step : new int[]{5, 2}) {
				List<BucketRow> rows = new ArrayList<>();
				for (BucketRow row : bucketRows) {
					if (row.step() == step) {
						rows.add(row);
					}
				}
				if (rows.isEmpty()) {
					continue;
				}
				double[] fitRms = new double[rows.size()];
				double[] fitP95 = new double[rows.size()];
				double[] fitMax = new double[rows.size()];
				double[] holdRms = new double[rows.size()];
				double[] holdP95 = new double[rows.size()];
				double[] holdMax = new double[rows.size()];
				double millis = 0.0;
				for (int i = 0; i < rows.size(); i++) {
					BucketRow row = rows.get(i);
					fitRms[i] = row.fitRms();
					fitP95[i] = row.fitP95();
					fitMax[i] = row.fitMax();
					holdRms[i] = row.holdRms();
					holdP95[i] = row.holdP95();
					holdMax[i] = row.holdMax();
					millis += row.millis();
				}
				out.append(String.format(Locale.ROOT,
					"| %d deg | %d | %.3f | %.3f | %.3f | %.3f | %.3f | %.3f | %.2f |%n",
					step, rows.size(),
					DirectivityIirFit.rms(fitRms),
					DirectivityIirFit.percentile(fitP95, 0.95), maxAbs(fitMax),
					DirectivityIirFit.rms(holdRms),
					DirectivityIirFit.percentile(holdP95, 0.95), maxAbs(holdMax),
					millis / rows.size()));
			}
			out.append('\n');
		}
		return out.toString();
	}

	// ------------------------------------------------------------------
	// Statistics.
	// ------------------------------------------------------------------

	private double[] axisErrors(int sections) {
		List<double[]> all = new ArrayList<>();
		for (Curve curve : horizontalCurves) {
			all.add(curve.residualsByCount()[sections - 1]);
		}
		for (Curve curve : verticalCurves) {
			all.add(curve.residualsByCount()[sections - 1]);
		}
		return flatten(all);
	}

	private double[] bandErrors(int sections, int from, int to) {
		List<double[]> all = new ArrayList<>();
		for (Curve curve : horizontalCurves) {
			all.add(slice(curve.residualsByCount()[sections - 1], from, to));
		}
		for (Curve curve : verticalCurves) {
			all.add(slice(curve.residualsByCount()[sections - 1], from, to));
		}
		return flatten(all);
	}

	private double[] audibleErrors(int sections, double floorDb) {
		int from = firstIndexAtOrAbove(LOW_BAND_HZ);
		int to = lastIndexAtOrBelow(HIGH_BAND_HZ);
		List<double[]> all = new ArrayList<>();
		for (Curve curve : horizontalCurves) {
			all.add(masked(curve, sections, from, to, floorDb));
		}
		for (Curve curve : verticalCurves) {
			all.add(masked(curve, sections, from, to, floorDb));
		}
		return flatten(all);
	}

	private static double[] masked(Curve curve, int sections, int from, int to,
								   double floorDb) {
		double[] residual = curve.residualsByCount()[sections - 1];
		double[] target = curve.target();
		int end = Math.max(from, Math.min(target.length - 1, to));
		double[] kept = new double[end - from + 1];
		int count = 0;
		for (int i = from; i <= end; i++) {
			if (target[i] >= floorDb) {
				kept[count++] = residual[i];
			}
		}
		return java.util.Arrays.copyOf(kept, count);
	}

	private double[] axisErrorsForType(int sections, String type) {
		List<double[]> all = new ArrayList<>();
		for (Curve curve : horizontalCurves) {
			if (typeOf(curve).equals(type)) {
				all.add(curve.residualsByCount()[sections - 1]);
			}
		}
		for (Curve curve : verticalCurves) {
			if (typeOf(curve).equals(type)) {
				all.add(curve.residualsByCount()[sections - 1]);
			}
		}
		return flatten(all);
	}

	private String typeOf(Curve curve) {
		return DirectivityIirFit.typeLabel(profiles.get(curve.profileIndex()));
	}

	private int countType(String type) {
		int count = 0;
		for (SpeakerDataProfile profile : profiles) {
			if (DirectivityIirFit.typeLabel(profile).equals(type)) {
				count++;
			}
		}
		return count;
	}

	private double meanMillis(int sections) {
		double sum = 0.0;
		int count = 0;
		for (Curve curve : horizontalCurves) {
			sum += curve.millisByCount()[sections - 1];
			count++;
		}
		for (Curve curve : verticalCurves) {
			sum += curve.millisByCount()[sections - 1];
			count++;
		}
		return count == 0 ? 0.0 : sum / count;
	}

	private double meetingPercent(int sections) {
		int met = 0;
		int total = 0;
		for (Curve curve : horizontalCurves) {
			total++;
			if (meetsTarget(curve.residualsByCount()[sections - 1])) {
				met++;
			}
		}
		for (Curve curve : verticalCurves) {
			total++;
			if (meetsTarget(curve.residualsByCount()[sections - 1])) {
				met++;
			}
		}
		return total == 0 ? 0.0 : (double) met / total;
	}

	private double meetingPercentInBand(int sections, double lowHz, double highHz) {
		int from = firstIndexAtOrAbove(lowHz);
		int to = lastIndexAtOrBelow(highHz);
		int met = 0;
		int total = 0;
		for (Curve curve : horizontalCurves) {
			total++;
			if (meetsTarget(slice(curve.residualsByCount()[sections - 1], from, to))) {
				met++;
			}
		}
		for (Curve curve : verticalCurves) {
			total++;
			if (meetsTarget(slice(curve.residualsByCount()[sections - 1], from, to))) {
				met++;
			}
		}
		return total == 0 ? 0.0 : (double) met / total;
	}

	private double meetingPercentForType(int sections, String type) {		int met = 0;
		int total = 0;
		for (Curve curve : horizontalCurves) {
			if (!typeOf(curve).equals(type)) {
				continue;
			}
			total++;
			if (meetsTarget(curve.residualsByCount()[sections - 1])) {
				met++;
			}
		}
		for (Curve curve : verticalCurves) {
			if (!typeOf(curve).equals(type)) {
				continue;
			}
			total++;
			if (meetsTarget(curve.residualsByCount()[sections - 1])) {
				met++;
			}
		}
		return total == 0 ? 0.0 : (double) met / total;
	}

	private static double shareAbove(double[] values, double threshold) {
		if (values.length == 0) {
			return 0.0;
		}
		int count = 0;
		for (double value : values) {
			if (Math.abs(value) > threshold) {
				count++;
			}
		}
		return (double) count / values.length;
	}

	private static boolean meetsTarget(double[] errors) {
		return DirectivityIirFit.percentile(abs(errors), 0.95) < 1.0
			&& maxAbs(errors) < 2.0;
	}

	/** Median number of sections a curve needs to hit the acceptance target. */
	private double medianSectionsToTarget() {
		List<Double> required = new ArrayList<>();
		for (Curve curve : horizontalCurves) {
			required.add(requiredSections(curve));
		}
		for (Curve curve : verticalCurves) {
			required.add(requiredSections(curve));
		}
		required.sort(Double::compare);
		if (required.isEmpty()) {
			return 0.0;
		}
		int middle = required.size() / 2;
		return required.get(middle);
	}

	private double requiredSections(Curve curve) {
		for (int k = 1; k <= maxSections; k++) {
			if (meetsTarget(curve.residualsByCount()[k - 1])) {
				return k;
			}
		}
		return maxSections + 1.0;
	}

	private double[] composeErrors(int horizontalSections, int verticalSections) {
		List<double[]> composite = new ArrayList<>();
		for (Curve horizontal : horizontalCurves) {
			for (Curve vertical : verticalCurves) {
				if (horizontal.profileIndex() != vertical.profileIndex()) {
					continue;
				}
				double[] h = horizontal.residualsByCount()[horizontalSections - 1];
				double[] v = vertical.residualsByCount()[verticalSections - 1];
				double[] sum = new double[h.length];
				for (int i = 0; i < sum.length; i++) {
					sum[i] = h[i] + v[i];
				}
				composite.add(sum);
			}
		}
		return flatten(composite);
	}

	private List<String> worstProfiles(int sections) {
		Map<Integer, double[]> byProfile = new LinkedHashMap<>();
		for (Curve curve : horizontalCurves) {
			double[] error = curve.residualsByCount()[sections - 1];
			double p95 = DirectivityIirFit.percentile(abs(error), 0.95);
			double[] row = byProfile.computeIfAbsent(curve.profileIndex(),
				key -> new double[]{0.0, 0.0, 0.0, 0.0});
			row[0] = Math.max(row[0], p95);
			row[1] = Math.max(row[1], maxAbs(error));
			row[2] = Math.max(row[2], DirectivityIirFit.rms(error));
			row[3] = p95;
		}
		List<Map.Entry<Integer, double[]>> rows = new ArrayList<>(byProfile.entrySet());
		rows.sort((a, b) -> Double.compare(b.getValue()[3], a.getValue()[3]));
		List<String> lines = new ArrayList<>();
		for (int i = 0; i < Math.min(10, rows.size()); i++) {
			Map.Entry<Integer, double[]> row = rows.get(i);
			SpeakerDataProfile profile = profiles.get(row.getKey());
			lines.add(String.format(Locale.ROOT, "| %s | %s | %.3f | %.3f | %.3f |",
				profile.name(), DirectivityIirFit.typeLabel(profile),
				row.getValue()[2], row.getValue()[0], row.getValue()[1]));
		}
		return lines;
	}

	private double[] direct2dErrors(int sections) {
		List<double[]> all = new ArrayList<>();
		for (Curve curve : direct2dCurves) {
			all.add(curve.residualsByCount()[sections - 1]);
		}
		return flatten(all);
	}

	private static int firstIndexAtOrAbove(double frequency) {
		for (int i = 0; i < EVAL_FREQUENCIES.length; i++) {
			if (EVAL_FREQUENCIES[i] >= frequency) {
				return i;
			}
		}
		return EVAL_FREQUENCIES.length - 1;
	}

	private static int lastIndexAtOrBelow(double frequency) {
		for (int i = EVAL_FREQUENCIES.length - 1; i >= 0; i--) {
			if (EVAL_FREQUENCIES[i] <= frequency) {
				return i;
			}
		}
		return 0;
	}

	private static double[] slice(double[] values, int from, int to) {
		int end = Math.max(from, Math.min(values.length - 1, to));
		return java.util.Arrays.copyOfRange(values, from, end + 1);
	}

	private static String fmt(int decimals, double value) {
		return String.format(Locale.ROOT, "%." + decimals + "f", value);
	}

	private static double[] flatten(List<double[]> curves) {
		int total = 0;
		for (double[] curve : curves) {
			total += curve.length;
		}
		double[] all = new double[total];
		int index = 0;
		for (double[] curve : curves) {
			System.arraycopy(curve, 0, all, index, curve.length);
			index += curve.length;
		}
		return all;
	}

	private static double[] abs(double[] values) {
		double[] result = new double[values.length];
		for (int i = 0; i < values.length; i++) {
			result[i] = Math.abs(values[i]);
		}
		return result;
	}

	private static double maxAbs(double[] values) {
		double max = 0.0;
		for (double value : values) {
			max = Math.max(max, Math.abs(value));
		}
		return max;
	}
}
