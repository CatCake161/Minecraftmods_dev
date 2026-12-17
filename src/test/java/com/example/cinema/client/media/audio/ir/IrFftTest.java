package com.example.cinema.client.media.audio.ir;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** OpenAL-free boundary checks for the offline measurement FFT. */
class IrFftTest {
	@Test
	void nextPowerOfTwoHandlesSupportedRangeAndRejectsOverflow() {
		assertEquals(1, IrFft.nextPowerOfTwo(0));
		assertEquals(1, IrFft.nextPowerOfTwo(1));
		assertEquals(2, IrFft.nextPowerOfTwo(2));
		assertEquals(4, IrFft.nextPowerOfTwo(3));
		assertEquals(1024, IrFft.nextPowerOfTwo(1_024));
		assertEquals(1 << 30, IrFft.nextPowerOfTwo(1 << 30));
		assertThrows(IllegalArgumentException.class,
			() -> IrFft.nextPowerOfTwo((1 << 30) + 1));
		assertThrows(IllegalArgumentException.class,
			() -> IrFft.nextPowerOfTwo(Integer.MAX_VALUE));
	}

	@Test
	void transformRejectsEmptyNonPowerOfTwoAndMismatchedInputs() {
		assertThrows(IllegalArgumentException.class,
			() -> IrFft.transform(new double[0], new double[0], false));
		assertThrows(IllegalArgumentException.class,
			() -> IrFft.transform(new double[3], new double[3], false));
		assertThrows(IllegalArgumentException.class,
			() -> IrFft.transform(new double[4], new double[2], false));
	}
}
