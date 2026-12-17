package com.example.cinema.client.media.audio.acoustics.truth;

import com.example.cinema.client.media.audio.acoustics.geometry.AcousticVoxelGrid;
import com.example.cinema.client.media.audio.acoustics.scene.AcousticListener;
import com.example.cinema.client.media.audio.acoustics.scene.AcousticSpeaker;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

import java.util.List;

/**
 * Builds the canonical {@link AcousticSceneTruth} without using the legacy
 * room box. Bounds are a deterministic function of listener, speakers and a
 * margin, clamped to the world build height. This keeps the canonical path
 * independent from the unstable multi-plane room detection.
 */
public final class AcousticSceneTruthBuilder {
	public static final int DEFAULT_MARGIN = 8;
	public static final int MAX_MARGIN = 32;

	private AcousticSceneTruthBuilder() {
	}

	/** Builds truth for the canonical scene listener and speakers. */
	public static AcousticSceneTruth fromWorld(Level level,
											   AcousticListener listener,
											   List<AcousticSpeaker> speakers,
											   int margin, long version) {
		if (level == null) {
			throw new IllegalArgumentException("level is required");
		}
		if (listener == null) {
			throw new IllegalArgumentException("listener is required");
		}
		int[] bounds = boundsAround(listener.eye(), speakers, margin,
			level.getMinBuildHeight(), level.getMaxBuildHeight() - 1);
		return fromWorldBounds(level, bounds, listener, speakers, version);
	}

	/** Builds truth for explicit inclusive bounds and caller-provided metadata. */
	public static AcousticSceneTruth fromWorldBounds(Level level, int[] bounds,
													 AcousticListener listener,
													 List<AcousticSpeaker> speakers,
													 long version) {
		if (level == null) {
			throw new IllegalArgumentException("level is required");
		}
		if (listener == null) {
			throw new IllegalArgumentException("listener is required");
		}
		validateBounds(bounds);
		long cells = cellCount(bounds);
		if (cells <= 0 || cells > AcousticVoxelGrid.MAX_CELLS) {
			throw new IllegalArgumentException("scene grid too large: "
				+ cells + " cells (max " + AcousticVoxelGrid.MAX_CELLS
				+ "); reduce margin");
		}
		AcousticVoxelGrid grid;
		try {
			grid = AcousticVoxelGrid.from(level, bounds[0], bounds[1],
				bounds[2], bounds[3], bounds[4], bounds[5]);
		} catch (IllegalArgumentException e) {
			throw new IllegalArgumentException("could not build scene grid: "
				+ e.getMessage(), e);
		}
		return AcousticSceneTruth.fromOwnedGrid(grid, listener, speakers,
			version, level.getGameTime());
	}

	/**
	 * Inclusive block-cell bounds around listener, speaker acoustic positions
	 * and speaker block positions, expanded by {@code margin} blocks and
	 * clamped to the build height. Format:
	 * {@code [minX, minY, minZ, maxX, maxY, maxZ]}.
	 */
	public static int[] boundsAround(Vec3 listener, List<AcousticSpeaker> speakers,
									 int margin, int minBuildHeight,
									 int maxBuildHeight) {
		long[] raw = initialBounds(listener, margin, minBuildHeight,
			maxBuildHeight);
		if (speakers != null) {
			for (AcousticSpeaker speaker : speakers) {
				if (speaker == null) {
					continue;
				}
				Vec3 position = speaker.position();
				if (position != null) {
					include(raw, position.x, position.y, position.z);
				}
				if (speaker.blockPos() != null) {
					include(raw, speaker.blockPos().getX(),
						speaker.blockPos().getY(), speaker.blockPos().getZ());
				}
			}
		}
		return finishBounds(raw, margin, minBuildHeight, maxBuildHeight);
	}

	/**
	 * Same canonical bounds for already-derived world speaker positions (RT
	 * uses acoustic front positions). Non-finite speaker coordinates are
	 * ignored instead of poisoning the bounds with NaN.
	 */
	public static int[] boundsAround(Vec3 listener, float[][] speakerPositions,
									 int margin, int minBuildHeight,
									 int maxBuildHeight) {
		long[] raw = initialBounds(listener, margin, minBuildHeight,
			maxBuildHeight);
		if (speakerPositions != null) {
			for (float[] position : speakerPositions) {
				if (position == null || position.length < 3
					|| !Float.isFinite(position[0])
					|| !Float.isFinite(position[1])
					|| !Float.isFinite(position[2])) {
					continue;
				}
				include(raw, position[0], position[1], position[2]);
			}
		}
		return finishBounds(raw, margin, minBuildHeight, maxBuildHeight);
	}

	private static long[] initialBounds(Vec3 listener, int margin,
										int minBuildHeight, int maxBuildHeight) {
		if (listener == null) {
			throw new IllegalArgumentException("listener is required");
		}
		if (!Double.isFinite(listener.x) || !Double.isFinite(listener.y)
			|| !Double.isFinite(listener.z)) {
			throw new IllegalArgumentException("listener position must be finite");
		}
		if (margin < 0 || margin > MAX_MARGIN) {
			throw new IllegalArgumentException("margin must be in 0.." + MAX_MARGIN);
		}
		if (maxBuildHeight < minBuildHeight) {
			throw new IllegalArgumentException("invalid build height range");
		}
		long x = (long) Math.floor(listener.x);
		long y = (long) Math.floor(listener.y);
		long z = (long) Math.floor(listener.z);
		return new long[]{x, y, z, x, y, z};
	}

	private static void include(long[] raw, double x, double y, double z) {
		if (!Double.isFinite(x) || !Double.isFinite(y)
			|| !Double.isFinite(z)) {
			return;
		}
		long cx = (long) Math.floor(x);
		long cy = (long) Math.floor(y);
		long cz = (long) Math.floor(z);
		raw[0] = Math.min(raw[0], cx);
		raw[1] = Math.min(raw[1], cy);
		raw[2] = Math.min(raw[2], cz);
		raw[3] = Math.max(raw[3], cx);
		raw[4] = Math.max(raw[4], cy);
		raw[5] = Math.max(raw[5], cz);
	}

	private static int[] finishBounds(long[] raw, int margin,
									  int minBuildHeight, int maxBuildHeight) {
		long minX = raw[0] - margin;
		long maxX = raw[3] + margin;
		long minY = Math.max(minBuildHeight, raw[1] - margin);
		long maxY = Math.min(maxBuildHeight, raw[4] + margin);
		long minZ = raw[2] - margin;
		long maxZ = raw[5] + margin;
		if (minX < Integer.MIN_VALUE || maxX > Integer.MAX_VALUE
			|| minY < Integer.MIN_VALUE || maxY > Integer.MAX_VALUE
			|| minZ < Integer.MIN_VALUE || maxZ > Integer.MAX_VALUE) {
			throw new IllegalArgumentException("scene bounds overflow integer coordinates");
		}
		if (maxX < minX || maxY < minY || maxZ < minZ) {
			throw new IllegalArgumentException("empty scene bounds");
		}
		return new int[]{
			(int) minX, (int) minY, (int) minZ,
			(int) maxX, (int) maxY, (int) maxZ
		};
	}

	/** Cell count for bounds in the {@link #boundsAround} format. */
	public static long cellCount(int[] bounds) {
		validateBounds(bounds);
		long sx = (long) bounds[3] - bounds[0] + 1L;
		long sy = (long) bounds[4] - bounds[1] + 1L;
		long sz = (long) bounds[5] - bounds[2] + 1L;
		if (sx <= 0L || sy <= 0L || sz <= 0L) {
			return 0L;
		}
		try {
			return Math.multiplyExact(Math.multiplyExact(sx, sy), sz);
		} catch (ArithmeticException e) {
			return Long.MAX_VALUE;
		}
	}

	private static void validateBounds(int[] bounds) {
		if (bounds == null || bounds.length != 6) {
			throw new IllegalArgumentException("bounds must have 6 entries");
		}
	}
}
