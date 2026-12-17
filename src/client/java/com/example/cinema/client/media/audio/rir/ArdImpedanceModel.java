package com.example.cinema.client.media.audio.rir;

import com.example.cinema.CinemaLog;
import com.example.cinema.client.media.audio.acoustics.room.AcousticSurface;
import com.example.cinema.client.media.audio.acoustics.truth.AcousticSceneAnalysis;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * PFFDTD 11-branch wall impedance used by the R5 single-box ARD solver.
 *
 * <p>Each material stores {@code DEF = [D, E, F]} per branch:
 * {@code Z_b(jw) = jw D + E + F/(jw)} and {@code Y = sum_b 1/Z_b}. A wall is an
 * area-weighted parallel mix of its materials. The modal perturbation is
 * {@code sigma = c/(2V) * sum_w Re(Y_w) * integral_w} and
 * {@code domega = -c/(2V) * sum_w Im(Y_w) * integral_w}, with the rigid-box
 * mode shapes normalised to unit volume mean square.
 *
 * <p>The DEF tables come from {@code assets/cinema/audio/ard-impedance.json},
 * generated from the PFFDTD H5 fits. A room whose wall materials are not all
 * present in that table returns {@code null}; callers then keep the existing
 * uniform-RT60 damping rather than silently mixing models.
 */
public final class ArdImpedanceModel {
	private static final double SOUND_SPEED = 343.0;
	private static final String RESOURCE =
		"/assets/cinema/audio/ard-impedance.json";

	private static volatile Map<String, double[][]> defs;
	private static volatile boolean loaded;

	private ArdImpedanceModel() {
	}

	/** Six wall fraction maps plus the shared material tables. */
	public static final class WallModel {
		private final Map<String, Double>[] walls;
		private final Map<String, double[][]> tables;
		private final double lengthX;
		private final double lengthY;
		private final double lengthZ;
		private final double volume;

		private WallModel(Map<String, Double>[] walls,
						  Map<String, double[][]> tables,
						  double lengthX, double lengthY, double lengthZ) {
			this.walls = walls;
			this.tables = tables;
			this.lengthX = lengthX;
			this.lengthY = lengthY;
			this.lengthZ = lengthZ;
			this.volume = lengthX * lengthY * lengthZ;
		}

		/** Damping and frequency shift for one rigid-box mode. */
		public Damping damping(double w2, int kx, int ky, int kz) {
			double omega = Math.max(Math.sqrt(Math.max(w2, 0.0)), 1.0e-3);
			double nzero = (kx > 0 ? 1 : 0) + (ky > 0 ? 1 : 0)
				+ (kz > 0 ? 1 : 0);
			double fx = kx > 0 ? lengthX * 0.5 : lengthX;
			double fy = ky > 0 ? lengthY * 0.5 : lengthY;
			double fz = kz > 0 ? lengthZ * 0.5 : lengthZ;
			double norm = Math.pow(2.0, nzero);
			double ix = norm * fy * fz;
			double iy = norm * fx * fz;
			double iz = norm * fx * fy;
			double[] integrals = {ix, ix, iy, iy, iz, iz};
			double sigma = 0.0;
			double domega = 0.0;
			for (int wall = 0; wall < 6; wall++) {
				Map<String, Double> fractions = walls[wall];
				if (fractions == null || fractions.isEmpty()) {
					continue;
				}
				double admittanceRe = 0.0;
				double admittanceIm = 0.0;
				for (Map.Entry<String, Double> entry : fractions.entrySet()) {
					double[][] table = tables.get(entry.getKey());
					if (table == null) {
						continue;
					}
					double fraction = entry.getValue();
					for (double[] branch : table) {
						double d = branch[0];
						double e = branch[1];
						double f = branch[2];
						double zr = e;
						double zi = omega * d - f / omega;
						double den = zr * zr + zi * zi;
						if (den < 1.0e-30) {
							continue;
						}
						admittanceRe += fraction * zr / den;
						admittanceIm += fraction * (-zi / den);
					}
				}
				double integral = integrals[wall];
				sigma += admittanceRe * integral;
				domega += -admittanceIm * integral;
			}
			double scale = SOUND_SPEED / (2.0 * volume);
			return new Damping(sigma * scale, domega * scale);
		}
	}

	public record Damping(double sigma, double dOmega) {
	}

	/**
	 * Builds the six-wall model, or returns {@code null} when any wall is
	 * missing material fractions or a DEF table.
	 */
	public static WallModel forRoom(AcousticSceneAnalysis room, double lengthX,
									double lengthY, double lengthZ) {
		Map<String, double[][]> tables = tables();
		if (tables.isEmpty()) {
			return null;
		}
		if (room == null) {
			return null;
		}
		WallModel model = fromWalls(room.impedanceWallFractions(), tables,
			lengthX, lengthY, lengthZ, false);
		if (model != null) {
			return model;
		}
		if (room.surfaces().isEmpty()) {
			return null;
		}
		@SuppressWarnings("unchecked")
		Map<String, Double>[] walls = new Map[6];
		double[] areas = new double[6];
		for (AcousticSurface surface : room.surfaces()) {
			if (surface == null || surface.materialFractions().isEmpty()) {
				continue;
			}
			int wall = surface.axis().ordinal() * 2
				+ (surface.normal() > 0.0 ? 0 : 1);
			double area = surface.area();
			if (walls[wall] != null && area < areas[wall]) {
				continue;
			}
			walls[wall] = surface.materialFractions();
			areas[wall] = area;
		}
		return fromWalls(java.util.Arrays.asList(walls), tables,
			lengthX, lengthY, lengthZ, false);
	}

	/**
	 * Builds a model for one multi-box subdomain. Empty faces are open
	 * interfaces (zero wall admittance) rather than an error.
	 */
	public static WallModel forBox(java.util.List<Map<String, Double>> walls,
								   double lengthX, double lengthY,
								   double lengthZ) {
		Map<String, double[][]> tables = tables();
		if (tables.isEmpty() || walls == null || walls.size() != 6) {
			return null;
		}
		return fromWalls(walls, tables, lengthX, lengthY, lengthZ, true);
	}

	private static WallModel fromWalls(java.util.List<Map<String, Double>> walls,
									   Map<String, double[][]> tables,
									   double lengthX, double lengthY,
									   double lengthZ, boolean allowOpen) {
		if (walls.size() != 6) {
			return null;
		}
		@SuppressWarnings("unchecked")
		Map<String, Double>[] copy = new Map[6];
		boolean any = false;
		for (int wall = 0; wall < 6; wall++) {
			Map<String, Double> fractions = walls.get(wall);
			if (fractions == null || fractions.isEmpty()) {
				if (!allowOpen) {
					return null;
				}
				copy[wall] = Map.of();
				continue;
			}
			any = true;
			for (String name : fractions.keySet()) {
				if (!tables.containsKey(name)) {
					return null;
				}
			}
			copy[wall] = fractions;
		}
		return any ? new WallModel(copy, tables, lengthX, lengthY, lengthZ)
			: null;
	}

	private static Map<String, double[][]> tables() {
		if (!loaded) {
			synchronized (ArdImpedanceModel.class) {
				if (!loaded) {
					defs = loadTables();
					loaded = true;
				}
			}
		}
		return defs;
	}

	private static Map<String, double[][]> loadTables() {
		try (InputStream input = ArdImpedanceModel.class
			.getResourceAsStream(RESOURCE)) {
			if (input == null) {
				CinemaLog.warn(CinemaLog.AUDIO,
					"ARD impedance table missing: {}", RESOURCE);
				return Map.of();
			}
			JsonObject root = JsonParser.parseReader(new InputStreamReader(
				input, StandardCharsets.UTF_8)).getAsJsonObject();
			JsonObject defsJson = root.getAsJsonObject("defs");
			if (defsJson == null) {
				return Map.of();
			}
			Map<String, double[][]> map = new LinkedHashMap<>();
			for (Map.Entry<String, JsonElement> entry : defsJson.entrySet()) {
				JsonArray rows = entry.getValue().getAsJsonArray();
				double[][] table = new double[rows.size()][3];
				for (int i = 0; i < rows.size(); i++) {
					JsonArray row = rows.get(i).getAsJsonArray();
					if (row.size() < 3) {
						continue;
					}
					table[i][0] = row.get(0).getAsDouble();
					table[i][1] = row.get(1).getAsDouble();
					table[i][2] = row.get(2).getAsDouble();
				}
				map.put(entry.getKey(), table);
			}
			CinemaLog.info(CinemaLog.AUDIO,
				"ARD impedance table loaded: {} materials", map.size());
			return Map.copyOf(map);
		} catch (Throwable t) {
			CinemaLog.warn(CinemaLog.AUDIO,
				"ARD impedance table failed: {}", t.toString());
			return Map.of();
		}
	}
}
