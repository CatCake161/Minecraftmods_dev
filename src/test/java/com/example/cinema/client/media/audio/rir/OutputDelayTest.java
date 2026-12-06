package com.example.cinema.client.media.audio.rir;

import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

class OutputDelayTest {
	@Test
	void delaysAcrossCallsAndWrap() {
		OutputDelay delay = new OutputDelay(3, 8);
		assertArrayEquals(new float[]{0.0f, 0.0f, 0.0f, 1.0f, 2.0f},
			Arrays.copyOf(delay.process(new float[]{1.0f, 2.0f, 3.0f, 4.0f,
				5.0f}, 5), 5));
		assertArrayEquals(new float[]{3.0f, 4.0f, 5.0f},
			Arrays.copyOf(delay.process(new float[]{6.0f, 7.0f, 8.0f}, 3), 3));
	}

	@Test
	void zeroDelayPassesThrough() {
		OutputDelay delay = new OutputDelay(0, 8);
		assertArrayEquals(new float[]{1.0f, 2.0f},
			Arrays.copyOf(delay.process(new float[]{1.0f, 2.0f}, 2), 2));
	}

	@Test
	void resetClearsHistory() {
		OutputDelay delay = new OutputDelay(2, 8);
		delay.process(new float[]{1.0f, 2.0f, 3.0f}, 3);
		delay.reset();
		assertArrayEquals(new float[]{0.0f, 0.0f},
			Arrays.copyOf(delay.process(new float[]{9.0f, 9.0f}, 2), 2));
		assertEquals(2, delay.delayFrames());
	}
}
