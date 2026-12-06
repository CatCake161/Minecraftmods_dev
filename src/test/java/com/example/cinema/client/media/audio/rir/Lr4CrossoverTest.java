package com.example.cinema.client.media.audio.rir;

import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Lr4CrossoverTest {
	private static final int SAMPLE_RATE = 48_000;
	private static final double FC = 521.0;

	@Test
	void branchesAreMinusSixDbAtCrossover() {
		int frames = SAMPLE_RATE;
		float[][] input = new float[1][frames];
		for (int i = 0; i < frames; i++) {
			input[0][i] = (float) Math.sin(2.0 * Math.PI * FC * i
				/ SAMPLE_RATE);
		}
		float[][] low = new float[1][frames];
		float[][] high = new float[1][frames];
		Lr4Crossover crossover = new Lr4Crossover(1, SAMPLE_RATE, FC);
		crossover.split(input, low, high);

		double inputRms = rms(input[0], frames / 2, frames);
		double lowRms = rms(low[0], frames / 2, frames);
		double highRms = rms(high[0], frames / 2, frames);
		assertEquals(-6.0, db(lowRms / inputRms), 0.1);
		assertEquals(-6.0, db(highRms / inputRms), 0.1);
	}

	@Test
	void lowPlusHighKeepsFlatMagnitude() {
		double[] frequencies = {50.0, 125.0, 250.0, FC, 1_000.0, 4_000.0,
			12_000.0};
		for (double frequency : frequencies) {
			int frames = SAMPLE_RATE / 2;
			float[][] input = new float[1][frames];
			for (int i = 0; i < frames; i++) {
				input[0][i] = (float) Math.sin(2.0 * Math.PI * frequency * i
					/ SAMPLE_RATE);
			}
			float[][] low = new float[1][frames];
			float[][] high = new float[1][frames];
			new Lr4Crossover(1, SAMPLE_RATE, FC).split(input, low, high);

			double inputRms = rms(input[0], frames / 2, frames);
			double sumRms = 0.0;
			for (int i = frames / 2; i < frames; i++) {
				double sum = low[0][i] + high[0][i];
				sumRms += sum * sum;
			}
			sumRms = Math.sqrt(sumRms / (frames / 2));
			assertEquals(0.0, db(sumRms / inputRms), 0.2,
				"sum should be flat at " + frequency + " Hz");
		}
	}

	@Test
	void chunkedSplitMatchesWholeSignal() {
		int frames = 4_000;
		Random random = new Random(1234L);
		float[][] input = new float[2][frames];
		for (int channel = 0; channel < 2; channel++) {
			for (int i = 0; i < frames; i++) {
				input[channel][i] = (float) (random.nextGaussian() * 0.2);
			}
		}
		float[][] wholeLow = new float[2][frames];
		float[][] wholeHigh = new float[2][frames];
		new Lr4Crossover(2, SAMPLE_RATE, FC).split(input, wholeLow, wholeHigh);

		float[][] chunkLow = new float[2][frames];
		float[][] chunkHigh = new float[2][frames];
		Lr4Crossover crossover = new Lr4Crossover(2, SAMPLE_RATE, FC);
		int offset = 0;
		int[] chunks = {137, 512, 1_000, 333, 2_018};
		int chunkIndex = 0;
		while (offset < frames) {
			int count = Math.min(chunks[chunkIndex % chunks.length],
				frames - offset);
			float[][] in = new float[2][count];
			float[][] low = new float[2][count];
			float[][] high = new float[2][count];
			for (int channel = 0; channel < 2; channel++) {
				System.arraycopy(input[channel], offset, in[channel], 0, count);
			}
			crossover.split(in, count, low, high);
			for (int channel = 0; channel < 2; channel++) {
				System.arraycopy(low[channel], 0, chunkLow[channel], offset,
					count);
				System.arraycopy(high[channel], 0, chunkHigh[channel], offset,
					count);
			}
			offset += count;
			chunkIndex++;
		}

		for (int channel = 0; channel < 2; channel++) {
			for (int i = 0; i < frames; i++) {
				assertEquals(wholeLow[channel][i], chunkLow[channel][i], 1.0e-6);
				assertEquals(wholeHigh[channel][i], chunkHigh[channel][i],
					1.0e-6);
			}
		}
	}

	@Test
	void resetClearsState() {
		int frames = 512;
		float[][] input = new float[1][frames];
		input[0][0] = 1.0f;
		float[][] low = new float[1][frames];
		float[][] high = new float[1][frames];
		Lr4Crossover crossover = new Lr4Crossover(1, SAMPLE_RATE, FC);
		crossover.split(input, low, high);
		crossover.reset();
		float[][] againLow = new float[1][frames];
		float[][] againHigh = new float[1][frames];
		crossover.split(input, againLow, againHigh);
		for (int i = 0; i < frames; i++) {
			assertEquals(low[0][i], againLow[0][i], 1.0e-9);
			assertEquals(high[0][i], againHigh[0][i], 1.0e-9);
		}
	}

	@Test
	void reportsResponseForDiagnostics() {
		assertEquals(-6.0, Lr4Crossover.lowMagnitudeDb(FC, FC, SAMPLE_RATE),
			0.05);
		assertEquals(-6.0, Lr4Crossover.highMagnitudeDb(FC, FC, SAMPLE_RATE),
			0.05);
		assertTrue(Lr4Crossover.lowMagnitudeDb(FC, 50.0, SAMPLE_RATE)
			> Lr4Crossover.lowMagnitudeDb(FC, 4_000.0, SAMPLE_RATE));
	}

	private static double rms(float[] samples, int from, int to) {
		double sum = 0.0;
		for (int i = from; i < to; i++) {
			sum += samples[i] * samples[i];
		}
		return Math.sqrt(sum / (to - from));
	}

	private static double db(double ratio) {
		return 20.0 * Math.log10(Math.max(1.0e-12, ratio));
	}
}
