package com.example.cinema.client.media.audio.dsp;

import com.example.cinema.client.media.audio.acoustics.geometry.AcousticVoxelGrid;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Measures the CUDA late-field level against an exact specular enumeration of
 * reflection orders 1 and 2, and measures how much the per-ray amplitude
 * normalization removes on its own.
 *
 * <p>The room is a closed 8x4x8 shell of one-block-thick walls (so the air
 * cavity is 6x2x6 m with inner faces at 1/7 in x and z and at 1/3 in y), the
 * listener sits in the cavity centre and one speaker feeds channel 0. Wall
 * material is the same on every face: reflect 0.9, scatter 0.4, high 0.2.
 *
 * <p>The reference is the classic image-source enumeration evaluated with the
 * kernel's own next-event-estimation amplitude,
 * {@code gain = energy * cos / (pi * max(1, m))}, where {@code energy} is the
 * product of {@code reflect * sqrt(scatter)} over the path and {@code m} is the
 * full listener -> hits -> speaker path in metres. Both totals are accumulated
 * in the energy domain ({@code gain^2}), so they can be compared with the
 * binned late-field energy directly.
 *
 * <p>Order 1 enumerates one specular path per wall (6). Order 2 enumerates the
 * 6 * 5 face sequences without a repeated consecutive face, but only the ones
 * whose reflection points actually lie on those faces are geometrically
 * realizable: the crossing order of the unfolded line picks at most one of two
 * perpendicular sequences and rejects the corner-degenerate ties, which is why
 * the printed path count is below 30.
 *
 * <p>Nothing here changes a production constant: the numbers are printed, and
 * the level ratios are reported instead of asserted. Only structural checks
 * (the order-1 enumeration must produce 6 faces, the trace must return records)
 * can fail.
 */
class RtLevelCalibrationTest {
	private static final int SIZE_X = 8;
	private static final int SIZE_Y = 4;
	private static final int SIZE_Z = 8;
	private static final float METERS_PER_BLOCK = 1.0f;
	private static final float MAX_DISTANCE_METERS = 40.0f;

	private static final double LISTENER_X = 4.0;
	private static final double LISTENER_Y = 2.0;
	private static final double LISTENER_Z = 4.0;
	private static final double SPEAKER_X = 2.0;
	private static final double SPEAKER_Y = 2.0;
	private static final double SPEAKER_Z = 2.0;

	/** Wall material of the synthetic shell. */
	private static final double WALL_REFLECT = 0.9;
	private static final double WALL_SCATTER = 0.4;
	private static final double WALL_HIGH = 0.2;

	private static final int RAYS = 4096;
	private static final int BOUNCES = 2;
	private static final int CHANNEL = 0;

	/** Inner face of the one-block shell; the normal points into the air. */
	private record Face(int axis, double coord, double normal) {
	}

	private static final Face[] FACES = {
		new Face(0, 1.0, 1.0), new Face(0, 7.0, -1.0),
		new Face(1, 1.0, 1.0), new Face(1, 3.0, -1.0),
		new Face(2, 1.0, 1.0), new Face(2, 7.0, -1.0),
	};

	/** Air cavity extent per axis, matching the inner faces above. */
	private static final double[] AXIS_MIN = {1.0, 1.0, 1.0};
	private static final double[] AXIS_MAX = {7.0, 3.0, 7.0};

	private static final double[] LISTENER = {LISTENER_X, LISTENER_Y, LISTENER_Z};
	private static final double[] SPEAKER = {SPEAKER_X, SPEAKER_Y, SPEAKER_Z};

	@Test
	void measuresLevelAgainstExactOrders() {
		Assumptions.assumeTrue(CudaRayTracer.available(),
			"CUDA ray tracing unavailable");

		AcousticVoxelGrid grid = box();
		List<CudaRayTracer.Speaker> speakers = List.of(
			new CudaRayTracer.Speaker((float) SPEAKER_X, (float) SPEAKER_Y,
				(float) SPEAKER_Z, CHANNEL, 1.0f));

		double perBounce = WALL_REFLECT * Math.sqrt(WALL_SCATTER);
		Exact order1 = exactOrder1(perBounce);
		Exact order2 = exactOrder2(perBounce);
		assertEquals(6, order1.paths, "order 1 must enumerate 6 faces");
		assertTrue(order2.paths > 0,
			"order 2 must enumerate at least one geometric path");

		float lx = (float) LISTENER_X;
		float ly = (float) LISTENER_Y;
		float lz = (float) LISTENER_Z;

		CudaRayTracer tracer = new CudaRayTracer();
		try {
			tracer.upload(grid);
			assertTrue(tracer.hasGrid(), "grid must be uploaded");

			// minOrder = 1 so order 1 and order 2 both reach the speaker.
			CudaRayTracer.Hit[] hits = tracer.trace(lx, ly, lz,
				RAYS, BOUNCES, MAX_DISTANCE_METERS,
				METERS_PER_BLOCK, speakers, 0.0f, 1,
				CudaRayTracer.NORM_FOUR_PI_OVER_RAYS);
			assertEquals(RAYS * BOUNCES, hits.length,
				"the tracer must return one record per (ray, bounce)");

			double[] rt1 = binEnergies(hits, 1);
			double[] rt2 = binEnergies(hits, 2);
			double rtE1 = sum(rt1);
			double rtE2 = sum(rt2);

			System.out.printf(Locale.ROOT,
				"[rt-level] exact order-1: paths=%d energy=%.9e%n",
				order1.paths, order1.energy);
			System.out.printf(Locale.ROOT,
				"[rt-level] exact order-2: paths=%d energy=%.9e%n",
				order2.paths, order2.energy);
			System.out.printf(Locale.ROOT,
				"[rt-level] rt order-1: energy=%.9e perChannel=%s%n",
				rtE1, perChannelText(rt1));
			System.out.printf(Locale.ROOT,
				"[rt-level] rt order-2: energy=%.9e perChannel=%s%n",
				rtE2, perChannelText(rt2));

			double order1RatioDb = ratioDb(rtE1, order1.energy);
			double order2RatioDb = ratioDb(rtE2, order2.energy);
			System.out.printf(Locale.ROOT,
				"[rt-level] order1RatioDb=%.3f order2RatioDb=%.3f%n",
				order1RatioDb, order2RatioDb);
			System.out.printf(Locale.ROOT,
				"[rt-level] order1Ratio=%.6f order2Ratio=%.6f%n",
				order1.energy > 0.0 ? rtE1 / order1.energy : Double.NaN,
				order2.energy > 0.0 ? rtE2 / order2.energy : Double.NaN);

			// Cross-check: starting NEE at order 2 must not change the order-2
			// total. (It also makes order 1 empty, which is why the primary
			// measurement above starts at 1.)
			CudaRayTracer.Hit[] fromOrder2 = tracer.trace(lx, ly, lz,
				RAYS, BOUNCES,
				MAX_DISTANCE_METERS, METERS_PER_BLOCK, speakers, 0.0f, 2,
				CudaRayTracer.NORM_FOUR_PI_OVER_RAYS);
			double rt2FromOrder2 = sum(binEnergies(fromOrder2, 2));
			System.out.printf(Locale.ROOT,
				"[rt-level] minOrder=2 order-2 energy=%.9e (delta=%.3f dB)"
					+ " order-1 energy=%.3e%n",
				rt2FromOrder2, ratioDb(rt2FromOrder2, rtE2),
				sum(binEnergies(fromOrder2, 1)));

			// Normalization check: production mode applies exactly 4*pi/N on
			// top of the unnormalized per-ray sum, so the measured drop from
			// the expected weight is 0 dB. The other two modes are printed for
			// reference on the same ray set.
			CudaRayTracer.Hit[] perRay = tracer.trace(lx, ly, lz,
				RAYS, BOUNCES, MAX_DISTANCE_METERS,
				METERS_PER_BLOCK, speakers, 0.0f, 1,
				CudaRayTracer.NORM_INV_RAYS);
			CudaRayTracer.Hit[] unity = tracer.trace(lx, ly, lz,
				RAYS, BOUNCES, MAX_DISTANCE_METERS,
				METERS_PER_BLOCK, speakers, 0.0f, 1,
				CudaRayTracer.NORM_UNITY);
			double eFourPi = totalBinEnergy(hits);
			double ePerRay = totalBinEnergy(perRay);
			double eUnity = totalBinEnergy(unity);
			double expectedFourPi = (4.0 * Math.PI / RAYS) * eUnity;
			double normDropDb = ratioDb(eFourPi, expectedFourPi);
			System.out.printf(Locale.ROOT,
				"[rt-level] normalizationDropDb(4pi/N vs 4pi/N)=%.3f"
					+ " (4pi/N=%.9e, expected=%.9e)%n",
				normDropDb, eFourPi, expectedFourPi);
			System.out.printf(Locale.ROOT,
				"[rt-level] normalizationLevelDb: 4pi/N vs 1=%.3f"
					+ " (%.3e/ray), 1/N vs 1=%.3f, analytic 4pi/N=%.3f%n",
				ratioDb(eFourPi, eUnity), eFourPi / RAYS,
				ratioDb(ePerRay, eUnity),
				10.0 * Math.log10(4.0 * Math.PI / RAYS));
			double[] old1 = binEnergies(perRay, 1);
			double[] old2 = binEnergies(perRay, 2);
			System.out.printf(Locale.ROOT,
				"[rt-level] withInvRays: order1=%.3f dB order2=%.3f dB%n",
				ratioDb(sum(old1), order1.energy),
				ratioDb(sum(old2), order2.energy));
			System.out.printf(Locale.ROOT,
				"[rt-level] suggestedPowerFactorToExact: order1=%.6f"
					+ " order2=%.6f%n",
				order1.energy > 0.0 ? order1.energy / rtE1 : Double.NaN,
				order2.energy > 0.0 ? order2.energy / rtE2 : Double.NaN);
		} finally {
			tracer.close();
		}
	}

	// --- exact image-source enumeration -------------------------------------

	/** Total order-1 energy and the number of valid face paths. */
	private record Exact(int paths, double energy) {
	}

	private static Exact exactOrder1(double perBounce) {
		double total = 0.0;
		int paths = 0;
		for (Face face : FACES) {
			double[] image = mirror(SPEAKER, face);
			double[] direction = sub(image, LISTENER);
			double t = planeT(LISTENER, direction, face);
			if (!(t > 1.0e-9) || !(t < 1.0)) {
				continue;
			}
			double[] hit = along(LISTENER, direction, t);
			if (!inFace(hit, face) || !isFirst(LISTENER, direction, face)) {
				continue;
			}
			double cos = cosToSpeaker(hit, face);
			if (!(cos > 0.0)) {
				continue;
			}
			double path = length(sub(hit, LISTENER))
				+ length(sub(SPEAKER, hit));
			double gain = perBounce * cos
				/ (Math.PI * Math.max(1.0, path));
			total += gain * gain;
			paths++;
		}
		return new Exact(paths, total);
	}

	private static Exact exactOrder2(double perBounce) {
		double total = 0.0;
		int paths = 0;
		int candidates = 0;
		for (Face first : FACES) {
			for (Face last : FACES) {
				if (first == last) {
					continue;
				}
				candidates++;
				double[] imageLast = mirror(SPEAKER, last);
				double[] imageBoth = mirror(imageLast, first);
				double[] direction = sub(imageBoth, LISTENER);
				double t1 = planeT(LISTENER, direction, first);
				if (!(t1 > 1.0e-9) || !(t1 < 1.0)) {
					continue;
				}
				double[] hit1 = along(LISTENER, direction, t1);
				if (!inFace(hit1, first)
					|| !isFirst(LISTENER, direction, first)) {
					continue;
				}
				double[] towardSpeaker = sub(imageLast, hit1);
				double t2 = planeT(hit1, towardSpeaker, last);
				if (!(t2 > 1.0e-9) || !(t2 < 1.0)) {
					continue;
				}
				double[] hit2 = along(hit1, towardSpeaker, t2);
				if (!inFace(hit2, last)
					|| !isFirst(hit1, towardSpeaker, last)) {
					continue;
				}
				double cos = cosToSpeaker(hit2, last);
				if (!(cos > 0.0)) {
					continue;
				}
				double energy = perBounce * perBounce;
				double path = length(sub(hit1, LISTENER))
					+ length(sub(hit2, hit1))
					+ length(sub(SPEAKER, hit2));
				double gain = energy * cos
					/ (Math.PI * Math.max(1.0, path));
				total += gain * gain;
				paths++;
			}
		}
		System.out.printf(Locale.ROOT,
			"[rt-level] order-2 geometric paths=%d of %d face sequences"
				+ " (the rest are crossing-order duplicates or degenerate"
				+ " corner ties in this symmetric box)%n",
			paths, candidates);
		return new Exact(paths, total);
	}

	/** Mirror of a point across the face plane. */
	private static double[] mirror(double[] point, Face face) {
		double[] out = {point[0], point[1], point[2]};
		out[face.axis()] = 2.0 * face.coord() - point[face.axis()];
		return out;
	}

	private static double planeT(double[] origin, double[] direction,
								 Face face) {
		double denominator = direction[face.axis()];
		if (Math.abs(denominator) < 1.0e-12) {
			return Double.NaN;
		}
		return (face.coord() - origin[face.axis()]) / denominator;
	}

	private static double[] along(double[] origin, double[] direction,
								  double t) {
		return new double[]{
			origin[0] + direction[0] * t,
			origin[1] + direction[1] * t,
			origin[2] + direction[2] * t,
		};
	}

	/** True when the crossing point lies inside the face rectangle. */
	private static boolean inFace(double[] point, Face face) {
		for (int axis = 0; axis < 3; axis++) {
			if (axis == face.axis()) {
				continue;
			}
			if (point[axis] < AXIS_MIN[axis] - 1.0e-6
				|| point[axis] > AXIS_MAX[axis] + 1.0e-6) {
				return false;
			}
		}
		return true;
	}

	/** Index of the first wall the ray leaves through, -1 when none. */
	private static int firstFace(double[] origin, double[] direction) {
		int best = -1;
		double bestT = Double.POSITIVE_INFINITY;
		for (int i = 0; i < FACES.length; i++) {
			Face face = FACES[i];
			double t = planeT(origin, direction, face);
			if (!(t > 1.0e-7) || !Double.isFinite(t)) {
				continue;
			}
			if (!inFace(along(origin, direction, t), face)) {
				continue;
			}
			if (t < bestT) {
				bestT = t;
				best = i;
			}
		}
		return best;
	}

	private static boolean isFirst(double[] origin, double[] direction,
								   Face expected) {
		int index = -1;
		for (int i = 0; i < FACES.length; i++) {
			if (FACES[i] == expected) {
				index = i;
				break;
			}
		}
		return index >= 0 && firstFace(origin, direction) == index;
	}

	/** Kernel-domain cosine: wall normal against the hit -> speaker vector. */
	private static double cosToSpeaker(double[] hit, Face face) {
		double[] toSpeaker = sub(SPEAKER, hit);
		double len = length(toSpeaker);
		if (!(len > 1.0e-9)) {
			return 0.0;
		}
		return toSpeaker[face.axis()] * face.normal() / len;
	}

	private static double[] sub(double[] a, double[] b) {
		return new double[]{a[0] - b[0], a[1] - b[1], a[2] - b[2]};
	}

	private static double length(double[] v) {
		return Math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]);
	}

	// --- CUDA measurement ----------------------------------------------------

	/** Sum of one order's binned energy per channel, folded like production. */
	private static double[] binEnergies(CudaRayTracer.Hit[] hits, int order) {
		RtLateFieldBins bins = new RtLateFieldBins();
		for (CudaRayTracer.Hit hit : hits) {
			if (hit.order() != order) {
				continue;
			}
			for (int channel = 0; channel < RtLateFieldBins.CHANNELS;
				 channel++) {
				float gain = hit.channelGain(channel);
				if (!(gain > 0.0f)) {
					continue;
				}
				bins.add(channel, hit.channelDelay(channel),
					hit.dirX(), hit.dirY(), hit.dirZ(), gain,
					hit.high(), hit.order(), hit.material());
			}
		}
		bins.finishPass();
		double[] perChannel = new double[RtLateFieldBins.CHANNELS];
		for (int channel = 0; channel < RtLateFieldBins.CHANNELS; channel++) {
			for (int delayBin = 0; delayBin < RtLateFieldBins.DELAY_BINS;
				 delayBin++) {
				for (int dirBin = 0; dirBin < RtLateFieldBins.DIR_BINS;
					 dirBin++) {
					perChannel[channel] += bins.meanBinEnergy(channel,
						delayBin, dirBin);
				}
			}
		}
		return perChannel;
	}

	/** Total binned energy of orders 1 and 2 together. */
	private static double totalBinEnergy(CudaRayTracer.Hit[] hits) {
		return sum(binEnergies(hits, 1)) + sum(binEnergies(hits, 2));
	}

	private static double sum(double[] values) {
		double total = 0.0;
		for (double value : values) {
			total += value;
		}
		return total;
	}

	private static String perChannelText(double[] values) {
		StringBuilder text = new StringBuilder("[");
		for (int channel = 0; channel < values.length; channel++) {
			if (channel > 0) {
				text.append(", ");
			}
			text.append(String.format(Locale.ROOT, "%.3e", values[channel]));
		}
		return text.append(']').toString();
	}

	private static double ratioDb(double measured, double exact) {
		if (!(measured > 0.0) || !(exact > 0.0)) {
			return Double.NEGATIVE_INFINITY;
		}
		return 10.0 * Math.log10(measured / exact);
	}

	// --- scene --------------------------------------------------------------

	/** Closed 8 x 4 x 8 shell of one-block-thick walls. */
	private static AcousticVoxelGrid box() {
		int cells = SIZE_X * SIZE_Y * SIZE_Z;
		byte[] solid = new byte[cells];
		float[] reflect = new float[cells];
		float[] scatter = new float[cells];
		float[] high = new float[cells];
		int[] material = new int[cells];
		java.util.Arrays.fill(material, -1);
		for (int y = 0; y < SIZE_Y; y++) {
			for (int z = 0; z < SIZE_Z; z++) {
				for (int x = 0; x < SIZE_X; x++) {
					boolean wall = x == 0 || y == 0 || z == 0
						|| x == SIZE_X - 1 || y == SIZE_Y - 1
						|| z == SIZE_Z - 1;
					int index = (z * SIZE_Y + y) * SIZE_X + x;
					solid[index] = (byte) (wall ? 1 : 0);
					reflect[index] = wall ? (float) WALL_REFLECT : 0.0f;
					scatter[index] = wall ? (float) WALL_SCATTER : 0.0f;
					high[index] = wall ? (float) WALL_HIGH : 0.0f;
				}
			}
		}
		return AcousticVoxelGrid.of(solid, reflect, scatter, high, material,
			List.of(), SIZE_X, SIZE_Y, SIZE_Z, 0.0f, 0.0f, 0.0f);
	}
}
