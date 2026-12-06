package com.example.cinema.client.media.audio.rir;

/**
 * Fixed integer delay used to keep the legacy reflection/wet paths aligned with
 * the streaming {@link PartitionedConvolver} direct path.
 *
 * <p>One instance is mono; the ring is sized so a full block can be written
 * before the delayed samples are read back. {@code process} returns an internal
 * scratch array valid until the next call.
 */
public final class OutputDelay {
	private final float[] ring;
	private final int mask;
	private final int delayFrames;
	private final float[] scratch;
	private int write;

	public OutputDelay(int delayFrames, int maxFrames) {
		if (delayFrames < 0) {
			throw new IllegalArgumentException("delay must not be negative");
		}
		if (maxFrames <= 0) {
			throw new IllegalArgumentException("max frames must be positive");
		}
		this.delayFrames = delayFrames;
		this.scratch = new float[maxFrames];
		int size = 1;
		while (size < delayFrames + 1) {
			size <<= 1;
		}
		this.ring = new float[size];
		this.mask = size - 1;
	}

	public int delayFrames() {
		return delayFrames;
	}

	public float[] process(float[] input, int frames) {
		if (input == null || input.length < frames) {
			throw new IllegalArgumentException("input buffer too short");
		}
		if (frames > scratch.length) {
			throw new IllegalArgumentException("block longer than max frames");
		}
		int start = write;
		for (int i = 0; i < frames; i++) {
			int index = (start + i) & mask;
			ring[index] = input[i];
			scratch[i] = ring[(start + i - delayFrames) & mask];
		}
		write = (start + frames) & mask;
		return scratch;
	}

	public void reset() {
		java.util.Arrays.fill(ring, 0.0f);
		write = 0;
	}
}
