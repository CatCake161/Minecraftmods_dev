package com.example.cinema.client.media.audio.acoustics.room;

import com.example.cinema.client.media.audio.AcousticScale;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * A1 room snapshot. The six-plane box is the detected bounding volume; the
 * optional {@link RoomFill} provides the connected air volume, effective
 * surface area, and openings measured inside that box. {@link #acousticMin()}
 * and {@link #acousticMax()} union the two so a fill that stops at furniture
 * cannot shrink the modal box. The three {@link AxisAbsorption} values feed
 * the Fitzroy RT60 formula.
 */
public record AcousticRoom(boolean valid, String fallbackReason,
						   Vec3 min, Vec3 max, double volume, double surfaceArea,
						   double alphaLow, double alphaMid, double alphaHigh,
						   double rt60Low, double rt60Mid, double rt60High,
						   AxisAbsorption xAxis, AxisAbsorption yAxis,
						   AxisAbsorption zAxis,
						   List<AcousticSurface> surfaces, RoomFill fill) {
	private static final double FITZROY = 0.161;
	private static final double SCHROEDER_CONSTANT = 2_000.0;
	public static final double MIN_SCHROEDER_HZ = 50.0;
	public static final double MAX_SCHROEDER_HZ = 2_000.0;
	public static final double DEFAULT_SCHROEDER_HZ = 1_000.0;
	/** Treat a fill bound as expanded only when it clears the plane by half a block. */
	private static final double FILL_EXTENSION_EPSILON = 0.5;

	public AcousticRoom {
		fallbackReason = fallbackReason == null ? "" : fallbackReason;
		xAxis = xAxis == null ? AxisAbsorption.EMPTY : xAxis;
		yAxis = yAxis == null ? AxisAbsorption.EMPTY : yAxis;
		zAxis = zAxis == null ? AxisAbsorption.EMPTY : zAxis;
		surfaces = surfaces == null ? List.of() : List.copyOf(surfaces);
	}

	public double width() {
		return max.x - min.x;
	}

	public double height() {
		return max.y - min.y;
	}

	public double depth() {
		return max.z - min.z;
	}

	/** Box diagonal in blocks; an upper bound for any straight room segment. */
	public double diagonal() {
		double dx = width();
		double dy = height();
		double dz = depth();
		return Math.sqrt(dx * dx + dy * dy + dz * dz);
	}

	/** Box diagonal in metres, using the current acoustic world scale. */
	public double diagonalMeters() {
		return AcousticScale.blocksToMeters(diagonal());
	}

	public double widthMeters() {
		return AcousticScale.blocksToMeters(width());
	}

	public double heightMeters() {
		return AcousticScale.blocksToMeters(height());
	}

	public double depthMeters() {
		return AcousticScale.blocksToMeters(depth());
	}

	/** Box volume in cubic metres. */
	public double volumeMeters3() {
		return AcousticScale.cubicBlocksToCubicMeters(volume);
	}

	/** Box surface area in square metres. */
	public double surfaceAreaMeters2() {
		return AcousticScale.squareBlocksToSquareMeters(surfaceArea);
	}

	public String sizeLabel() {
		return String.format(java.util.Locale.ROOT, "%.2f x %.2f x %.2f m",
			widthMeters(), heightMeters(), depthMeters());
	}

	/**
	 * Acoustic bounds: the union of the six-plane box and the connected air
	 * fill. The union matters because the flood fill can stop at furniture or
	 * a seat row before reaching the geometric wall; using the fill alone then
	 * shrinks the modal box between scans. The fill may still extend beyond a
	 * soffit or screen, so it is never discarded when it is larger. An
	 * incomplete fill leaves the six-plane box unchanged.
	 */
	public Vec3 acousticMin() {
		if (fill == null || !fill.complete()) {
			return min;
		}
		return new Vec3(Math.min(min.x, fill.min().x),
			Math.min(min.y, fill.min().y),
			Math.min(min.z, fill.min().z));
	}

	public Vec3 acousticMax() {
		if (fill == null || !fill.complete()) {
			return max;
		}
		return new Vec3(Math.max(max.x, fill.max().x),
			Math.max(max.y, fill.max().y),
			Math.max(max.z, fill.max().z));
	}

	public double acousticWidthMeters() {
		return acousticMax().x - acousticMin().x <= 0.0 ? 0.0
			: AcousticScale.blocksToMeters(acousticMax().x - acousticMin().x);
	}

	public double acousticHeightMeters() {
		return acousticMax().y - acousticMin().y <= 0.0 ? 0.0
			: AcousticScale.blocksToMeters(acousticMax().y - acousticMin().y);
	}

	public double acousticDepthMeters() {
		return acousticMax().z - acousticMin().z <= 0.0 ? 0.0
			: AcousticScale.blocksToMeters(acousticMax().z - acousticMin().z);
	}

	public String acousticSizeLabel() {
		return String.format(java.util.Locale.ROOT, "%.2f x %.2f x %.2f m",
			acousticWidthMeters(), acousticHeightMeters(),
			acousticDepthMeters());
	}

	/**
	 * Six wall material fractions in {@code x-, x+, y-, y+, z-, z+} order.
	 *
	 * <p>Connected-fill fractions win only on an axis where the fill extends
	 * beyond the six-plane box. On the other axes the fill may describe only
	 * the pocket it reached before furniture or a seat row, so the sampled
	 * plane fractions are the stable source. A missing plane sample falls back
	 * to the fill fraction for that wall, and vice versa.
	 */
	public List<Map<String, Double>> impedanceWallFractions() {
		List<Map<String, Double>> planes = planeWallFractions();
		if (fill == null || !fill.complete()
			|| fill.wallFractions().size() != 6) {
			return planes;
		}
		List<Map<String, Double>> walls = new ArrayList<>(6);
		for (int axis = 0; axis < 3; axis++) {
			boolean extended = fillExtends(axis);
			for (int side = 0; side < 2; side++) {
				int wall = axis * 2 + side;
				Map<String, Double> fillWall = fill.wallFractions().get(wall);
				Map<String, Double> planeWall = planes.get(wall);
				Map<String, Double> chosen = extended ? fillWall : planeWall;
				if (chosen == null || chosen.isEmpty()) {
					chosen = extended ? planeWall : fillWall;
				}
				walls.add(chosen == null ? Map.of() : chosen);
			}
		}
		return walls;
	}

	private List<Map<String, Double>> planeWallFractions() {
		List<Map<String, Double>> walls = new ArrayList<>(6);
		double[] areas = new double[6];
		for (int i = 0; i < 6; i++) {
			walls.add(Map.of());
		}
		for (AcousticSurface surface : surfaces) {
			if (surface == null || surface.materialFractions().isEmpty()) {
				continue;
			}
			int wall = surface.axis().ordinal() * 2
				+ (surface.normal() > 0.0 ? 0 : 1);
			double area = surface.area();
			if (area < areas[wall]) {
				continue;
			}
			walls.set(wall, surface.materialFractions());
			areas[wall] = area;
		}
		return walls;
	}

	private boolean fillExtends(int axis) {
		boolean extendsNegative;
		boolean extendsPositive;
		switch (axis) {
			case 0 -> {
				extendsNegative = fill.min().x < min.x - FILL_EXTENSION_EPSILON;
				extendsPositive = fill.max().x > max.x + FILL_EXTENSION_EPSILON;
			}
			case 1 -> {
				extendsNegative = fill.min().y < min.y - FILL_EXTENSION_EPSILON;
				extendsPositive = fill.max().y > max.y + FILL_EXTENSION_EPSILON;
			}
			case 2 -> {
				extendsNegative = fill.min().z < min.z - FILL_EXTENSION_EPSILON;
				extendsPositive = fill.max().z > max.z + FILL_EXTENSION_EPSILON;
			}
			default -> throw new IllegalStateException("axis " + axis);
		}
		return extendsNegative || extendsPositive;
	}

	/**
	 * Builds a rectangular room from six planes and their sampled materials.
	 */
	public static AcousticRoom box(Vec3 min, Vec3 max, List<AcousticSurface> surfaces,
								   boolean valid, String fallbackReason) {
		return box(min, max, surfaces, valid, fallbackReason, null);
	}

	/**
	 * Builds a room and, when the flood fill is complete, uses its connected
	 * volume and per-axis boundary absorption for Fitzroy RT60. An incomplete
	 * fill keeps the geometric box values.
	 */
	public static AcousticRoom box(Vec3 min, Vec3 max, List<AcousticSurface> surfaces,
								   boolean valid, String fallbackReason, RoomFill fill) {
		double dx = Math.max(0.0, max.x - min.x);
		double dy = Math.max(0.0, max.y - min.y);
		double dz = Math.max(0.0, max.z - min.z);
		double volume = dx * dy * dz;
		double area = 2.0 * (dx * dy + dx * dz + dy * dz);
		double alphaLow = 0.0;
		double alphaMid = 0.0;
		double alphaHigh = 0.0;
		double weightedArea = 0.0;
		double[] axisArea = {
			2.0 * dy * dz,
			2.0 * dx * dz,
			2.0 * dx * dy
		};
		double[] sampledArea = new double[3];
		double[] axisLow = new double[3];
		double[] axisMid = new double[3];
		double[] axisHigh = new double[3];
		for (AcousticSurface surface : surfaces) {
			double surfaceArea = surface.area();
			if (surfaceArea <= 0.0) {
				continue;
			}
			int axis = surface.axis().ordinal();
			weightedArea += surfaceArea;
			sampledArea[axis] += surfaceArea;
			alphaLow += surfaceArea * surface.material().low();
			alphaMid += surfaceArea * surface.material().mid();
			alphaHigh += surfaceArea * surface.material().high();
			axisLow[axis] += surfaceArea * surface.material().low();
			axisMid[axis] += surfaceArea * surface.material().mid();
			axisHigh[axis] += surfaceArea * surface.material().high();
		}
		if (weightedArea <= 0.0) {
			alphaLow = AcousticMaterials.defaultMaterial().low();
			alphaMid = AcousticMaterials.defaultMaterial().mid();
			alphaHigh = AcousticMaterials.defaultMaterial().high();
		} else {
			alphaLow /= weightedArea;
			alphaMid /= weightedArea;
			alphaHigh /= weightedArea;
		}
		AxisAbsorption[] axes = new AxisAbsorption[3];
		for (int i = 0; i < axes.length; i++) {
			double sampled = sampledArea[i];
			AcousticMaterial fallback = AcousticMaterials.defaultMaterial();
			double low = sampled > 0.0 ? axisLow[i] / sampled
				: fallback.low();
			double mid = sampled > 0.0 ? axisMid[i] / sampled
				: fallback.mid();
			double high = sampled > 0.0 ? axisHigh[i] / sampled
				: fallback.high();
			axes[i] = new AxisAbsorption(axisArea[i], low, mid, high);
		}

		double effectiveVolume = volume;
		AxisAbsorption effectiveX = axes[0];
		AxisAbsorption effectiveY = axes[1];
		AxisAbsorption effectiveZ = axes[2];
		if (fill != null && fill.complete() && fill.surfaceArea() > 0.0) {
			effectiveVolume = fill.volume();
			alphaLow = fill.alphaLow();
			alphaMid = fill.alphaMid();
			alphaHigh = fill.alphaHigh();
			effectiveX = fill.xAxis().area() > 0.0 ? fill.xAxis() : axes[0];
			effectiveY = fill.yAxis().area() > 0.0 ? fill.yAxis() : axes[1];
			effectiveZ = fill.zAxis().area() > 0.0 ? fill.zAxis() : axes[2];
		}
		return new AcousticRoom(valid, fallbackReason, min, max, volume, area,
			alphaLow, alphaMid, alphaHigh,
			rt60(effectiveVolume, effectiveX, effectiveY, effectiveZ, Band.LOW),
			rt60(effectiveVolume, effectiveX, effectiveY, effectiveZ, Band.MID),
			rt60(effectiveVolume, effectiveX, effectiveY, effectiveZ, Band.HIGH),
			effectiveX, effectiveY, effectiveZ,
			surfaces, fill);
	}

	/** Connected air volume used for RT60; box volume when fill is incomplete. */
	public double effectiveVolume() {
		return fill != null && fill.complete() ? fill.volume() : volume;
	}

	/** Connected boundary area; box area when fill is incomplete. */
	public double effectiveSurfaceArea() {
		return fill != null && fill.complete() ? fill.surfaceArea() : surfaceArea;
	}

	/** Connected air volume in cubic metres. */
	public double effectiveVolumeMeters3() {
		return AcousticScale.cubicBlocksToCubicMeters(effectiveVolume());
	}

	/** Connected boundary area in square metres. */
	public double effectiveSurfaceAreaMeters2() {
		return AcousticScale.squareBlocksToSquareMeters(effectiveSurfaceArea());
	}

	/**
	 * Fitzroy RT60 in seconds. The stored value is computed from block units;
	 * a uniform world-scale change multiplies the decay time linearly.
	 */
	public double rt60LowMeters() {
		return AcousticScale.blocksToMeters(rt60Low);
	}

	public double rt60MidMeters() {
		return AcousticScale.blocksToMeters(rt60Mid);
	}

	public double rt60HighMeters() {
		return AcousticScale.blocksToMeters(rt60High);
	}

	public double openArea() {
		return fill == null ? 0.0 : fill.openArea();
	}

	public boolean fillComplete() {
		return fill != null && fill.complete();
	}

	public double fillCoverage() {
		return fill == null ? 0.0 : fill.coverage(volume);
	}

	/**
	 * Bounded reflection seeds. Flood-fill boundary patches are preferred
	 * because they follow the actual room shape; the six box planes are the
	 * fallback when the fill is unavailable or found no solid faces.
	 */
	public List<AcousticSurface> reflectionSurfaces() {
		if (fill != null && fill.complete()
			&& !fill.reflectionSurfaces().isEmpty()) {
			return fill.reflectionSurfaces();
		}
		return surfaces;
	}

	/**
	 * Stable geometry/material key for mirror discovery and reflection taps.
	 * The snapshot version advances at the room-detection rate even when the
	 * room did not change; using it as a discovery cache key would re-run plane
	 * discovery on every update and make tap keys churn.
	 */
	public long reflectionKey() {
		long hash = 17L;
		// Acoustic scale is not part of the block geometry, but changing it
		// changes delays, gains and FIRs, so caches keyed by this value must
		// rebuild as well.
		hash = 31L * hash + Double.doubleToLongBits(AcousticScale.metersPerBlock());
		hash = 31L * hash + (valid ? 1L : 0L);
		hash = 31L * hash + Double.doubleToLongBits(min.x);
		hash = 31L * hash + Double.doubleToLongBits(min.y);
		hash = 31L * hash + Double.doubleToLongBits(min.z);
		hash = 31L * hash + Double.doubleToLongBits(max.x);
		hash = 31L * hash + Double.doubleToLongBits(max.y);
		hash = 31L * hash + Double.doubleToLongBits(max.z);
		hash = 31L * hash + surfaces.size();
		// Order-sensitive hashing: summing surface hashes can hide a reorder
		// or two cancelling changes.
		for (AcousticSurface surface : surfaces) {
			hash = 31L * hash + surface.hashCode();
		}
		if (fill != null) {
			hash = 31L * hash + (fill.complete() ? 1L : 0L);
			hash = 31L * hash + fill.openFaces();
			hash = 31L * hash + Double.doubleToLongBits(fill.min().x);
			hash = 31L * hash + Double.doubleToLongBits(fill.min().y);
			hash = 31L * hash + Double.doubleToLongBits(fill.min().z);
			hash = 31L * hash + Double.doubleToLongBits(fill.max().x);
			hash = 31L * hash + Double.doubleToLongBits(fill.max().y);
			hash = 31L * hash + Double.doubleToLongBits(fill.max().z);
			List<AcousticSurface> patches = fill.reflectionSurfaces();
			hash = 31L * hash + patches.size();
			for (AcousticSurface patch : patches) {
				hash = 31L * hash + patch.hashCode();
			}
		}
		return hash;
	}

	/**
	 * Schroeder frequency from the mid-band Fitzroy RT60 and connected air
	 * volume: {@code f_s = 2000 * sqrt(RT60_mid / V_eff)}. Returns the 1000 Hz
	 * fallback when either value is invalid, and clamps to [50, 2000] Hz.
	 */
	public double schroederHz() {
		double effective = effectiveVolumeMeters3();
		double rt60 = rt60MidMeters();
		if (!(effective > 0.0) || !Double.isFinite(rt60) || !(rt60 > 0.0)) {
			return DEFAULT_SCHROEDER_HZ;
		}
		double frequency = SCHROEDER_CONSTANT * Math.sqrt(rt60 / effective);
		if (!Double.isFinite(frequency)) {
			return DEFAULT_SCHROEDER_HZ;
		}
		return Math.max(MIN_SCHROEDER_HZ,
			Math.min(MAX_SCHROEDER_HZ, frequency));
	}

	/**
	 * Fitzroy RT60: the area-weighted harmonic mean of the three axial Eyring
	 * decay times,
	 * {@code 0.161 V / S^2 * sum(S_i / -ln(1 - alpha_i))}. It reduces to
	 * Eyring when all three axes have the same absorption. A perfectly
	 * reflective axis pair ({@code alpha_i = 0}) gives an infinite decay time,
	 * matching the model's trapped axial field.
	 */
	private static double rt60(double volume, AxisAbsorption x, AxisAbsorption y,
							   AxisAbsorption z, Band band) {
		double totalArea = x.area() + y.area() + z.area();
		if (volume <= 0.0 || totalArea <= 0.0) {
			// Callers that need a finite value clamp the RT60 themselves.
			return Double.POSITIVE_INFINITY;
		}
		double sum = fitzroyTerm(x.area(), band.alpha(x))
			+ fitzroyTerm(y.area(), band.alpha(y))
			+ fitzroyTerm(z.area(), band.alpha(z));
		if (!Double.isFinite(sum)) {
			return Double.POSITIVE_INFINITY;
		}
		return FITZROY * volume / (totalArea * totalArea) * sum;
	}

	private static double fitzroyTerm(double area, double alpha) {
		if (area <= 0.0) {
			return 0.0;
		}
		if (alpha <= 0.0) {
			return Double.POSITIVE_INFINITY;
		}
		if (alpha >= 1.0) {
			return 0.0;
		}
		return area / -Math.log(1.0 - alpha);
	}

	private enum Band {
		LOW,
		MID,
		HIGH;

		private double alpha(AxisAbsorption axis) {
			return switch (this) {
				case LOW -> axis.alphaLow();
				case MID -> axis.alphaMid();
				case HIGH -> axis.alphaHigh();
			};
		}
	}
}
