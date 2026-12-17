package com.example.cinema.client.media.audio.ir;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** OpenAL-free checks of the hand-written mono 16-bit WAV writer. */
class IrWavWriterTest {
	private static int intAt(byte[] bytes, int offset) {
		return ByteBuffer.wrap(bytes, offset, 4)
			.order(ByteOrder.LITTLE_ENDIAN).getInt();
	}

	private static short shortAt(byte[] bytes, int offset) {
		return ByteBuffer.wrap(bytes, offset, 2)
			.order(ByteOrder.LITTLE_ENDIAN).getShort();
	}

	private static int int24At(byte[] bytes, int offset) {
		return (bytes[offset] & 0xff)
			| ((bytes[offset + 1] & 0xff) << 8)
			| (bytes[offset + 2] << 16);
	}

	@Test
	void writesCanonicalMono48kPcmHeader() {
		float[] mono = {0.0f, 0.5f, -0.5f};
		byte[] wav = IrWavWriter.toBytes(mono, 48_000);

		assertEquals(IrWavWriter.HEADER_BYTES + mono.length * 2, wav.length);
		assertEquals("RIFF", new String(wav, 0, 4));
		assertEquals(wav.length - 8, intAt(wav, 4), "RIFF size excludes the tag");
		assertEquals("WAVE", new String(wav, 8, 4));
		assertEquals("fmt ", new String(wav, 12, 4));
		assertEquals(16, intAt(wav, 16), "PCM fmt chunk size");
		assertEquals(1, shortAt(wav, 20), "PCM format");
		assertEquals(1, shortAt(wav, 22), "mono");
		assertEquals(48_000, intAt(wav, 24));
		assertEquals(96_000, intAt(wav, 28), "byte rate = rate * 2");
		assertEquals(2, shortAt(wav, 32), "block align");
		assertEquals(16, shortAt(wav, 34), "bits per sample");
		assertEquals("data", new String(wav, 36, 4));
		assertEquals(mono.length * 2, intAt(wav, 40));
	}

	@Test
	void encodesSamplesLittleEndianAndClamps() {
		float[] mono = {0.0f, 0.5f, -0.5f, 2.0f, -2.0f, Float.NaN};
		byte[] wav = IrWavWriter.toBytes(mono, 48_000);
		assertEquals(0, shortAt(wav, 44));
		assertEquals(16_384, shortAt(wav, 46));
		assertEquals(-16_383, shortAt(wav, 48),
			"rounds half toward +infinity like Math.round");
		assertEquals(32_767, shortAt(wav, 50), "above unity clamps");
		assertEquals(-32_767, shortAt(wav, 52), "below unity clamps");
		assertEquals(0, shortAt(wav, 54), "NaN becomes silence");
	}

	@Test
	void writesFileAndCreatesFolder(@TempDir Path temp) throws Exception {
		Path file = temp.resolve("nested").resolve("ir-test.wav");
		float[] mono = new float[480];
		IrWavWriter.write(file, mono, 48_000);

		assertTrue(Files.isRegularFile(file));
		assertEquals(IrWavWriter.HEADER_BYTES + mono.length * 2,
			Files.size(file));
	}

	@Test
	void writesInterleavedMultichannelWav() {
		float[][] samples = {
			{0.0f, 0.5f},
			{-0.5f, 1.0f},
		};
		byte[] wav = IrWavWriter.toBytes(samples, 48_000);
		assertEquals(IrWavWriter.HEADER_BYTES + 2 * 2 * 2, wav.length);
		assertEquals(2, shortAt(wav, 22), "two channels");
		assertEquals(48_000, intAt(wav, 24));
		assertEquals(192_000, intAt(wav, 28), "byte rate = rate * 2ch * 2B");
		assertEquals(4, shortAt(wav, 32), "block align = 2ch * 2B");
		assertEquals(8, intAt(wav, 40), "data bytes = frames * channels * 2");
		assertEquals(0, shortAt(wav, 44), "frame 0 / channel 0");
		assertEquals(-16_383, shortAt(wav, 46), "frame 0 / channel 1");
		assertEquals(16_384, shortAt(wav, 48), "frame 1 / channel 0");
		assertEquals(32_767, shortAt(wav, 50), "frame 1 / channel 1");
	}

	@Test
	void writes24BitPcmWithCorrectHeaderAndQuantization() {
		float[] mono = {0.0f, 0.5f, -0.5f, 2.0f};
		byte[] wav = IrWavWriter.toBytes24(mono, 48_000);
		assertEquals(IrWavWriter.HEADER_BYTES + 4 * 3, wav.length);
		assertEquals(24, shortAt(wav, 34), "24 bits per sample");
		assertEquals(48_000, intAt(wav, 24));
		assertEquals(144_000, intAt(wav, 28), "byte rate = rate * 3B");
		assertEquals(3, shortAt(wav, 32), "block align = 3B mono");
		assertEquals(12, intAt(wav, 40), "data bytes = frames * 3");
		assertEquals(0, int24At(wav, 44));
		assertEquals(4_194_304, int24At(wav, 47), "0.5 * 8388607");
		assertEquals(-4_194_303, int24At(wav, 50), "negative half scale");
		assertEquals(8_388_607, int24At(wav, 53), "above unity clamps");
	}

	@Test
	void sanitizesNonFinite24BitSamples() {
		float[] mono = {Float.NaN, Float.POSITIVE_INFINITY,
			Float.NEGATIVE_INFINITY, 2.0f, -2.0f};
		byte[] wav = IrWavWriter.toBytes24(mono, 48_000);
		assertEquals(0, int24At(wav, 44), "NaN becomes silence");
		assertEquals(0, int24At(wav, 47), "+Inf becomes silence");
		assertEquals(0, int24At(wav, 50), "-Inf becomes silence");
		assertEquals(8_388_607, int24At(wav, 53), "positive clamp");
		assertEquals(-8_388_607, int24At(wav, 56), "negative clamp");
	}

	@Test
	void rejectsHeaderAndDataSizeOverflows() {
		assertThrows(IllegalArgumentException.class,
			() -> IrWavWriter.checkedDataBytes(65_536, 16, 1, 48_000));
		assertThrows(IllegalArgumentException.class,
			() -> IrWavWriter.checkedDataBytes(40_000, 16, 0, 48_000));
		assertThrows(IllegalArgumentException.class,
			() -> IrWavWriter.checkedDataBytes(1, 16, 1,
				Integer.MAX_VALUE));
		assertThrows(IllegalArgumentException.class,
			() -> IrWavWriter.checkedDataBytes(2, 24, Integer.MAX_VALUE,
				48_000));
		assertThrows(IllegalArgumentException.class,
			() -> IrWavWriter.checkedDataBytes(1, 16, -1, 48_000));
		assertThrows(IllegalArgumentException.class,
			() -> IrWavWriter.toBytes(new float[]{0.0f},
				Integer.MAX_VALUE));
		assertEquals(60,
			IrWavWriter.checkedDataBytes(2, 24, 10, 48_000));
	}
}
