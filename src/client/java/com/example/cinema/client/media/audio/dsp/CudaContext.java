package com.example.cinema.client.media.audio.dsp;

import com.example.cinema.CinemaLog;
import com.sun.jna.FunctionMapper;
import com.sun.jna.Library;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.ptr.LongByReference;
import com.sun.jna.ptr.PointerByReference;

import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Process-wide CUDA driver context shared by every {@link CudaFirBackend}.
 *
 * <p>Creating a context, loading the module and JIT-ing the PTX costs ~50-60 ms
 * on the client thread. Doing that for every receiver open/close produces
 * visible frame-time spikes. This holder creates the context once (optionally
 * on a background prewarm thread) and serializes GPU work with a lock. Each
 * backend still owns its own device buffers.
 *
 * <p>The context is intentionally not destroyed when an engine closes; the
 * driver releases it at process exit. This keeps play/stop cheap.
 */
final class CudaContext {
	private static final String PTX_RESOURCE = "/assets/cinema/audio/fir_conv.ptx";
	private static final String RT_PTX_RESOURCE = "/assets/cinema/audio/rt_trace.ptx";
	private static final String SPECULAR_PTX_RESOURCE =
		"/assets/cinema/audio/rt_specular.ptx";
	private static final String ARD_PTX_RESOURCE =
		"/assets/cinema/audio/ard_step.ptx";
	private static final Object INIT_LOCK = new Object();
	private static final ReentrantLock GPU_LOCK = new ReentrantLock();

	/**
	 * Published once by {@link #ensureInitialized()} and then read lock-free by
	 * every CUDA caller, so the fields are volatile instead of relying on the
	 * GPU lock for visibility.
	 */
	private static volatile CudaDriver driver;
	private static volatile PointerByReference context;
	private static volatile Pointer function;
	private static boolean initialized;
	private static volatile boolean available;
	private static volatile Pointer rtFunction;
	private static boolean rtInitialized;
	private static volatile boolean rtAvailable;
	private static volatile Pointer specularFunction;
	private static boolean specularInitialized;
	private static volatile boolean specularAvailable;
	private static volatile Pointer ardFunction;
	private static boolean ardInitialized;
	private static volatile boolean ardAvailable;

	/** CUDA Driver API used by this backend. */
	interface CudaDriver extends Library {
		int cuInit(int flags);

		int cuDeviceGetCount(IntByReference count);

		int cuDeviceGet(IntByReference device, int ordinal);

		int cuDeviceGetName(Pointer name, int len, int device);

		int cuDeviceGetAttribute(IntByReference value, int attribute,
								 int device);

		int cuCtxCreateV2(PointerByReference context, int flags, int device);

		int cuCtxDestroyV2(Pointer context);

		int cuCtxSetCurrent(Pointer context);

		int cuCtxSynchronize();

		int cuMemAllocV2(LongByReference devicePtr, long bytes);

		int cuMemFreeV2(long devicePtr);

		int cuMemcpyHtoDV2(long dstDevice, Pointer srcHost, long bytes);

		int cuMemcpyDtoHV2(Pointer dstHost, long srcDevice, long bytes);

		int cuModuleLoadData(PointerByReference module, Pointer image);

		int cuModuleUnload(Pointer module);

		int cuModuleGetFunction(PointerByReference function, Pointer module,
								String name);

		int cuLaunchKernel(Pointer function,
						   int gridX, int gridY, int gridZ,
						   int blockX, int blockY, int blockZ,
						   int sharedMemBytes, Pointer stream,
						   Pointer kernelParams, Pointer extra);

		int cuFuncSetAttribute(Pointer function, int attribute, int value);

		int cuGetErrorString(int error, PointerByReference message);
	}

	private CudaContext() {
	}

	/** Creates the shared context/module once. Safe to call from any thread. */
	static boolean ensureInitialized() {
		return ensureInitialized(CudaContext::loadDriver);
	}

	/** Package-private driver-loader seam for pure lifecycle tests. */
	static boolean ensureInitialized(Supplier<CudaDriver> loader) {
		synchronized (INIT_LOCK) {
			if (initialized) {
				return available;
			}
			long started = System.nanoTime();
			CudaDriver loaded = null;
			PointerByReference created = null;
			try {
				loaded = loader.get();
				driver = loaded;
				check(loaded.cuInit(0), "cuInit");
				IntByReference count = new IntByReference();
				check(loaded.cuDeviceGetCount(count), "cuDeviceGetCount");
				if (count.getValue() <= 0) {
					throw new IllegalStateException("no CUDA devices");
				}
				IntByReference device = new IntByReference();
				check(loaded.cuDeviceGet(device, 0), "cuDeviceGet");

				created = new PointerByReference();
				check(loaded.cuCtxCreateV2(created, 0, device.getValue()),
					"cuCtxCreate");
				Memory ptx = loadPtx(PTX_RESOURCE);
				PointerByReference module = new PointerByReference();
				check(loaded.cuModuleLoadData(module, ptx), "cuModuleLoadData");
				PointerByReference fn = new PointerByReference();
				check(loaded.cuModuleGetFunction(fn, module.getValue(), "fir_conv"),
					"cuModuleGetFunction");

				Memory deviceName = new Memory(256);
				loaded.cuDeviceGetName(deviceName, 256, device.getValue());
				CinemaLog.info(CinemaLog.AUDIO,
					"CUDA context ready: {} ({} ms)",
					deviceName.getString(0), String.format(Locale.ROOT, "%.0f",
						(System.nanoTime() - started) / 1.0e6));
				context = created;
				function = fn.getValue();
				available = true;
				initialized = true;
				try {
					loaded.cuCtxSetCurrent(null);
				} catch (Throwable ignored) {
					// The context stays usable; entry points set it explicitly.
				}
			} catch (Throwable t) {
				available = false;
				initialized = false;
				CinemaLog.warn(CinemaLog.AUDIO,
					"CUDA context unavailable: {}", t.toString());
				destroyContextQuietly(loaded, created == null
					? null : created.getValue());
				context = null;
				function = null;
				driver = null;
			}
			return available;
		}
	}

	static boolean available() {
		return available;
	}

	/** Loads the ray-tracing module into the shared context (once). */
	static boolean ensureRtInitialized() {
		synchronized (INIT_LOCK) {
			if (!ensureInitialized()) {
				return false;
			}
			if (rtInitialized) {
				return rtAvailable;
			}
			// Module loading touches the shared primary context. Hold GPU_LOCK
			// so it cannot overlap a FIR batch or trajectory pass running on
			// another thread (CUDA driver calls on one context are serialized
			// here, and cuModuleLoadData may relocate the context).
			GPU_LOCK.lock();
			try {
				driver.cuCtxSetCurrent(context.getValue());
				rtFunction = loadFunction(RT_PTX_RESOURCE, "rt_trace",
					"cuModuleLoadData(rt)", "cuModuleGetFunction(rt)");
				rtAvailable = true;
				rtInitialized = true;
				CinemaLog.info(CinemaLog.AUDIO, "CUDA ray tracer ready");
			} catch (Throwable t) {
				rtFunction = null;
				rtAvailable = false;
				CinemaLog.warn(CinemaLog.AUDIO,
					"CUDA ray tracer unavailable: {}", t.toString());
			} finally {
				try {
					if (driver != null) {
						driver.cuCtxSetCurrent(null);
					}
				} finally {
					GPU_LOCK.unlock();
				}
			}
			return rtAvailable;
		}
	}

	static Pointer rtFunction() {
		return rtFunction;
	}

	/** Loads the specular image-source module into the shared context (once). */
	static boolean ensureSpecularInitialized() {
		synchronized (INIT_LOCK) {
			if (!ensureInitialized()) {
				return false;
			}
			if (specularInitialized) {
				return specularAvailable;
			}
			GPU_LOCK.lock();
			try {
				driver.cuCtxSetCurrent(context.getValue());
				specularFunction = loadFunction(SPECULAR_PTX_RESOURCE,
					"rt_specular", "cuModuleLoadData(specular)",
					"cuModuleGetFunction(specular)");
				specularAvailable = true;
				specularInitialized = true;
				CinemaLog.info(CinemaLog.AUDIO,
					"CUDA specular solver ready");
			} catch (Throwable t) {
				specularFunction = null;
				specularAvailable = false;
				CinemaLog.warn(CinemaLog.AUDIO,
					"CUDA specular solver unavailable: {}", t.toString());
			} finally {
				try {
					if (driver != null) {
						driver.cuCtxSetCurrent(null);
					}
				} finally {
					GPU_LOCK.unlock();
				}
			}
			return specularAvailable;
		}
	}

	static Pointer specularFunction() {
		return specularFunction;
	}

	/** Loads the ARD modal-step module into the shared context (once). */
	static boolean ensureArdInitialized() {
		synchronized (INIT_LOCK) {
			if (!ensureInitialized()) {
				return false;
			}
			if (ardInitialized) {
				return ardAvailable;
			}
			GPU_LOCK.lock();
			try {
				driver.cuCtxSetCurrent(context.getValue());
				ardFunction = loadFunction(ARD_PTX_RESOURCE, "ardStep",
					"cuModuleLoadData(ard)", "cuModuleGetFunction(ard)");
				ardAvailable = true;
				ardInitialized = true;
				CinemaLog.info(CinemaLog.AUDIO,
					"CUDA ARD solver ready");
			} catch (Throwable t) {
				ardFunction = null;
				ardAvailable = false;
				CinemaLog.warn(CinemaLog.AUDIO,
					"CUDA ARD solver unavailable: {}", t.toString());
			} finally {
				try {
					if (driver != null) {
						driver.cuCtxSetCurrent(null);
					}
				} finally {
					GPU_LOCK.unlock();
				}
			}
			return ardAvailable;
		}
	}

	static Pointer ardFunction() {
		return ardFunction;
	}

	static CudaDriver driver() {
		return driver;
	}

	static Pointer function() {
		return function;
	}

	static void lock() {
		GPU_LOCK.lock();
	}

	static void unlock() {
		GPU_LOCK.unlock();
	}

	static void setCurrent() {
		check(driver.cuCtxSetCurrent(context.getValue()), "cuCtxSetCurrent");
	}

	static void releaseCurrent() {
		if (driver != null) {
			try {
				driver.cuCtxSetCurrent(null);
			} catch (Throwable ignored) {
				// Best-effort context detach.
			}
		}
	}

	/** Detaches and destroys a context without masking the original failure. */
	static void destroyContextQuietly(CudaDriver cuda, Pointer context) {
		if (cuda == null || context == null) {
			return;
		}
		try {
			cuda.cuCtxSetCurrent(null);
		} catch (Throwable ignored) {
			// Best-effort context detach.
		}
		try {
			cuda.cuCtxDestroyV2(context);
		} catch (Throwable ignored) {
			// Best-effort context teardown.
		}
	}

	/** Frees a device allocation without masking cleanup failures. */
	static void freeQuietly(CudaDriver cuda, long pointer) {
		if (cuda == null || pointer == 0) {
			return;
		}
		try {
			cuda.cuMemFreeV2(pointer);
		} catch (Throwable ignored) {
			// Best-effort device allocation release.
		}
	}

	static void check(int result, String call) {
		if (result == 0) {
			return;
		}
		String message = "error " + result;
		try {
			PointerByReference text = new PointerByReference();
			if (driver != null && driver.cuGetErrorString(result, text) == 0
				&& text.getValue() != null) {
				message = text.getValue().getString(0);
			}
		} catch (Throwable ignored) {
			// Keep the numeric error.
		}
		throw new IllegalStateException("CUDA " + call + " failed: " + message);
	}

	private static final Map<String, String> NATIVE_NAMES = Map.of(
		"cuCtxCreateV2", "cuCtxCreate_v2",
		"cuCtxDestroyV2", "cuCtxDestroy_v2",
		"cuMemAllocV2", "cuMemAlloc_v2",
		"cuMemFreeV2", "cuMemFree_v2",
		"cuMemcpyHtoDV2", "cuMemcpyHtoD_v2",
		"cuMemcpyDtoHV2", "cuMemcpyDtoH_v2");

	private static CudaDriver loadDriver() {
		FunctionMapper mapper = (library, method) ->
			NATIVE_NAMES.getOrDefault(method.getName(), method.getName());
		Map<String, Object> options = Map.of(Library.OPTION_FUNCTION_MAPPER, mapper);
		String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
		if (os.contains("win")) {
			return Native.load("nvcuda", CudaDriver.class, options);
		}
		try {
			return Native.load("cuda", CudaDriver.class, options);
		} catch (UnsatisfiedLinkError first) {
			return Native.load("libcuda.so.1", CudaDriver.class, options);
		}
	}

	private static Pointer loadFunction(String resource, String functionName,
										String loadCall, String getCall)
		throws IOException {
		Memory ptx = loadPtx(resource);
		PointerByReference module = new PointerByReference();
		check(driver.cuModuleLoadData(module, ptx), loadCall);
		PointerByReference fn = new PointerByReference();
		try {
			check(driver.cuModuleGetFunction(fn, module.getValue(), functionName),
				getCall);
		} catch (RuntimeException | Error t) {
			try {
				driver.cuModuleUnload(module.getValue());
			} catch (Throwable ignored) {
				// The module will be released with its context.
			}
			throw t;
		}
		return fn.getValue();
	}

	private static Memory loadPtx(String resource) throws IOException {
		try (InputStream input = CudaContext.class
			.getResourceAsStream(resource)) {
			if (input == null) {
				throw new IOException("missing resource " + resource);
			}
			byte[] bytes = input.readAllBytes();
			Memory ptx = new Memory(bytes.length + 1L);
			ptx.write(0, bytes, 0, bytes.length);
			ptx.setByte(bytes.length, (byte) 0);
			return ptx;
		}
	}
}
