package com.example.cinema.client.media.audio.rir;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RirWavReaderTest {
	@Test
	void readsFloat32Stereo() throws IOException {
		Path file = writeFloat32(2, 48_000, new float[][]{
			{0.0f, 0.25f, -0.5f, 1.0f},
			{0.1f, 0.2f, 0.3f, 0.4f}});
		try {
			RirWavReader.Result result = RirWavReader.read(file);
			assertEquals(48_000, result.sampleRate());
			assertEquals(2, result.channels());
			assertEquals(4, result.frames());
			assertEquals(0.25f, result.samples()[0][1], 1.0e-7);
			assertEquals(-0.5f, result.samples()[0][2], 1.0e-7);
			assertEquals(0.4f, result.samples()[1][3], 1.0e-7);
			assertEquals(4.0 / 48_000.0, result.lengthSeconds(), 1.0e-12);
		} finally {
			Files.deleteIfExists(file);
		}
	}

	@Test
	void rejectsNonWaveData() throws IOException {
		Path file = Files.createTempFile("rir", ".wav");
		try {
			Files.write(file, new byte[]{1, 2, 3, 4});
			assertThrows(IOException.class, () -> RirWavReader.read(file));
		} finally {
			Files.deleteIfExists(file);
		}
	}

	private static Path writeFloat32(int channels, int sampleRate,
									 float[][] samples) throws IOException {
		int frames = samples[0].length;
		int dataBytes = frames * channels * 4;
		ByteBuffer buffer = ByteBuffer.allocate(44 + dataBytes)
			.order(ByteOrder.LITTLE_ENDIAN);
		buffer.put("RIFF".getBytes(StandardCharsets.US_ASCII));
		buffer.putInt(36 + dataBytes);
		buffer.put("WAVE".getBytes(StandardCharsets.US_ASCII));
		buffer.put("fmt ".getBytes(StandardCharsets.US_ASCII));
		buffer.putInt(16);
		buffer.putShort((short) 3);
		buffer.putShort((short) channels);
		buffer.putInt(sampleRate);
		buffer.putInt(sampleRate * channels * 4);
		buffer.putShort((short) (channels * 4));
		buffer.putShort((short) 32);
		buffer.put("data".getBytes(StandardCharsets.US_ASCII));
		buffer.putInt(dataBytes);
		for (int frame = 0; frame < frames; frame++) {
			for (int channel = 0; channel < channels; channel++) {
				buffer.putFloat(samples[channel][frame]);
			}
		}
		Path file = Files.createTempFile("rir", ".wav");
		Files.write(file, buffer.array());
		return file;
	}
}
