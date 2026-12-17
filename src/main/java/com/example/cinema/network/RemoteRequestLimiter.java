package com.example.cinema.network;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.LongSupplier;

/**
 * Per-player token bucket shared by remote pairing and remote scan requests.
 * Limiting the cheap request path keeps a client from forcing repeated chunk
 * scans while still allowing normal UI bursts.
 */
public final class RemoteRequestLimiter {
	static final int DEFAULT_CAPACITY = 4;
	static final long DEFAULT_REFILL_NANOS = 250_000_000L;
	static final RemoteRequestLimiter INSTANCE =
		new RemoteRequestLimiter(DEFAULT_CAPACITY, DEFAULT_REFILL_NANOS, System::nanoTime);

	private final int capacity;
	private final long refillNanos;
	private final LongSupplier clock;
	private final Map<UUID, Bucket> buckets = new HashMap<>();

	RemoteRequestLimiter(int capacity, long refillNanos, LongSupplier clock) {
		if (capacity <= 0) {
			throw new IllegalArgumentException("capacity must be positive");
		}
		if (refillNanos <= 0L) {
			throw new IllegalArgumentException("refillNanos must be positive");
		}
		this.capacity = capacity;
		this.refillNanos = refillNanos;
		this.clock = Objects.requireNonNull(clock, "clock");
	}

	boolean allow(UUID player) {
		if (player == null) {
			return false;
		}
		long now = clock.getAsLong();
		synchronized (this) {
			Bucket bucket = buckets.computeIfAbsent(player,
				id -> new Bucket(capacity, now));
			long elapsed = now - bucket.lastRefillNanos;
			if (elapsed < 0L) {
				bucket.lastRefillNanos = now;
			} else if (elapsed > 0L) {
				bucket.tokens = Math.min(capacity,
					bucket.tokens + (double) elapsed / (double) refillNanos);
				bucket.lastRefillNanos = now;
			}
			if (bucket.tokens < 1.0) {
				return false;
			}
			bucket.tokens -= 1.0;
			return true;
		}
	}

	/** Forgets a disconnected player's token bucket. */
	public static void clearPlayer(UUID player) {
		INSTANCE.clear(player);
	}

	void clear(UUID player) {
		if (player == null) {
			return;
		}
		synchronized (this) {
			buckets.remove(player);
		}
	}

	private static final class Bucket {
		private double tokens;
		private long lastRefillNanos;

		private Bucket(int capacity, long nowNanos) {
			this.tokens = capacity;
			this.lastRefillNanos = nowNanos;
		}
	}
}
