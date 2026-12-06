package com.example.cinema.client.media.audio.rir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Minimal RIFF/WAVE reader for precomputed RIRs.
 *
 * <p>Supports IEEE float32 (format 3) and PCM 16/24/32-bit (format 1), which
 * covers the M0 PFFDTD output and the offline hybrid tools. Multi-channel files
 * become {@code float[channel][frame]}.
 */
public final class RirWavReader {
	private RirWavReader() {
	}

	public record Result(Path file, int sampleRate, int channels, int frames,
						 float[][] samples) {
		public double lengthSeconds() {
			return frames / (double) sampleRate;
		}
	}

	public static Result read(Path file) throws IOException {
		byte[] bytes = Files.readAllBytes(file);
		ByteBuffer buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
		if (bytes.length < 12 || !matches(bytes, 0, "RIFF")
			|| !matches(bytes, 8, "WAVE")) {
			throw new IOException("not a RIFF/WAVE file: " + file);
		}
		int format = -1;
		int channels = 0;
		int sampleRate = 0;
		int bits = 0;
		int dataOffset = -1;
		int dataSize = 0;
		int offset = 12;
		while (offset + 8 <= bytes.length) {
			String id = new String(bytes, offset, 4,
				java.nio.charset.StandardCharsets.US_ASCII);
			int size = buffer.getInt(offset + 4);
			int body = offset + 8;
			if (size < 0 || body + size > bytes.length) {
				break;
			}
			if (id.equals("fmt ")) {
				format = buffer.getShort(body) & 0xffff;
				channels = buffer.getShort(body + 2) & 0xffff;
				sampleRate = buffer.getInt(body + 4);
				bits = buffer.getShort(body + 14) & 0xffff;
			} else if (id.equals("data")) {
				dataOffset = body;
				dataSize = size;
			}
			offset = body + size + (size & 1);
		}
		if (format < 0 || channels <= 0 || sampleRate <= 0 || bits <= 0
			|| dataOffset < 0 || dataSize <= 0) {
			throw new IOException("missing fmt/data chunk: " + file);
		}
		int bytesPerSample = bits / 8;
		int blockAlign = channels * bytesPerSample;
		if (bytesPerSample <= 0 || blockAlign <= 0) {
			throw new IOException("invalid sample size: " + file);
		}
		int frames = dataSize / blockAlign;
		float[][] samples = new float[channels][frames];
		for (int frame = 0; frame < frames; frame++) {
			int base = dataOffset + frame * blockAlign;
			for (int channel = 0; channel < channels; channel++) {
				int index = base + channel * bytesPerSample;
				samples[channel][frame] = readSample(buffer, index, format,
					bits);
			}
		}
		return new Result(file, sampleRate, channels, frames, samples);
	}

	private static float readSample(ByteBuffer buffer, int index, int format,
									int bits) throws IOException {
		if (format == 3) {
			if (bits != 32) {
				throw new IOException("only float32 is supported");
			}
			return buffer.getFloat(index);
		}
		if (format != 1) {
			throw new IOException("unsupported WAVE format " + format);
		}
		return switch (bits) {
			case 16 -> buffer.getShort(index) / 32768.0f;
			case 24 -> {
				int value = (buffer.get(index) & 0xff)
					| ((buffer.get(index + 1) & 0xff) << 8)
					| (buffer.get(index + 2) << 16);
				yield value / 8388608.0f;
			}
			case 32 -> buffer.getInt(index) / 2147483648.0f;
			default -> throw new IOException("unsupported PCM bits " + bits);
		};
	}

	private static boolean matches(byte[] bytes, int offset, String text) {
		if (offset + text.length() > bytes.length) {
			return false;
		}
		for (int i = 0; i < text.length(); i++) {
			if (bytes[offset + i] != text.charAt(i)) {
				return false;
			}
		}
		return true;
	}
}
