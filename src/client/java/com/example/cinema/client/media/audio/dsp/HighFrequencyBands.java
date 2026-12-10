package com.example.cinema.client.media.audio.dsp;

import com.example.cinema.client.media.audio.acoustics.propagation.AirAbsorption;
import com.example.cinema.client.media.audio.acoustics.room.AcousticMaterial;

/**
 * Six high-frequency bands used by R4.
 *
 * <p>Material data currently exposes low/mid/high octave energy coefficients;
 * until the voxel grid carries six measured bands, the 2 kHz band blends mid
 * and high and the 4/8/16 kHz bands use the high coefficient. Air absorption
 * is the real ISO 9613-1 value at each band centre.
 */
public final class HighFrequencyBands {
	public static final int COUNT = 8;
	public static final double[] FREQUENCIES_HZ = {
		250.0, 500.0, 1_000.0, 2_000.0, 4_000.0, 8_000.0, 16_000.0,
		20_000.0
	};

	private HighFrequencyBands() {
	}

	/** Per-band amplitude gain from ISO 9613-1 air absorption. */
	public static float[] airGains(double distanceMeters, double temperatureC,
								   double humidityPercent, double pressureKpa) {
		float[] gains = new float[COUNT];
		double distance = Math.max(0.0, distanceMeters);
		for (int band = 0; band < COUNT; band++) {
			double alpha = AirAbsorption.alphaDbPerMeter(
				FREQUENCIES_HZ[band], temperatureC, humidityPercent,
				pressureKpa);
			gains[band] = (float) Math.pow(10.0, -alpha * distance / 20.0);
		}
		return gains;
	}

	/**
	 * Per-band amplitude reflection from the current three-band material.
	 * 250/500 Hz use the low coefficient, 1 kHz the mid coefficient, 2 kHz
	 * blends mid/high, and 4 kHz and above use the high coefficient. This is
	 * an interim mapping, not measured octave-band data.
	 */
	public static float[] materialGains(AcousticMaterial material) {
		float[] gains = new float[COUNT];
		if (material == null) {
			java.util.Arrays.fill(gains, 1.0f);
			return gains;
		}
		double low = Math.sqrt(Math.max(0.0,
			Math.min(1.0, 1.0 - material.low())));
		double mid = Math.sqrt(Math.max(0.0,
			Math.min(1.0, 1.0 - material.mid())));
		double high = Math.sqrt(Math.max(0.0,
			Math.min(1.0, 1.0 - material.high())));
		double blend = Math.sqrt(0.5 * ((1.0 - material.mid())
			+ (1.0 - material.high())));
		gains[0] = (float) low;
		gains[1] = (float) low;
		gains[2] = (float) mid;
		gains[3] = (float) blend;
		for (int band = 4; band < COUNT; band++) {
			gains[band] = (float) high;
		}
		return gains;
	}

	/** Material reflection multiplied by one-way air absorption. */
	public static float[] combinedGains(AcousticMaterial material,
										double distanceMeters,
										double temperatureC,
										double humidityPercent,
										double pressureKpa) {
		float[] materialGains = materialGains(material);
		float[] airGains = airGains(distanceMeters, temperatureC,
			humidityPercent, pressureKpa);
		for (int band = 0; band < COUNT; band++) {
			materialGains[band] *= airGains[band];
		}
		return materialGains;
	}

	/**
	 * Per-band amplitude attenuation in nepers per metre, ready for the kernel:
	 * {@code exp(-alphaNp[band] * metres)}. The ISO coefficient is in dB/m, so
	 * this is {@code alphaDb * ln(10) / 20}.
	 */
	public static float[] airAttenuationNepersPerMeter(double temperatureC,
													   double humidityPercent,
													   double pressureKpa) {
		float[] alpha = new float[COUNT];
		double scale = Math.log(10.0) / 20.0;
		for (int band = 0; band < COUNT; band++) {
			alpha[band] = (float) (AirAbsorption.alphaDbPerMeter(
				FREQUENCIES_HZ[band], temperatureC, humidityPercent,
				pressureKpa) * scale);
		}
		return alpha;
	}

	/**
	 * Spectral tilt relative to the broadband mid-band path: every band is
	 * divided by {@code sqrt(1 - material.mid())}, the coefficient the ray
	 * tracer already applies per bounce. Band 0 is therefore 1 before air
	 * absorption, so the result can be used as a per-band EQ multiplier
	 * without changing the tap level.
	 */
	public static float[] relativeGains(AcousticMaterial material,
										double distanceMeters,
										double temperatureC,
										double humidityPercent,
										double pressureKpa) {
		float[] gains = combinedGains(material, distanceMeters,
			temperatureC, humidityPercent, pressureKpa);
		if (material == null) {
			return gains;
		}
		double broadband = Math.sqrt(Math.max(1.0e-6,
			Math.min(1.0, 1.0 - material.mid())));
		for (int band = 0; band < COUNT; band++) {
			gains[band] = (float) (gains[band] / broadband);
		}
		return gains;
	}
}
