package com.example.cinema.client.media.audio.speaker;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Offline feasibility study for the per-direction "directivity IIR".
 *
 * <p>This is analysis-only code. It loads the measured speaker profiles from
 * {@code <game>/cinema/speaker_data/profiles}, evaluates the real
 * {@link SpeakerDataProfile#gainDb(double, double, double)} on the measured
 * frequency grid, and fits RBJ peaking / low-shelf / high-shelf biquad
 * cascades of 1..6 sections by damped least squares (Levenberg-Marquardt).
 *
 * <p>Run it with the {@code directivityIirReport} Gradle task, see
 * {@code docs/examples/directivity_iir/README.md}.
 */
final class DirectivityIirFit {
	static final double SAMPLE_RATE = 48_000.0;
	static final double MIN_HZ = 20.5;
	static final double MAX_HZ = 19_999.5;
	static final int EVAL_PER_OCTAVE = 24;
	static final int FIT_STRIDE = 2;
	static final int MAX_SECTIONS = 6;
	static final double MIN_F0 = 15.0;
	static final double MAX_F0 = 21_000.0;
	static final double LOG_MIN_F0 = Math.log10(MIN_F0) + 1.0e-4;
	static final double LOG_MAX_F0 = Math.log10(MAX_F0) - 1.0e-4;
	static final double MIN_SHAPE = 0.30;
	static final double MAX_SHAPE = 20.0;
	static final double MIN_SHELF_SLOPE = 0.30;
	static final double MAX_SHELF_SLOPE = 2.0;
	static final double MIN_GAIN_DB = -60.0;
	static final double MAX_GAIN_DB = 60.0;

	enum SectionType {
		PEAK,
		LOW_SHELF,
		HIGH_SHELF
	}

	private DirectivityIirFit() {
	}

	// ------------------------------------------------------------------
	// Biquad magnitude response (RBJ audio EQ cookbook, normalized a0 = 1).
	// ------------------------------------------------------------------

	static final class Section {
		SectionType type = SectionType.PEAK;
		/** Center / corner frequency in Hz. */
		double f0 = 1_000.0;
		/** Q for peaking, shelf slope S for the shelf types. */
		double shape = 1.0;
		/** Gain in dB (peaking: boost/cut, shelf: shelf gain). */
		double gainDb = 0.0;

		double[] coefficients() {
			double w0 = 2.0 * Math.PI * clamp(f0, MIN_F0, MAX_F0) / SAMPLE_RATE;
			double cw = Math.cos(w0);
			double sw = Math.sin(w0);
			double a = Math.pow(10.0, gainDb / 40.0);
			double b0;
			double b1;
			double b2;
			double a0;
			double a1;
			double a2;
			double boundedShape = clamp(shape, minShape(), maxShape());
			switch (type) {
				case PEAK -> {
					double alpha = sw / (2.0 * boundedShape);
					b0 = 1.0 + alpha * a;
					b1 = -2.0 * cw;
					b2 = 1.0 - alpha * a;
					a0 = 1.0 + alpha / a;
					a1 = -2.0 * cw;
					a2 = 1.0 - alpha / a;
				}
				case LOW_SHELF -> {
					double alpha = sw / 2.0
						* Math.sqrt((a + 1.0 / a) * (1.0 / boundedShape - 1.0) + 2.0);
					double twoSqrtAAlpha = 2.0 * Math.sqrt(a) * alpha;
					b0 = a * ((a + 1.0) - (a - 1.0) * cw + twoSqrtAAlpha);
					b1 = 2.0 * a * ((a - 1.0) - (a + 1.0) * cw);
					b2 = a * ((a + 1.0) - (a - 1.0) * cw - twoSqrtAAlpha);
					a0 = (a + 1.0) + (a - 1.0) * cw + twoSqrtAAlpha;
					a1 = -2.0 * ((a - 1.0) + (a + 1.0) * cw);
					a2 = (a + 1.0) + (a - 1.0) * cw - twoSqrtAAlpha;
				}
				default -> {
					double alpha = sw / 2.0
						* Math.sqrt((a + 1.0 / a) * (1.0 / boundedShape - 1.0) + 2.0);
					double twoSqrtAAlpha = 2.0 * Math.sqrt(a) * alpha;
					b0 = a * ((a + 1.0) + (a - 1.0) * cw + twoSqrtAAlpha);
					b1 = -2.0 * a * ((a - 1.0) + (a + 1.0) * cw);
					b2 = a * ((a + 1.0) + (a - 1.0) * cw - twoSqrtAAlpha);
					a0 = (a + 1.0) - (a - 1.0) * cw + twoSqrtAAlpha;
					a1 = 2.0 * ((a - 1.0) - (a + 1.0) * cw);
					a2 = (a + 1.0) - (a - 1.0) * cw - twoSqrtAAlpha;
				}
			}
			return new double[]{b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0};
		}

		double minShape() {
			return type == SectionType.PEAK ? MIN_SHAPE : MIN_SHELF_SLOPE;
		}

		double maxShape() {
			return type == SectionType.PEAK ? MAX_SHAPE : MAX_SHELF_SLOPE;
		}

		void writeState(double[] state, int offset) {
			state[offset] = Math.log10(clamp(f0, MIN_F0, MAX_F0));
			state[offset + 1] = Math.log10(clamp(shape, minShape(), maxShape()));
			state[offset + 2] = gainDb;
		}

		void readState(double[] state, int offset) {
			f0 = Math.pow(10.0, state[offset]);
			shape = Math.pow(10.0, state[offset + 1]);
			gainDb = state[offset + 2];
		}

		Section copy() {
			Section copy = new Section();
			copy.type = type;
			copy.f0 = f0;
			copy.shape = shape;
			copy.gainDb = gainDb;
			return copy;
		}
	}

	static final class GridTables {
		final double[] cos1;
		final double[] sin1;
		final double[] cos2;
		final double[] sin2;

		GridTables(double[] frequencies) {
			cos1 = new double[frequencies.length];
			sin1 = new double[frequencies.length];
			cos2 = new double[frequencies.length];
			sin2 = new double[frequencies.length];
			for (int i = 0; i < frequencies.length; i++) {
				double w = 2.0 * Math.PI * frequencies[i] / SAMPLE_RATE;
				cos1[i] = Math.cos(w);
				sin1[i] = Math.sin(w);
				cos2[i] = Math.cos(2.0 * w);
				sin2[i] = Math.sin(2.0 * w);
			}
		}
	}

	private static final java.util.Map<double[], GridTables> GRID_TABLES =
		java.util.Collections.synchronizedMap(new java.util.IdentityHashMap<>());
	private static final ThreadLocal<double[]> LAST_KEY = new ThreadLocal<>();
	private static final ThreadLocal<GridTables> LAST_TABLES = new ThreadLocal<>();

	static GridTables tables(double[] frequencies) {
		if (LAST_KEY.get() == frequencies) {
			return LAST_TABLES.get();
		}
		GridTables tables = GRID_TABLES.computeIfAbsent(frequencies, GridTables::new);
		LAST_KEY.set(frequencies);
		LAST_TABLES.set(tables);
		return tables;
	}

	static double sectionMagnitudeDb(double[] coefficients, GridTables tables, int index) {
		double cw = tables.cos1[index];
		double sw = tables.sin1[index];
		double c2 = tables.cos2[index];
		double s2 = tables.sin2[index];
		double b0 = coefficients[0];
		double b1 = coefficients[1];
		double b2 = coefficients[2];
		double a1 = coefficients[3];
		double a2 = coefficients[4];
		double numRe = b0 + b1 * cw + b2 * c2;
		double numIm = -(b1 * sw + b2 * s2);
		double denRe = 1.0 + a1 * cw + a2 * c2;
		double denIm = -(a1 * sw + a2 * s2);
		double num = numRe * numRe + numIm * numIm;
		double den = denRe * denRe + denIm * denIm;
		if (den < 1.0e-24) {
			return 0.0;
		}
		return 10.0 * Math.log10(Math.max(1.0e-24, num / den));
	}

	static double sectionMagnitudeDb(Section section, double[] coefficients,
									 double frequency) {
		double[] single = {frequency};
		return sectionMagnitudeDb(coefficients, tables(single), 0);
	}

	static double cascadeDb(Section[] sections, GridTables tables, int index) {
		double sum = 0.0;
		for (Section section : sections) {
			sum += sectionMagnitudeDb(section.coefficients(), tables, index);
		}
		return sum;
	}

	// ------------------------------------------------------------------
	// Levenberg-Marquardt fit of a cascade to a dB target curve.
	// ------------------------------------------------------------------

	static final class Fit {
		final double[] target;
		final double[] frequencies;
		final Section[][] sectionsByCount;
		final double[][] errorsByCount;
		final double[] millisByCount;

		Fit(double[] target, double[] frequencies, Section[][] sectionsByCount,
			double[][] errorsByCount, double[] millisByCount) {
			this.target = target;
			this.frequencies = frequencies;
			this.sectionsByCount = sectionsByCount;
			this.errorsByCount = errorsByCount;
			this.millisByCount = millisByCount;
		}
	}

	static Fit fitCurve(double[] target, double[] frequencies, int maxSections) {
		Section[] sections = new Section[0];
		Section[][] byCount = new Section[maxSections][];
		double[][] errors = new double[maxSections][];
		double[] millis = new double[maxSections];
		double previousRms = Double.POSITIVE_INFINITY;
		for (int count = 1; count <= maxSections; count++) {
			long started = System.nanoTime();
			Section[] candidate = Arrays.copyOf(sections, count);
			candidate[count - 1] = seedSection(target, frequencies, sections);
			sections = refine(candidate, target, frequencies);
			millis[count - 1] = (System.nanoTime() - started) / 1.0e6;
			double rms = rms(residuals(sections, target, frequencies));
			byCount[count - 1] = copyAll(sections);
			errors[count - 1] = residuals(sections, target, frequencies);
			if (count > 1 && previousRms - rms < 0.02 && rms > 0.05) {
				// The extra section does not buy anything measurable; keep the
				// rest of the 1..6 table identical instead of fitting noise.
				for (int rest = count; rest < maxSections; rest++) {
					byCount[rest] = copyAll(sections);
					errors[rest] = errors[count - 1].clone();
				}
				break;
			}
			previousRms = rms;
		}
		for (int i = 0; i < maxSections; i++) {
			if (byCount[i] == null) {
				byCount[i] = copyAll(sections);
				errors[i] = residuals(sections, target, frequencies);
			}
		}
		return new Fit(target, frequencies, byCount, errors, millis);
	}

	private static Section[] copyAll(Section[] sections) {
		Section[] copy = new Section[sections.length];
		for (int i = 0; i < sections.length; i++) {
			copy[i] = sections[i].copy();
		}
		return copy;
	}

	/**
	 * Greedy seed for the next section: try every type on a log-frequency and
	 * shape grid, solve the section gain by least squares, keep the best.
	 */
	private static Section seedSection(double[] target, double[] frequencies, Section[] base) {
		double[] residual = residuals(base, target, frequencies);
		Section best = new Section();
		double bestCost = Double.POSITIVE_INFINITY;
		double[] grid = logGrid(MIN_HZ, 19_000.0, 3);
		double[] shapes = {0.5, 0.7, 1.0, 1.4, 2.0, 3.0, 5.0, 8.0, 12.0};
		int peakIndex = 0;
		for (int i = 1; i < residual.length; i++) {
			if (Math.abs(residual[i]) > Math.abs(residual[peakIndex])) {
				peakIndex = i;
			}
		}
		double[] centers = new double[grid.length + 1];
		System.arraycopy(grid, 0, centers, 0, grid.length);
		centers[grid.length] = frequencies[peakIndex];
		for (SectionType type : SectionType.values()) {
			for (double f0 : centers) {
				for (double shape : shapes) {
					if (shape < boundsMin(type) || shape > boundsMax(type)) {
						continue;
					}
					Section probe = new Section();
					probe.type = type;
					probe.f0 = f0;
					probe.shape = shape;
					probe.gainDb = 6.0;
					double[] probeCoefficients = probe.coefficients();
					GridTables tables = tables(frequencies);
					double[] shapeCurve = new double[frequencies.length];
					for (int i = 0; i < frequencies.length; i++) {
						shapeCurve[i] = sectionMagnitudeDb(probeCoefficients,
							tables, i) / 6.0;
					}
					double num = 0.0;
					double den = 0.0;
					for (int i = 0; i < frequencies.length; i++) {
						num += shapeCurve[i] * residual[i];
						den += shapeCurve[i] * shapeCurve[i];
					}
					if (den < 1.0e-9) {
						continue;
					}
					probe.gainDb = clamp(-num / den, MIN_GAIN_DB, MAX_GAIN_DB);
					Section[] trial = Arrays.copyOf(base, base.length + 1);
					trial[base.length] = probe;
					double cost = rms(residuals(trial, target, frequencies));
					if (cost < bestCost) {
						bestCost = cost;
						best = probe;
					}
				}
			}
		}
		return best;
	}

	static Section[] refine(Section[] start, double[] target, double[] frequencies) {
		Section[] sections = copyAll(start);
		int parameterCount = sections.length * 3;
		double[] state = new double[parameterCount];
		for (int i = 0; i < sections.length; i++) {
			sections[i].writeState(state, i * 3);
		}
		double[] residual = residualsFromState(state, sections, target, frequencies);
		double cost = sumsq(residual);
		double lambda = 1.0e-3;
		double[] trial = new double[parameterCount];
		double[] trialResidual;
		double trialCost;
		int iterations = 0;
		int maxIterations = 40;
		while (iterations++ < maxIterations && cost > 1.0e-10) {
			double[][] jacobian = new double[frequencies.length][parameterCount];
			for (int p = 0; p < parameterCount; p++) {
				SectionType type = sections[p / 3].type;
				double step = p % 3 == 2 ? 0.05 : 0.01;
				double lower;
				double upper;
				if (p % 3 == 0) {
					lower = clamp(state[p] - step, LOG_MIN_F0, LOG_MAX_F0);
					upper = clamp(state[p] + step, LOG_MIN_F0, LOG_MAX_F0);
				} else if (p % 3 == 1) {
					lower = clamp(state[p] - step, Math.log10(boundsMin(type)),
						Math.log10(boundsMax(type)));
					upper = clamp(state[p] + step, Math.log10(boundsMin(type)),
						Math.log10(boundsMax(type)));
				} else {
					lower = clamp(state[p] - step, MIN_GAIN_DB, MAX_GAIN_DB);
					upper = clamp(state[p] + step, MIN_GAIN_DB, MAX_GAIN_DB);
				}
				double span = upper - lower;
				if (span < 1.0e-9) {
					continue;
				}
				double original = state[p];
				state[p] = upper;
				double[] shiftedUp = residualsFromState(state, sections, target, frequencies);
				state[p] = lower;
				double[] shiftedDown = residualsFromState(state, sections, target,
					frequencies);
				state[p] = original;
				for (int i = 0; i < frequencies.length; i++) {
					jacobian[i][p] = (shiftedUp[i] - shiftedDown[i]) / span;
				}
			}
			double[][] normal = new double[parameterCount][parameterCount];
			double[] gradient = new double[parameterCount];
			for (int a = 0; a < parameterCount; a++) {
				for (int b = a; b < parameterCount; b++) {
					double sum = 0.0;
					for (int i = 0; i < frequencies.length; i++) {
						sum += jacobian[i][a] * jacobian[i][b];
					}
					normal[a][b] = sum;
					normal[b][a] = sum;
				}
				double sum = 0.0;
				for (int i = 0; i < frequencies.length; i++) {
					sum += jacobian[i][a] * residual[i];
				}
				gradient[a] = sum;
			}
			boolean improved = false;
			double bestStepCost = cost;
			double[] bestState = null;
			for (int attempt = 0; attempt < 8 && !improved; attempt++) {
				double[][] damped = new double[parameterCount][parameterCount];
				for (int a = 0; a < parameterCount; a++) {
					System.arraycopy(normal[a], 0, damped[a], 0, parameterCount);
					damped[a][a] += lambda * (normal[a][a] + 1.0e-6);
				}
				double[] delta = solve(damped, gradient);
				if (delta == null) {
					lambda *= 4.0;
					continue;
				}
				for (int p = 0; p < parameterCount; p++) {
					trial[p] = state[p] - delta[p];
					SectionType type = sections[p / 3].type;
					if (p % 3 == 0) {
						trial[p] = clamp(trial[p], LOG_MIN_F0, LOG_MAX_F0);
					} else if (p % 3 == 1) {
						trial[p] = clamp(trial[p], Math.log10(boundsMin(type)),
							Math.log10(boundsMax(type)));
					} else {
						trial[p] = clamp(trial[p], MIN_GAIN_DB, MAX_GAIN_DB);
					}
				}
				trialResidual = residualsFromState(trial, sections, target, frequencies);
				trialCost = sumsq(trialResidual);
				if (trialCost < cost) {
					improved = true;
					bestStepCost = trialCost;
					bestState = trial.clone();
					lambda = Math.max(1.0e-9, lambda * 0.3);
				} else {
					lambda *= 3.0;
				}
			}
			if (!improved) {
				break;
			}
			state = bestState;
			residual = residualsFromState(state, sections, target, frequencies);
			double relative = (cost - bestStepCost) / Math.max(1.0e-12, cost);
			cost = bestStepCost;
			if (relative < 1.0e-5) {
				break;
			}
		}
		for (int i = 0; i < sections.length; i++) {
			sections[i].readState(state, i * 3);
		}
		return sections;
	}

	private static double[] residualsFromState(double[] state, Section[] prototype,
											   double[] target, double[] frequencies) {
		Section[] sections = new Section[prototype.length];
		for (int i = 0; i < prototype.length; i++) {
			Section section = prototype[i].copy();
			section.readState(state, i * 3);
			sections[i] = section;
		}
		return residuals(sections, target, frequencies);
	}

	static double[] residualsOf(Section[] sections, double[] target,
									  double[] frequencies) {
		return residuals(sections, target, frequencies);
	}

	private static double[] residuals(Section[] sections, double[] target,
									  double[] frequencies) {
		double[][] coefficients = new double[sections.length][];
		for (int s = 0; s < sections.length; s++) {
			coefficients[s] = sections[s].coefficients();
		}
		GridTables tables = tables(frequencies);
		double[] residual = new double[frequencies.length];
		for (int i = 0; i < frequencies.length; i++) {
			double predicted = 0.0;
			for (double[] section : coefficients) {
				predicted += sectionMagnitudeDb(section, tables, i);
			}
			residual[i] = predicted - target[i];
		}
		return residual;
	}

	private static double[] solve(double[][] matrix, double[] vector) {
		int n = vector.length;
		double[][] a = new double[n][n + 1];
		for (int i = 0; i < n; i++) {
			System.arraycopy(matrix[i], 0, a[i], 0, n);
			a[i][n] = vector[i];
		}
		for (int col = 0; col < n; col++) {
			int pivot = col;
			for (int row = col + 1; row < n; row++) {
				if (Math.abs(a[row][col]) > Math.abs(a[pivot][col])) {
					pivot = row;
				}
			}
			if (Math.abs(a[pivot][col]) < 1.0e-12) {
				return null;
			}
			double[] swap = a[col];
			a[col] = a[pivot];
			a[pivot] = swap;
			for (int row = col + 1; row < n; row++) {
				double factor = a[row][col] / a[col][col];
				for (int k = col; k <= n; k++) {
					a[row][k] -= factor * a[col][k];
				}
			}
		}
		double[] result = new double[n];
		for (int row = n - 1; row >= 0; row--) {
			double sum = a[row][n];
			for (int col = row + 1; col < n; col++) {
				sum -= a[row][col] * result[col];
			}
			result[row] = sum / a[row][row];
		}
		return result;
	}

	static double sumsq(double[] values) {
		double sum = 0.0;
		for (double value : values) {
			sum += value * value;
		}
		return sum;
	}

	static double rms(double[] values) {
		return values.length == 0 ? 0.0 : Math.sqrt(sumsq(values) / values.length);
	}

	// ------------------------------------------------------------------
	// Helpers.
	// ------------------------------------------------------------------

	static double boundsMin(SectionType type) {
		return type == SectionType.PEAK ? MIN_SHAPE : MIN_SHELF_SLOPE;
	}

	static double boundsMax(SectionType type) {
		return type == SectionType.PEAK ? MAX_SHAPE : MAX_SHELF_SLOPE;
	}

	static double[] logGrid(double minHz, double maxHz, int pointsPerOctave) {
		double octaves = Math.log(maxHz / minHz) / Math.log(2.0);
		int count = Math.max(2, (int) Math.round(octaves * pointsPerOctave) + 1);
		double[] values = new double[count];
		for (int i = 0; i < count; i++) {
			values[i] = minHz * Math.pow(2.0, (double) i / pointsPerOctave);
		}
		return values;
	}

	static double[] decimate(double[] values, int stride) {
		if (stride <= 1) {
			return values;
		}
		int count = (values.length + stride - 1) / stride;
		double[] result = new double[count];
		for (int i = 0; i < count; i++) {
			result[i] = values[Math.min(values.length - 1, i * stride)];
		}
		return result;
	}

	static double percentile(double[] values, double fraction) {
		if (values.length == 0) {
			return 0.0;
		}
		double[] sorted = values.clone();
		Arrays.sort(sorted);
		double index = fraction * (sorted.length - 1);
		int low = (int) Math.floor(index);
		int high = Math.min(sorted.length - 1, low + 1);
		double t = index - low;
		return sorted[low] * (1.0 - t) + sorted[high] * t;
	}

	static double clamp(double value, double min, double max) {
		if (!Double.isFinite(value)) {
			return min;
		}
		return Math.max(min, Math.min(max, value));
	}

	static List<SpeakerDataProfile> loadProfiles(Path directory) throws IOException {
		List<SpeakerDataProfile> profiles = new ArrayList<>();
		try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory, "*.json")) {
			List<Path> files = new ArrayList<>();
			for (Path path : stream) {
				files.add(path);
			}
			files.sort(Comparator.comparing(path -> path.getFileName().toString(),
				String.CASE_INSENSITIVE_ORDER));
			for (Path path : files) {
				try {
					String json = Files.readString(path, StandardCharsets.UTF_8);
					JsonElement parsed = JsonParser.parseString(json);
					if (!parsed.isJsonObject()) {
						continue;
					}
					profiles.add(SpeakerDataProfile.fromJson(parsed.getAsJsonObject()));
				} catch (RuntimeException e) {
					System.err.println("skip " + path.getFileName() + ": " + e.getMessage());
				}
			}
		}
		return profiles;
	}

	static String typeLabel(SpeakerDataProfile profile) {
		return profile.type().name().toLowerCase(Locale.ROOT);
	}
}
