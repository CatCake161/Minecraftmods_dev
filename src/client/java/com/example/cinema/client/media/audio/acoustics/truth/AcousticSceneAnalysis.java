package com.example.cinema.client.media.audio.acoustics.truth;

import com.example.cinema.client.media.audio.AcousticScale;
import com.example.cinema.client.media.audio.acoustics.geometry.AcousticVoxelGrid;
import com.example.cinema.client.media.audio.acoustics.room.AcousticMaterial;
import com.example.cinema.client.media.audio.acoustics.room.AcousticMaterials;
import com.example.cinema.client.media.audio.acoustics.room.AcousticSurface;
import com.example.cinema.client.media.audio.acoustics.room.AxisAbsorption;
import com.example.cinema.client.media.audio.acoustics.room.RoomFill;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Acoustic metrics derived directly from the canonical scene truth grid.
 *
 * <p>Bounds are the outer block-face bounds of the truth grid, surfaces are
 * its six boundary faces, and the fill/RT60 figures come from the
 * listener-connected air cells.
 */
public final class AcousticSceneAnalysis {
	private static final double FITZROY = 0.161;
	private static final double MIN_SCHROEDER_HZ = 50.0;
	private static final double MAX_SCHROEDER_HZ = 2_000.0;
	private static final double DEFAULT_SCHROEDER_HZ = 1_000.0;
	private static final double FILL_EXTENSION_EPSILON = 0.5;

	private final boolean valid;
	private final String fallbackReason;
	private final Vec3 min;
	private final Vec3 max;
	private final Vec3 acousticMin;
	private final Vec3 acousticMax;
	private final double volume;
	private final double surfaceArea;
	private final double alphaLow;
	private final double alphaMid;
	private final double alphaHigh;
	private final double rt60Low;
	private final double rt60Mid;
	private final double rt60High;
	private final AxisAbsorption xAxis;
	private final AxisAbsorption yAxis;
	private final AxisAbsorption zAxis;
	private final List<AcousticSurface> surfaces;
	private final RoomFill fill;
	private final List<Map<String, Double>> planeWallFractions;
	private final long reflectionKey;

	private AcousticSceneAnalysis(boolean valid, String fallbackReason,
								 Vec3 min, Vec3 max, List<AcousticSurface> surfaces,
								 RoomFill fill, Vec3 acousticMin, Vec3 acousticMax,
								 double volume, double surfaceArea,
								 double alphaLow, double alphaMid, double alphaHigh,
								 AxisAbsorption xAxis, AxisAbsorption yAxis,
								 AxisAbsorption zAxis,
								 List<Map<String, Double>> planeWallFractions,
								 long reflectionKey) {
		this.valid = valid;
		this.fallbackReason = fallbackReason == null ? "" : fallbackReason;
		this.min = min;
		this.max = max;
		this.acousticMin = acousticMin;
		this.acousticMax = acousticMax;
		this.volume = volume;
		this.surfaceArea = surfaceArea;
		this.alphaLow = alphaLow;
		this.alphaMid = alphaMid;
		this.alphaHigh = alphaHigh;
		this.xAxis = xAxis;
		this.yAxis = yAxis;
		this.zAxis = zAxis;
		this.surfaces = List.copyOf(surfaces);
		this.fill = fill;
		this.planeWallFractions = planeWallFractions;
		this.reflectionKey = reflectionKey;
		double effectiveVolume = fill != null && fill.complete()
			&& fill.surfaceArea() > 0.0 ? fill.volume() : volume;
		this.rt60Low = rt60(effectiveVolume, xAxis, yAxis, zAxis, 0);
		this.rt60Mid = rt60(effectiveVolume, xAxis, yAxis, zAxis, 1);
		this.rt60High = rt60(effectiveVolume, xAxis, yAxis, zAxis, 2);
	}

	public static AcousticSceneAnalysis from(AcousticSceneTruth truth) {
		if (truth == null) {
			throw new IllegalArgumentException("truth must not be null");
		}
		AcousticVoxelGrid grid = truth.grid();
		Vec3 min = new Vec3(grid.originX, grid.originY, grid.originZ);
		Vec3 max = new Vec3(grid.originX + grid.sizeX,
			grid.originY + grid.sizeY, grid.originZ + grid.sizeZ);
		boolean inside = truth.listenerInsideGrid();
		boolean valid = inside && truth.connectedGrid() != null
			&& truth.connectedAirCells() > 0;
		String reason = valid ? "" : !inside
			? "listener outside scene truth grid"
			: "scene truth grid has no connected air around the listener";

		BoundarySample[] boundary = new BoundarySample[6];
		for (int i = 0; i < 6; i++) {
			boundary[i] = new BoundarySample();
		}
		sampleBoundary(grid, boundary);
		List<AcousticSurface> surfaces = buildSurfaces(min, max, boundary);

		RoomFill fill = null;
		if (truth.listenerInsideGrid()) {
			fill = buildFill(truth, grid, boundary, min, max);
		}
		Vec3 acousticMin = min;
		Vec3 acousticMax = max;
		if (fill != null && fill.complete()) {
			acousticMin = unionMin(min, fill.min());
			acousticMax = unionMax(max, fill.max());
		}
		BoxValues box = boxValues(min, max, surfaces);
		double[] alphas = fill != null && fill.complete()
			&& fill.surfaceArea() > 0.0
			? new double[]{fill.alphaLow(), fill.alphaMid(), fill.alphaHigh()}
			: new double[]{box.alphaLow, box.alphaMid, box.alphaHigh};
		AxisAbsorption xAxis = chooseAxis(fill == null ? null : fill.xAxis(),
			box.xAxis, fill != null && fill.complete());
		AxisAbsorption yAxis = chooseAxis(fill == null ? null : fill.yAxis(),
			box.yAxis, fill != null && fill.complete());
		AxisAbsorption zAxis = chooseAxis(fill == null ? null : fill.zAxis(),
			box.zAxis, fill != null && fill.complete());
		List<Map<String, Double>> wallFractions =
			computePlaneWallFractions(surfaces);
		long key = reflectionKey(valid, min, max, surfaces, fill);
		return new AcousticSceneAnalysis(valid, reason, min, max, surfaces,
			fill, acousticMin, acousticMax, box.volume, box.surfaceArea,
			alphas[0], alphas[1], alphas[2], xAxis, yAxis, zAxis,
			wallFractions, key);
	}

	public boolean valid() {
		return valid;
	}

	public String fallbackReason() {
		return fallbackReason;
	}

	public Vec3 min() {
		return min;
	}

	public Vec3 max() {
		return max;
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

	public double widthMeters() {
		return AcousticScale.blocksToMeters(width());
	}

	public double heightMeters() {
		return AcousticScale.blocksToMeters(height());
	}

	public double depthMeters() {
		return AcousticScale.blocksToMeters(depth());
	}

	public double diagonalMeters() {
		double w = widthMeters();
		double h = heightMeters();
		double d = depthMeters();
		return Math.sqrt(w * w + h * h + d * d);
	}

	public double volume() {
		return volume;
	}

	public double surfaceArea() {
		return surfaceArea;
	}

	public double alphaLow() {
		return alphaLow;
	}

	public double alphaMid() {
		return alphaMid;
	}

	public double alphaHigh() {
		return alphaHigh;
	}

	public double rt60Low() {
		return rt60Low;
	}

	public double rt60Mid() {
		return rt60Mid;
	}

	public double rt60High() {
		return rt60High;
	}

	public double rt60LowMeters() {
		return AcousticScale.blocksToMeters(rt60Low);
	}

	public double rt60MidMeters() {
		return AcousticScale.blocksToMeters(rt60Mid);
	}

	public double rt60HighMeters() {
		return AcousticScale.blocksToMeters(rt60High);
	}

	public AxisAbsorption xAxis() {
		return xAxis;
	}

	public AxisAbsorption yAxis() {
		return yAxis;
	}

	public AxisAbsorption zAxis() {
		return zAxis;
	}

	public List<AcousticSurface> surfaces() {
		return surfaces;
	}

	public RoomFill fill() {
		return fill;
	}

	public Vec3 acousticMin() {
		return acousticMin;
	}

	public Vec3 acousticMax() {
		return acousticMax;
	}

	public double acousticWidthMeters() {
		return AcousticScale.blocksToMeters(acousticMax.x - acousticMin.x);
	}

	public double acousticHeightMeters() {
		return AcousticScale.blocksToMeters(acousticMax.y - acousticMin.y);
	}

	public double acousticDepthMeters() {
		return AcousticScale.blocksToMeters(acousticMax.z - acousticMin.z);
	}

	public String sizeLabel() {
		return String.format(java.util.Locale.ROOT, "%.2f x %.2f x %.2f m",
			widthMeters(), heightMeters(), depthMeters());
	}

	public String acousticSizeLabel() {
		return String.format(java.util.Locale.ROOT, "%.2f x %.2f x %.2f m",
			acousticWidthMeters(), acousticHeightMeters(),
			acousticDepthMeters());
	}

	public double effectiveVolume() {
		return fill != null && fill.complete() ? fill.volume() : volume;
	}

	public double effectiveSurfaceArea() {
		return fill != null && fill.complete() ? fill.surfaceArea() : surfaceArea;
	}

	public double effectiveVolumeMeters3() {
		return AcousticScale.cubicBlocksToCubicMeters(effectiveVolume());
	}

	public double effectiveSurfaceAreaMeters2() {
		return AcousticScale.squareBlocksToSquareMeters(effectiveSurfaceArea());
	}

	public double volumeMeters3() {
		return AcousticScale.cubicBlocksToCubicMeters(volume);
	}

	public double surfaceAreaMeters2() {
		return AcousticScale.squareBlocksToSquareMeters(surfaceArea);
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

	public List<AcousticSurface> reflectionSurfaces() {
		if (fill != null && fill.complete()
			&& !fill.reflectionSurfaces().isEmpty()) {
			return fill.reflectionSurfaces();
		}
		return surfaces;
	}

	public long reflectionKey() {
		return reflectionKey;
	}

	public double schroederHz() {
		double vol = effectiveVolumeMeters3();
		double rt = rt60MidMeters();
		if (!valid || !(vol > 0.0) || !Double.isFinite(rt)) {
			return DEFAULT_SCHROEDER_HZ;
		}
		double frequency = 2000.0 * Math.sqrt(rt / vol);
		if (!Double.isFinite(frequency)) {
			return DEFAULT_SCHROEDER_HZ;
		}
		return Math.max(MIN_SCHROEDER_HZ,
			Math.min(MAX_SCHROEDER_HZ, frequency));
	}

	public List<Map<String, Double>> planeWallFractions() {
		return planeWallFractions;
	}

	public List<Map<String, Double>> impedanceWallFractions() {
		if (fill != null && fill.complete()
			&& extendsBeyondBox(fill)) {
			return fill.wallFractions();
		}
		return planeWallFractions;
	}

	private boolean extendsBeyondBox(RoomFill roomFill) {
		return roomFill.min().x < min.x - FILL_EXTENSION_EPSILON
			|| roomFill.min().y < min.y - FILL_EXTENSION_EPSILON
			|| roomFill.min().z < min.z - FILL_EXTENSION_EPSILON
			|| roomFill.max().x > max.x + FILL_EXTENSION_EPSILON
			|| roomFill.max().y > max.y + FILL_EXTENSION_EPSILON
			|| roomFill.max().z > max.z + FILL_EXTENSION_EPSILON;
	}

	private static AxisAbsorption chooseAxis(AxisAbsorption fillAxis,
											 AxisAbsorption boxAxis,
											 boolean useFill) {
		return useFill && fillAxis != null && fillAxis.area() > 0.0
			? fillAxis : boxAxis;
	}

	private static double rt60(double volume, AxisAbsorption xAxis,
							   AxisAbsorption yAxis, AxisAbsorption zAxis,
							   int band) {
		double totalArea = xAxis.area() + yAxis.area() + zAxis.area();
		if (!(volume > 0.0) || !(totalArea > 0.0)) {
			return Double.POSITIVE_INFINITY;
		}
		double sum = fitzroyTerm(xAxis, band)
			+ fitzroyTerm(yAxis, band) + fitzroyTerm(zAxis, band);
		if (!Double.isFinite(sum)) {
			return Double.POSITIVE_INFINITY;
		}
		return FITZROY * volume / (totalArea * totalArea) * sum;
	}

	private static double fitzroyTerm(AxisAbsorption axis, int band) {
		if (axis.area() <= 0.0) {
			return 0.0;
		}
		double alpha = band == 0 ? axis.alphaLow()
			: band == 1 ? axis.alphaMid() : axis.alphaHigh();
		if (alpha <= 0.0) {
			return Double.POSITIVE_INFINITY;
		}
		if (alpha >= 1.0) {
			return 0.0;
		}
		return axis.area() / -Math.log(1.0 - alpha);
	}

	private static BoxValues boxValues(Vec3 min, Vec3 max,
									   List<AcousticSurface> surfaces) {
		double dx = Math.max(0.0, max.x - min.x);
		double dy = Math.max(0.0, max.y - min.y);
		double dz = Math.max(0.0, max.z - min.z);
		double volume = dx * dy * dz;
		double surfaceArea = 2.0 * (dx * dy + dx * dz + dy * dz);
		double[] axisAreas = {2.0 * dy * dz, 2.0 * dx * dz, 2.0 * dx * dy};
		double weighted = 0.0;
		double[] weightedAlpha = new double[3];
		double[] axisSampledArea = new double[3];
		double[][] axisAlpha = new double[3][3];
		for (AcousticSurface surface : surfaces) {
			double area = surface.area();
			AcousticMaterial material = surface.material();
			weighted += area;
			weightedAlpha[0] += area * material.low();
			weightedAlpha[1] += area * material.mid();
			weightedAlpha[2] += area * material.high();
			int axis = surface.axis().ordinal();
			axisSampledArea[axis] += area;
			axisAlpha[axis][0] += area * material.low();
			axisAlpha[axis][1] += area * material.mid();
			axisAlpha[axis][2] += area * material.high();
		}
		AcousticMaterial fallback = AcousticMaterials.defaultMaterial();
		double alphaLow = weighted > 0.0 ? weightedAlpha[0] / weighted : fallback.low();
		double alphaMid = weighted > 0.0 ? weightedAlpha[1] / weighted : fallback.mid();
		double alphaHigh = weighted > 0.0 ? weightedAlpha[2] / weighted : fallback.high();
		AxisAbsorption[] axes = new AxisAbsorption[3];
		for (int axis = 0; axis < 3; axis++) {
			double aLow = axisSampledArea[axis] > 0.0
				? axisAlpha[axis][0] / axisSampledArea[axis] : fallback.low();
			double aMid = axisSampledArea[axis] > 0.0
				? axisAlpha[axis][1] / axisSampledArea[axis] : fallback.mid();
			double aHigh = axisSampledArea[axis] > 0.0
				? axisAlpha[axis][2] / axisSampledArea[axis] : fallback.high();
			axes[axis] = new AxisAbsorption(axisAreas[axis], aLow, aMid, aHigh);
		}
		return new BoxValues(volume, surfaceArea, alphaLow, alphaMid, alphaHigh,
			axes[0], axes[1], axes[2]);
	}

	private static RoomFill buildFill(AcousticSceneTruth truth,
									  AcousticVoxelGrid original,
									  BoundarySample[] boundary,
									  Vec3 boxMin, Vec3 boxMax) {
		AcousticVoxelGrid connected = truth.connectedGrid();
		if (connected == null) {
			return null;
		}
		int sizeX = connected.sizeX;
		int sizeY = connected.sizeY;
		int sizeZ = connected.sizeZ;
		int cells = 0;
		double openArea = 0.0;
		int openFaces = 0;
		double surfaceArea = 0.0;
		double[] alphaSums = new double[3];
		double[] axisArea = new double[3];
		double[][] axisAlpha = new double[3][3];
		long cellMinX = Long.MAX_VALUE;
		long cellMinY = Long.MAX_VALUE;
		long cellMinZ = Long.MAX_VALUE;
		long cellMaxX = Long.MIN_VALUE;
		long cellMaxY = Long.MIN_VALUE;
		long cellMaxZ = Long.MIN_VALUE;
		Map<String, Double>[] wallCounts = new HashMap[6];
		for (int i = 0; i < 6; i++) {
			wallCounts[i] = new HashMap<>();
		}
		int[][] dirs = {
			{-1, 0, 0, 1}, {1, 0, 0, -1},
			{0, -1, 0, 1}, {0, 1, 0, -1},
			{0, 0, -1, 1}, {0, 0, 1, -1}
		};
		AcousticMaterial fallback = AcousticMaterials.defaultMaterial();
		for (int z = 0; z < sizeZ; z++) {
			for (int y = 0; y < sizeY; y++) {
				for (int x = 0; x < sizeX; x++) {
					int index = connected.cellIndex(x, y, z);
					if (connected.solid[index] != 0) {
						continue;
					}
					cells++;
					long bx = (long) Math.floor(connected.originX) + x;
					long by = (long) Math.floor(connected.originY) + y;
					long bz = (long) Math.floor(connected.originZ) + z;
					cellMinX = Math.min(cellMinX, bx);
					cellMinY = Math.min(cellMinY, by);
					cellMinZ = Math.min(cellMinZ, bz);
					cellMaxX = Math.max(cellMaxX, bx + 1);
					cellMaxY = Math.max(cellMaxY, by + 1);
					cellMaxZ = Math.max(cellMaxZ, bz + 1);
					for (int d = 0; d < 6; d++) {
						int nx = x + dirs[d][0];
						int ny = y + dirs[d][1];
						int nz = z + dirs[d][2];
						int axis = d / 2;
						int bit = 1 << d;
						if (nx < 0 || ny < 0 || nz < 0
							|| nx >= sizeX || ny >= sizeY || nz >= sizeZ) {
							openArea += 1.0;
							openFaces |= bit;
							continue;
						}
						int nextIndex = connected.cellIndex(nx, ny, nz);
						if (connected.solid[nextIndex] == 0) {
							continue;
						}
						int originalIndex = original.cellIndex(nx, ny, nz);
						if (original.solid[originalIndex] == 0) {
							openArea += 1.0;
							openFaces |= bit;
							continue;
						}
						surfaceArea += 1.0;
						axisArea[axis] += 1.0;
						AcousticMaterial material = materialAt(original,
							nx, ny, nz);
						alphaSums[0] += material.low();
						alphaSums[1] += material.mid();
						alphaSums[2] += material.high();
						axisAlpha[axis][0] += material.low();
						axisAlpha[axis][1] += material.mid();
						axisAlpha[axis][2] += material.high();
						int wall = axis * 2 + (dirs[d][3] > 0 ? 0 : 1);
						wallCounts[wall].merge(material.name(), 1.0,
							Double::sum);
					}
				}
			}
		}
		if (cells == 0) {
			return null;
		}
		double[] alpha = new double[3];
		for (int band = 0; band < 3; band++) {
			alpha[band] = surfaceArea > 0.0
				? alphaSums[band] / surfaceArea
				: (band == 0 ? fallback.low() : band == 1 ? fallback.mid()
					: fallback.high());
		}
		AxisAbsorption[] axes = new AxisAbsorption[3];
		for (int axis = 0; axis < 3; axis++) {
			double aLow = axisArea[axis] > 0.0
				? axisAlpha[axis][0] / axisArea[axis] : fallback.low();
			double aMid = axisArea[axis] > 0.0
				? axisAlpha[axis][1] / axisArea[axis] : fallback.mid();
			double aHigh = axisArea[axis] > 0.0
				? axisAlpha[axis][2] / axisArea[axis] : fallback.high();
			axes[axis] = new AxisAbsorption(axisArea[axis], aLow, aMid, aHigh);
		}
		List<Map<String, Double>> wallFractions = new ArrayList<>(6);
		for (int i = 0; i < 6; i++) {
			wallFractions.add(normalizeFractions(wallCounts[i]));
		}
		Vec3 fillMin = new Vec3(cellMinX, cellMinY, cellMinZ);
		Vec3 fillMax = new Vec3(cellMaxX, cellMaxY, cellMaxZ);
		List<AcousticSurface> reflectionSurfaces =
			buildSurfaces(boxMin, boxMax, boundary);
		return new RoomFill(cells, surfaceArea, openArea, alpha[0], alpha[1],
			alpha[2], axes[0], axes[1], axes[2], cells, true, openFaces,
			fillMin, fillMax, truth.gameTime(), reflectionSurfaces,
			wallFractions);
	}

	private static AcousticMaterial materialAt(AcousticVoxelGrid grid,
											   int x, int y, int z) {
		int id = grid.materialIdAt(x, y, z);
		if (id >= 0 && id < grid.materials.size()) {
			return grid.materials.get(id);
		}
		return AcousticMaterials.defaultMaterial();
	}

	private static void sampleBoundary(AcousticVoxelGrid grid,
									   BoundarySample[] samples) {
		int sizeX = grid.sizeX;
		int sizeY = grid.sizeY;
		int sizeZ = grid.sizeZ;
		for (int z = 0; z < sizeZ; z++) {
			for (int y = 0; y < sizeY; y++) {
				sampleCell(grid, 0, y, z, samples[0]);
				sampleCell(grid, sizeX - 1, y, z, samples[1]);
			}
		}
		for (int z = 0; z < sizeZ; z++) {
			for (int x = 0; x < sizeX; x++) {
				sampleCell(grid, x, 0, z, samples[2]);
				sampleCell(grid, x, sizeY - 1, z, samples[3]);
			}
		}
		for (int y = 0; y < sizeY; y++) {
			for (int x = 0; x < sizeX; x++) {
				sampleCell(grid, x, y, 0, samples[4]);
				sampleCell(grid, x, y, sizeZ - 1, samples[5]);
			}
		}
	}

	private static void sampleCell(AcousticVoxelGrid grid, int x, int y,
								   int z, BoundarySample sample) {
		int index = grid.cellIndex(x, y, z);
		if (grid.solid[index] == 0) {
			return;
		}
		AcousticMaterial material = materialAt(grid, x, y, z);
		sample.add(material);
	}

	private static List<AcousticSurface> buildSurfaces(Vec3 min, Vec3 max,
													  BoundarySample[] samples) {
		List<AcousticSurface> surfaces = new ArrayList<>(6);
		surfaces.add(surface(AcousticSurface.Axis.X, min.x, 1.0,
			min.z, max.z, min.y, max.y, samples[0]));
		surfaces.add(surface(AcousticSurface.Axis.X, max.x, -1.0,
			min.z, max.z, min.y, max.y, samples[1]));
		surfaces.add(surface(AcousticSurface.Axis.Y, min.y, 1.0,
			min.x, max.x, min.z, max.z, samples[2]));
		surfaces.add(surface(AcousticSurface.Axis.Y, max.y, -1.0,
			min.x, max.x, min.z, max.z, samples[3]));
		surfaces.add(surface(AcousticSurface.Axis.Z, min.z, 1.0,
			min.x, max.x, min.y, max.y, samples[4]));
		surfaces.add(surface(AcousticSurface.Axis.Z, max.z, -1.0,
			min.x, max.x, min.y, max.y, samples[5]));
		return surfaces;
	}

	private static AcousticSurface surface(AcousticSurface.Axis axis,
										   double coordinate, double normal,
										   double minU, double maxU,
										   double minV, double maxV,
										   BoundarySample sample) {
		AcousticMaterial material = sample.material();
		return new AcousticSurface(axis, coordinate, normal, minU, maxU,
			minV, maxV, material, Math.max(1, sample.count),
			sample.fractions());
	}

	private static List<Map<String, Double>> computePlaneWallFractions(
		List<AcousticSurface> surfaces) {
		List<Map<String, Double>> fractions = new ArrayList<>(6);
		for (int i = 0; i < 6; i++) {
			fractions.add(Map.of());
		}
		for (AcousticSurface surface : surfaces) {
			int index = surface.axis().ordinal() * 2
				+ (surface.normal() > 0.0 ? 0 : 1);
			if (surface.materialFractions().isEmpty()) {
				fractions.set(index, Map.of(surface.material().name(), 1.0));
			} else {
				fractions.set(index, surface.materialFractions());
			}
		}
		return List.copyOf(fractions);
	}

	private static Map<String, Double> normalizeFractions(
		Map<String, Double> counts) {
		double total = 0.0;
		for (double value : counts.values()) {
			total += value;
		}
		if (total <= 0.0) {
			return Map.of();
		}
		Map<String, Double> result = new HashMap<>();
		for (Map.Entry<String, Double> entry : counts.entrySet()) {
			result.put(entry.getKey(), entry.getValue() / total);
		}
		return Map.copyOf(result);
	}

	private static long reflectionKey(boolean valid, Vec3 min, Vec3 max,
									  List<AcousticSurface> surfaces,
									  RoomFill fill) {
		long hash = 17L;
		hash = 31L * hash + Double.hashCode(AcousticScale.metersPerBlock());
		hash = 31L * hash + (valid ? 1 : 0);
		hash = mixVec3(hash, min);
		hash = mixVec3(hash, max);
		hash = 31L * hash + surfaces.size();
		for (AcousticSurface surface : surfaces) {
			hash = 31L * hash + surface.hashCode();
		}
		if (fill != null) {
			hash = 31L * hash + (fill.complete() ? 1 : 0);
			hash = 31L * hash + fill.openFaces();
			hash = mixVec3(hash, fill.min());
			hash = mixVec3(hash, fill.max());
			hash = 31L * hash + fill.reflectionSurfaces().size();
			for (AcousticSurface surface : fill.reflectionSurfaces()) {
				hash = 31L * hash + surface.hashCode();
			}
		}
		return hash;
	}

	private static long mixVec3(long hash, Vec3 value) {
		hash = 31L * hash + Double.hashCode(value.x);
		hash = 31L * hash + Double.hashCode(value.y);
		hash = 31L * hash + Double.hashCode(value.z);
		return hash;
	}

	private static Vec3 unionMin(Vec3 first, Vec3 second) {
		return new Vec3(Math.min(first.x, second.x),
			Math.min(first.y, second.y), Math.min(first.z, second.z));
	}

	private static Vec3 unionMax(Vec3 first, Vec3 second) {
		return new Vec3(Math.max(first.x, second.x),
			Math.max(first.y, second.y), Math.max(first.z, second.z));
	}

	private static final class BoxValues {
		private final double volume;
		private final double surfaceArea;
		private final double alphaLow;
		private final double alphaMid;
		private final double alphaHigh;
		private final AxisAbsorption xAxis;
		private final AxisAbsorption yAxis;
		private final AxisAbsorption zAxis;

		private BoxValues(double volume, double surfaceArea, double alphaLow,
						  double alphaMid, double alphaHigh,
						  AxisAbsorption xAxis, AxisAbsorption yAxis,
						  AxisAbsorption zAxis) {
			this.volume = volume;
			this.surfaceArea = surfaceArea;
			this.alphaLow = alphaLow;
			this.alphaMid = alphaMid;
			this.alphaHigh = alphaHigh;
			this.xAxis = xAxis;
			this.yAxis = yAxis;
			this.zAxis = zAxis;
		}
	}

	private static final class BoundarySample {
		private final Map<String, Double> counts = new HashMap<>();
		private final Map<String, AcousticMaterial> materials = new HashMap<>();
		private int count;

		private void add(AcousticMaterial material) {
			count++;
			counts.merge(material.name(), 1.0, Double::sum);
			materials.putIfAbsent(material.name(), material);
		}

		private int count() {
			return count;
		}

		private AcousticMaterial material() {
			if (count == 0 || materials.isEmpty()) {
				return AcousticMaterials.defaultMaterial();
			}
			String best = null;
			double bestCount = -1.0;
			for (Map.Entry<String, Double> entry : counts.entrySet()) {
				if (entry.getValue() > bestCount) {
					bestCount = entry.getValue();
					best = entry.getKey();
				}
			}
			return materials.get(best);
		}

		private Map<String, Double> fractions() {
			return normalizeFractions(counts);
		}
	}
}
