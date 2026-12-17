package com.example.cinema.client.media.audio.ir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Hand-written PCM WAV writer for measured and exported impulse responses.
 *
 * <p>Both 16-bit and 24-bit variants use the same canonical RIFF/WAVE header;
 * multichannel samples are interleaved frame-major. No third-party audio
 * library is involved. Float input is clamped to -1..1 before quantization.
 * The 24-bit path is the default for {@code /cinema_ir}, because a 16-bit IR
 * loses too much low-level reflection/tail detail.
 */
public final class IrWavWriter {
	public static final int HEADER_BYTES = 44;
	public static final int BITS_16 = 16;
	public static final int BITS_24 = 24;
	private static final int PCM_FORMAT = 1;
	private static final int MAX_16 = 32767;
	private static final int MAX_24 = 8388607;
	private static final int MIN_24 = -8388608;

	private IrWavWriter() {
	}

	/** Encodes {@code mono} as a complete mono/16-bit WAV file in memory. */
	public static byte[] toBytes(float[] mono, int sampleRate) {
		if (mono == null) {
			throw new IllegalArgumentException("mono samples are required");
		}
		return toBytes(new float[][]{mono}, sampleRate);
	}

	/**
	 * Encodes one channel per row as a 16-bit WAV. Rows are interleaved
	 * frame-major; shorter rows are zero-padded to the longest one.
	 */
	public static byte[] toBytes(float[][] samples, int sampleRate) {
		return encode(samples, sampleRate, BITS_16);
	}

	/** Encodes {@code mono} as a complete mono/24-bit WAV file in memory. */
	public static byte[] toBytes24(float[] mono, int sampleRate) {
		if (mono == null) {
			throw new IllegalArgumentException("mono samples are required");
		}
		return toBytes24(new float[][]{mono}, sampleRate);
	}

	/** Encodes one channel per row as a 24-bit WAV. */
	public static byte[] toBytes24(float[][] samples, int sampleRate) {
		return encode(samples, sampleRate, BITS_24);
	}

	/** Writes {@code mono} to {@code file} as 16-bit PCM. */
	public static Path write(Path file, float[] mono, int sampleRate)
		throws IOException {
		return write(file, new float[][]{mono}, sampleRate);
	}

	/** Writes an interleaved multichannel 16-bit WAV. */
	public static Path write(Path file, float[][] samples, int sampleRate)
		throws IOException {
		return writeEncoded(file, toBytes(samples, sampleRate));
	}

	/** Writes {@code mono} to {@code file} as 24-bit PCM. */
	public static Path write24(Path file, float[] mono, int sampleRate)
		throws IOException {
		return write24(file, new float[][]{mono}, sampleRate);
	}

	/** Writes an interleaved multichannel 24-bit WAV. */
	public static Path write24(Path file, float[][] samples, int sampleRate)
		throws IOException {
		return writeEncoded(file, toBytes24(samples, sampleRate));
	}

	private static Path writeEncoded(Path file, byte[] bytes)
		throws IOException {
		Path parent = file.toAbsolutePath().getParent();
		if (parent != null) {
			Files.createDirectories(parent);
		}
		Files.write(file, bytes);
		return file;
	}

	/**
	 * Validates the WAV format fields and returns the interleaved data size.
	 * The 16-bit channel/block-align fields and 32-bit byte-rate/data-size
	 * fields must not overflow, and the returned byte array must fit a Java
	 * array.
	 */
	static int checkedDataBytes(int channels, int bits, int frames,
								int sampleRate) {
		if (channels <= 0 || channels > 0xffff) {
			throw new IllegalArgumentException(
				"WAV channel count exceeds the 16-bit header field");
		}
		if (bits != BITS_16 && bits != BITS_24) {
			throw new IllegalArgumentException("unsupported PCM bits: " + bits);
		}
		if (sampleRate <= 0) {
			throw new IllegalArgumentException("sample rate must be positive");
		}
		if (frames < 0) {
			throw new IllegalArgumentException("frame count must be non-negative");
		}
		long blockAlign = (long) channels * (bits / 8);
		if (blockAlign > 0xffffL) {
			throw new IllegalArgumentException(
				"WAV block alignment exceeds the 16-bit header field");
		}
		long byteRate = (long) sampleRate * blockAlign;
		if (byteRate > Integer.MAX_VALUE) {
			throw new IllegalArgumentException(
				"WAV byte rate exceeds the 32-bit header field");
		}
		long dataBytes = (long) frames * blockAlign;
		if (dataBytes > Integer.MAX_VALUE - HEADER_BYTES) {
			throw new IllegalArgumentException(
				"WAV data exceeds the maximum in-memory array size");
		}
		return (int) dataBytes;
	}

	private static byte[] encode(float[][] samples, int sampleRate,
								 int bits) {
		if (samples == null || samples.length == 0) {
			throw new IllegalArgumentException("at least one channel is required");
		}
		if (sampleRate <= 0) {
			throw new IllegalArgumentException("sample rate must be positive");
		}
		if (bits != BITS_16 && bits != BITS_24) {
			throw new IllegalArgumentException("unsupported PCM bits: " + bits);
		}
		int channels = samples.length;
		int frames = 0;
		for (float[] channel : samples) {
			if (channel == null) {
				throw new IllegalArgumentException("channel samples are required");
			}
			frames = Math.max(frames, channel.length);
		}
		int bytesPerSample = bits / 8;
		int blockAlign = channels * bytesPerSample;
		int dataBytes = checkedDataBytes(channels, bits, frames, sampleRate);
		ByteBuffer buffer = ByteBuffer.allocate(HEADER_BYTES + dataBytes)
			.order(ByteOrder.LITTLE_ENDIAN);
		buffer.put((byte) 'R').put((byte) 'I').put((byte) 'F').put((byte) 'F');
		buffer.putInt(36 + dataBytes);
		buffer.put((byte) 'W').put((byte) 'A').put((byte) 'V').put((byte) 'E');
		buffer.put((byte) 'f').put((byte) 'm').put((byte) 't').put((byte) ' ');
		buffer.putInt(16);
		buffer.putShort((short) PCM_FORMAT);
		buffer.putShort((short) channels);
		buffer.putInt(sampleRate);
		buffer.putInt(sampleRate * blockAlign);
		buffer.putShort((short) blockAlign);
		buffer.putShort((short) bits);
		buffer.put((byte) 'd').put((byte) 'a').put((byte) 't').put((byte) 'a');
		buffer.putInt(dataBytes);
		for (int frame = 0; frame < frames; frame++) {
			for (float[] channel : samples) {
				float sample = frame < channel.length ? channel[frame] : 0.0f;
				float value = Float.isFinite(sample) ? sample : 0.0f;
				value = Math.max(-1.0f, Math.min(1.0f, value));
				if (bits == BITS_16) {
					buffer.putShort((short) Math.round(value * MAX_16));
				} else {
					int quantized = Math.round(value * MAX_24);
					quantized = Math.max(MIN_24, Math.min(MAX_24, quantized));
					buffer.put((byte) (quantized & 0xff));
					buffer.put((byte) ((quantized >> 8) & 0xff));
					buffer.put((byte) ((quantized >> 16) & 0xff));
				}
			}
		}
		return buffer.array();
	}
}
