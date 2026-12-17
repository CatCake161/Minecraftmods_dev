package com.example.cinema.client.media;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Runs a single teardown task on a daemon worker. Callers only start the
 * teardown and can hand {@link #completion()} to the next owner of shared
 * resources (audio engine, texture, ...) as a non-blocking prerequisite.
 */
final class AsyncTeardown {
	enum State {
		ACTIVE, STOPPING, STOPPED
	}

	private final String threadName;
	private final AtomicReference<State> state =
		new AtomicReference<>(State.ACTIVE);
	private final CompletableFuture<Void> completion = new CompletableFuture<>();
	private volatile Throwable failure;

	AsyncTeardown(String threadName) {
		this.threadName = Objects.requireNonNull(threadName, "threadName");
	}

	/** Starts the teardown once; later calls are ignored. Never blocks. */
	boolean start(Runnable task) {
		Objects.requireNonNull(task, "task");
		if (!state.compareAndSet(State.ACTIVE, State.STOPPING)) {
			return false;
		}
		Thread worker = new Thread(() -> {
			try {
				task.run();
			} catch (Throwable t) {
				failure = t;
			} finally {
				state.set(State.STOPPED);
				completion.complete(null);
			}
		}, threadName);
		worker.setDaemon(true);
		try {
			worker.start();
		} catch (Throwable t) {
			failure = t;
			state.set(State.STOPPED);
			completion.complete(null);
			throw t;
		}
		return true;
	}

	State state() {
		return state.get();
	}

	boolean isActive() {
		return state.get() == State.ACTIVE;
	}

	boolean isStopping() {
		return state.get() == State.STOPPING;
	}

	boolean isStopped() {
		return state.get() == State.STOPPED;
	}

	CompletableFuture<Void> completion() {
		return completion;
	}

	Throwable failure() {
		return failure;
	}
}
