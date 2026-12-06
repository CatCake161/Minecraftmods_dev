package com.example.cinema.client.media.audio.dsp;

import com.example.cinema.CinemaLog;
import com.sun.jna.Memory;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.ptr.LongByReference;
import com.sun.jna.ptr.PointerByReference;

import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.Reference;
import java.util.concurrent.locks.ReentrantLock;

/**
 * GPU execution of the ARD modal time loop in a dedicated CUDA context.
 *
 * <p>A separate context keeps an ARD fault from poisoning the ray-tracing and
 * FIR context, and lets the audio/RT work run while a background ARD solve is
 * in flight. The production path uses the time-chunked {@code ardStepChunk}
 * kernel; the offline Python tools keep using the one-step {@code ardStep}.
 */
public final class ArdCudaSolver {
	/** One thread per mode: 1024 blocks of 256 threads. */
	public static final int MAX_MODES = 1024 * 256;

	public record Input(float[] a, float[] b, float[] d, float[] e,
						float[] forceP, float[] forceV, float[] psiR,
						int steps, int forceSteps, double dt, double tau,
						double t0) {
	}

	private static final Object INIT = new Object();
	private static final ReentrantLock GPU = new ReentrantLock();
	private static CudaContext.CudaDriver driver;
	private static Pointer context;
	private static Pointer function;
	private static boolean tried;
	private static boolean ready;

	private ArdCudaSolver() {
	}

	public static boolean available() {
		return ensure();
	}

	private static boolean ensure() {
		synchronized (INIT) {
			if (tried) {
				return ready;
			}
			tried = true;
			try {
				if (!CudaContext.ensureInitialized()) {
					return false;
				}
				driver = CudaContext.driver();
				IntByReference device = new IntByReference();
				CudaContext.check(driver.cuDeviceGet(device, 0),
					"cuDeviceGet(ard)");
				PointerByReference ctx = new PointerByReference();
				CudaContext.check(driver.cuCtxCreateV2(ctx, 0,
					device.getValue()), "cuCtxCreate(ard)");
				driver.cuCtxSetCurrent(ctx.getValue());
				Memory ptx = loadPtx();
				PointerByReference module = new PointerByReference();
				CudaContext.check(driver.cuModuleLoadData(module, ptx),
					"cuModuleLoadData(ard)");
				PointerByReference fn = new PointerByReference();
				CudaContext.check(driver.cuModuleGetFunction(fn,
					module.getValue(), "ardStepChunk"), "ardStepChunk");
				context = ctx.getValue();
				function = fn.getValue();
				driver.cuCtxSetCurrent(null);
				ready = true;
				CinemaLog.info(CinemaLog.AUDIO, "CUDA ARD context ready");
			} catch (Throwable t) {
				ready = false;
				CinemaLog.warn(CinemaLog.AUDIO,
					"CUDA ARD unavailable: {}", t.toString());
			}
			return ready;
		}
	}

	public static float[] render(Input input) {
		int n = input.a.length;
		if (n <= 0 || input.steps <= 0) {
			throw new IllegalArgumentException("empty ARD input");
		}
		if (n > MAX_MODES) {
			throw new IllegalArgumentException("ARD mode count exceeds GPU limit: "
				+ n + " > " + MAX_MODES);
		}
		if (input.b.length != n || input.d.length != n || input.e.length != n
			|| input.forceP.length != n || input.forceV.length != n
			|| input.psiR.length != n) {
			throw new IllegalArgumentException("ARD array length mismatch");
		}
		if (!ensure()) {
			throw new IllegalStateException("CUDA ARD unavailable");
		}
		GPU.lock();
		boolean ok = false;
		try {
			CudaContext.check(driver.cuCtxSetCurrent(context),
				"cuCtxSetCurrent(ard)");
			float[] result = run(input, n);
			ok = true;
			return result;
		} finally {
			if (!ok) {
				// The context is sticky after an illegal access; drop it so the
				// next solve starts from a clean context.
				try {
					driver.cuCtxSetCurrent(null);
					driver.cuCtxDestroyV2(context);
				} catch (Throwable ignored) {
					// Keep the original failure.
				}
				synchronized (INIT) {
					context = null;
					function = null;
					tried = false;
					ready = false;
				}
			} else {
				driver.cuCtxSetCurrent(null);
			}
			GPU.unlock();
		}
	}

	private static float[] run(Input input, int n) {
		long p = upload(new float[n]);
		long v = upload(new float[n]);
		long a = upload(input.a);
		long b = upload(input.b);
		long d = upload(input.d);
		long e = upload(input.e);
		long fp = upload(input.forceP);
		long fv = upload(input.forceV);
		long psi = upload(input.psiR);
		LongByReference out = new LongByReference();
		CudaContext.check(driver.cuMemAllocV2(out, input.steps * 4L),
			"cuMemAlloc(out)");
		Memory zeroOut = new Memory(input.steps * 4L);
		zeroOut.clear();
		CudaContext.check(driver.cuMemcpyHtoDV2(out.getValue(), zeroOut,
			input.steps * 4L), "cuMemcpyHtoD(out)");
		try {
			Memory pArg = pointerArg(p);
			Memory vArg = pointerArg(v);
			Memory aArg = pointerArg(a);
			Memory bArg = pointerArg(b);
			Memory dArg = pointerArg(d);
			Memory eArg = pointerArg(e);
			Memory fpArg = pointerArg(fp);
			Memory fvArg = pointerArg(fv);
			Memory psiArg = pointerArg(psi);
			Memory outArg = pointerArg(out.getValue());
			Memory nArg = new Memory(4);
			Memory dtArg = new Memory(4);
			Memory tauArg = new Memory(4);
			Memory t0Arg = new Memory(4);
			Memory forceArg = new Memory(4);
			Memory startArg = new Memory(4);
			Memory chunkArg = new Memory(4);
			nArg.setInt(0, n);
			dtArg.setFloat(0, (float) input.dt);
			tauArg.setFloat(0, (float) input.tau);
			t0Arg.setFloat(0, (float) input.t0);
			forceArg.setInt(0, input.forceSteps);
			Pointer[] argPointers = {pArg, vArg, aArg, bArg, dArg, eArg,
				fpArg, fvArg, psiArg, outArg, nArg, dtArg, tauArg, t0Arg,
				forceArg, startArg, chunkArg};
			Memory params = new Memory(argPointers.length * 8L);
			for (int i = 0; i < argPointers.length; i++) {
				params.setPointer(i * 8L, argPointers[i]);
			}
			int block = 256;
			int grid = (n + block - 1) / block;
			int chunkSteps = 8_192;
			for (int start = 0; start < input.steps; start += chunkSteps) {
				int count = Math.min(chunkSteps, input.steps - start);
				startArg.setInt(0, start);
				chunkArg.setInt(0, count);
				CudaContext.check(driver.cuLaunchKernel(function,
					grid, 1, 1, block, 1, 1, 0, null, params, null),
					"cuLaunchKernel(ardStepChunk)");
			}
			CudaContext.check(driver.cuCtxSynchronize(),
				"cuCtxSynchronize(ard)");
			// The driver reads these JNA buffers for every queued launch. Keep
			// them strongly reachable until the sync; otherwise the JNA cleaner
			// can free them mid-solve and the next launch reads freed memory.
			Reference.reachabilityFence(argPointers);
			Reference.reachabilityFence(params);
			float[] result = new float[input.steps];
			Memory host = new Memory(input.steps * 4L);
			CudaContext.check(driver.cuMemcpyDtoHV2(host, out.getValue(),
				input.steps * 4L), "cuMemcpyDtoH(ard)");
			host.read(0, result, 0, input.steps);
			return result;
		} finally {
			driver.cuMemFreeV2(p);
			driver.cuMemFreeV2(v);
			driver.cuMemFreeV2(a);
			driver.cuMemFreeV2(b);
			driver.cuMemFreeV2(d);
			driver.cuMemFreeV2(e);
			driver.cuMemFreeV2(fp);
			driver.cuMemFreeV2(fv);
			driver.cuMemFreeV2(psi);
			driver.cuMemFreeV2(out.getValue());
		}
	}

	private static long upload(float[] values) {
		long bytes = values.length * 4L;
		Memory host = new Memory(bytes);
		host.write(0, values, 0, values.length);
		LongByReference device = new LongByReference();
		CudaContext.check(driver.cuMemAllocV2(device, bytes),
			"cuMemAlloc(ard)");
		CudaContext.check(driver.cuMemcpyHtoDV2(device.getValue(), host, bytes),
			"cuMemcpyHtoD(ard)");
		return device.getValue();
	}

	private static Memory pointerArg(long value) {
		Memory memory = new Memory(8);
		memory.setLong(0, value);
		return memory;
	}

	private static Memory loadPtx() throws IOException {
		try (InputStream input = ArdCudaSolver.class.getResourceAsStream(
			"/assets/cinema/audio/ard_chunk.ptx")) {
			if (input == null) {
				throw new IOException("missing ard_chunk.ptx");
			}
			byte[] bytes = input.readAllBytes();
			Memory ptx = new Memory(bytes.length + 1L);
			ptx.write(0, bytes, 0, bytes.length);
			ptx.setByte(bytes.length, (byte) 0);
			return ptx;
		}
	}
}
