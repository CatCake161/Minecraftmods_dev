package com.example.cinema.client.media.video;

import java.nio.ByteBuffer;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Bounded LRU cache of direct RGBA frame buffers.
 *
 * <p>Callers borrow a {@link Lease} and release it once after the frame has
 * been consumed. The cache only keeps idle buffers, bounded by both a total
 * byte budget and a buffer count. Idle buffers are evicted in release order
 * (least recently released first) when a limit is exceeded. Active leases are
 * reference counted so a buffer cannot be recycled while another lease still
 * owns it.
 */
public final class FrameBufferPool {
	static final long DEFAULT_MAX_CACHED_BYTES = 96L * 1024L * 1024L;
	static final int DEFAULT_MAX_CACHED_BUFFERS = 8;
	private static final FrameBufferPool DEFAULT = new FrameBufferPool(
		DEFAULT_MAX_CACHED_BYTES, DEFAULT_MAX_CACHED_BUFFERS);

	private final long maxCachedBytes;
	private final int maxCachedBuffers;
	private final Set<Entry> free = new LinkedHashSet<>();
	private long cachedBytes;

	FrameBufferPool(long maxCachedBytes, int maxCachedBuffers) {
		if (maxCachedBytes < 0L) {
			throw new IllegalArgumentException("maxCachedBytes must not be negative");
		}
		if (maxCachedBuffers < 0) {
			throw new IllegalArgumentException("maxCachedBuffers must not be negative");
		}
		this.maxCachedBytes = maxCachedBytes;
		this.maxCachedBuffers = maxCachedBuffers;
	}

	static Lease acquire(int bytes) {
		return DEFAULT.acquireBuffer(bytes);
	}

	public static void trim() {
		DEFAULT.trimCache();
	}

	Lease acquireBuffer(int bytes) {
		if (bytes < 0) {
			throw new IllegalArgumentException("bytes must not be negative");
		}
		Entry selected = null;
		synchronized (this) {
			for (Entry candidate : free) {
				if (candidate.capacity < bytes) {
					continue;
				}
				if (selected == null || candidate.capacity < selected.capacity) {
					selected = candidate;
				}
			}
			if (selected != null) {
				free.remove(selected);
				cachedBytes -= selected.capacity;
				selected.references = 1;
			}
		}
		if (selected == null) {
			selected = new Entry(ByteBuffer.allocateDirect(bytes));
			selected.references = 1;
		}
		ByteBuffer buffer = selected.buffer;
		buffer.clear();
		buffer.limit(bytes);
		return new Lease(this, selected);
	}

	void trimCache() {
		synchronized (this) {
			free.clear();
			cachedBytes = 0L;
		}
	}

	synchronized long cachedBytes() {
		return cachedBytes;
	}

	synchronized int cachedBuffers() {
		return free.size();
	}

	private synchronized void releaseEntry(Entry entry) {
		entry.references--;
		if (entry.references > 0) {
			return;
		}
		if (entry.references < 0) {
			throw new IllegalStateException("frame buffer released too many times");
		}
		entry.buffer.clear();
		if (maxCachedBuffers == 0 || maxCachedBytes == 0L
			|| entry.capacity > maxCachedBytes) {
			return;
		}
		free.add(entry);
		cachedBytes += entry.capacity;
		Iterator<Entry> iterator = free.iterator();
		while (iterator.hasNext()
			&& (cachedBytes > maxCachedBytes || free.size() > maxCachedBuffers)) {
			Entry evicted = iterator.next();
			iterator.remove();
			cachedBytes -= evicted.capacity;
		}
	}

	static final class Lease implements AutoCloseable {
		private final FrameBufferPool pool;
		private final Entry entry;
		private final AtomicBoolean released = new AtomicBoolean();

		private Lease(FrameBufferPool pool, Entry entry) {
			this.pool = pool;
			this.entry = entry;
		}

		ByteBuffer buffer() {
			if (released.get()) {
				throw new IllegalStateException("frame buffer lease already released");
			}
			return entry.buffer;
		}

		Lease retain() {
			if (released.get()) {
				throw new IllegalStateException("frame buffer lease already released");
			}
			synchronized (pool) {
				if (released.get()) {
					throw new IllegalStateException(
						"frame buffer lease already released");
				}
				entry.references++;
			}
			return new Lease(pool, entry);
		}

		void release() {
			if (released.compareAndSet(false, true)) {
				pool.releaseEntry(entry);
			}
		}

		@Override
		public void close() {
			release();
		}
	}

	private static final class Entry {
		private final ByteBuffer buffer;
		private final long capacity;
		private int references;

		private Entry(ByteBuffer buffer) {
			this.buffer = buffer;
			this.capacity = buffer.capacity();
		}
	}
}
