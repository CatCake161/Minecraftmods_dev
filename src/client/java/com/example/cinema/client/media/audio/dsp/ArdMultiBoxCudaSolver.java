package com.example.cinema.client.media.audio.dsp;

import com.example.cinema.CinemaLog;
import com.example.cinema.client.media.audio.rir.ArdBoxModel;
import com.example.cinema.client.media.audio.rir.ArdBoxPlan;
import com.sun.jna.Memory;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.ptr.LongByReference;
import com.sun.jna.ptr.PointerByReference;

import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.Reference;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

/**
 * GPU execution of the multi-box ARD interface step.
 *
 * <p>Each box keeps its modal state on the device. One step is:
 * update every box, evaluate the six pressure slices next to each shared
 * face, compute the 6th-order ghost-cell residual and project the interface
 * force back into both boxes. The implementation intentionally follows the
 * validated Python/CUDA prototype; it is a slower per-step host loop and is
 * meant to establish parity before a chunked/graph scheduler is added.
 */
public final class ArdMultiBoxCudaSolver {
	public static final int MAX_MODES_PER_BOX = 1024 * 256;
	private static final int MAX_DYNAMIC_SHARED = 131_072;
	private static final int ATTR_MAX_DYNAMIC_SHARED = 8;
	private static final int MAX_STEPS = 4_000_000;

	private static final Object INIT = new Object();
	private static final ReentrantLock GPU = new ReentrantLock();
	private static CudaContext.CudaDriver driver;
	private static Pointer context;
	private static Pointer stepFunction;
	private static Pointer evalX;
	private static Pointer evalY;
	private static Pointer evalZ;
	private static Pointer residual;
	private static Pointer projectX;
	private static Pointer projectY;
	private static Pointer projectZ;
	private static boolean tried;
	private static boolean ready;
	private static int maxDynamicShared;

	private ArdMultiBoxCudaSolver() {
	}

	public static boolean available() {
		return ensure();
	}

	public static float[] render(ArdBoxPlan plan, List<ArdBoxModel> models,
								 int sourceBox, int receiverBox,
								 double fcHz, int sampleRate,
								 double lengthSeconds) {
		if (plan == null || models == null || models.size() != plan.boxCount()) {
			throw new IllegalArgumentException("box plan/model mismatch");
		}
		if (models.isEmpty() || sourceBox < 0 || receiverBox < 0) {
			throw new IllegalArgumentException("source/receiver box missing");
		}
		for (ArdBoxModel model : models) {
			if (model.modes() > MAX_MODES_PER_BOX) {
				throw new IllegalArgumentException("box mode count too large: "
					+ model.modes());
			}
		}
		int steps = computeSteps(lengthSeconds, sampleRate);
		validateSharedMemory(plan, models);
		if (!ensure()) {
			throw new IllegalStateException("CUDA multi-box ARD unavailable");
		}
		GPU.lock();
		CudaContext.CudaDriver cuda = driver;
		Pointer ctx = context;
		boolean ok = false;
		try {
			CudaContext.check(cuda.cuCtxSetCurrent(ctx),
				"cuCtxSetCurrent(ard-mb)");
			float[] result = run(plan, models, sourceBox, receiverBox,
				fcHz, sampleRate, steps);
			ok = true;
			return result;
		} finally {
			try {
				if (!ok) {
					CudaContext.destroyContextQuietly(cuda, ctx);
					synchronized (INIT) {
						clearContextState();
					}
				} else if (cuda != null) {
					try {
						cuda.cuCtxSetCurrent(null);
					} catch (Throwable ignored) {
						// Best-effort context detach.
					}
				}
			} finally {
				GPU.unlock();
			}
		}
	}

	static int computeSteps(double lengthSeconds, int sampleRate) {
		if (sampleRate <= 0) {
			throw new IllegalArgumentException("sampleRate must be positive");
		}
		if (!Double.isFinite(lengthSeconds) || lengthSeconds < 0.0) {
			throw new IllegalArgumentException(
				"lengthSeconds must be finite and non-negative");
		}
		double frames = lengthSeconds * (double) sampleRate;
		if (!Double.isFinite(frames) || frames > MAX_STEPS) {
			throw new IllegalArgumentException("ARD render is too long");
		}
		long rounded = Math.round(frames);
		if (rounded > MAX_STEPS) {
			throw new IllegalArgumentException("ARD render is too long");
		}
		return (int) Math.max(1L, rounded);
	}

	private static void clearContextState() {
		context = null;
		stepFunction = null;
		evalX = null;
		evalY = null;
		evalZ = null;
		residual = null;
		projectX = null;
		projectY = null;
		projectZ = null;
		maxDynamicShared = 0;
		driver = null;
		tried = false;
		ready = false;
	}

	private static boolean ensure() {
		synchronized (INIT) {
			if (tried) {
				return ready;
			}
			CudaContext.CudaDriver cuda = null;
			Pointer created = null;
			boolean success = false;
			try {
				if (!CudaContext.ensureInitialized()) {
					return false;
				}
				cuda = CudaContext.driver();
				IntByReference device = new IntByReference();
				CudaContext.check(cuda.cuDeviceGet(device, 0),
					"cuDeviceGet(ard-mb)");
				PointerByReference ctx = new PointerByReference();
				CudaContext.check(cuda.cuCtxCreateV2(ctx, 0,
					device.getValue()), "cuCtxCreate(ard-mb)");
				created = ctx.getValue();
				cuda.cuCtxSetCurrent(created);
				Pointer stepModule = loadModule(cuda,
					"/assets/cinema/audio/ard_step.ptx", "ard_step.ptx");
				Pointer multiModule = loadModule(cuda,
					"/assets/cinema/audio/ard_multibox.ptx",
					"ard_multibox.ptx");
				Pointer stepFn = function(cuda, stepModule, "ardStep");
				Pointer evalXFn = function(cuda, multiModule, "eval6");
				Pointer evalYFn = function(cuda, multiModule, "eval6Y");
				Pointer evalZFn = function(cuda, multiModule, "eval6Z");
				Pointer residualFn = function(cuda, multiModule, "residual");
				Pointer projectXFn = function(cuda, multiModule, "project");
				Pointer projectYFn = function(cuda, multiModule, "projectY");
				Pointer projectZFn = function(cuda, multiModule, "projectZ");
				IntByReference maxShared = new IntByReference(0);
				cuda.cuDeviceGetAttribute(maxShared, 97,
					device.getValue());
				int shared = Math.min(MAX_DYNAMIC_SHARED,
					Math.max(0, maxShared.getValue()));
				Pointer[] functions = {evalXFn, evalYFn, evalZFn,
					projectXFn, projectYFn, projectZFn};
				for (Pointer fn : functions) {
					CudaContext.check(cuda.cuFuncSetAttribute(fn,
						ATTR_MAX_DYNAMIC_SHARED, shared),
						"cuFuncSetAttribute(ard-mb)");
				}
				driver = cuda;
				stepFunction = stepFn;
				evalX = evalXFn;
				evalY = evalYFn;
				evalZ = evalZFn;
				residual = residualFn;
				projectX = projectXFn;
				projectY = projectYFn;
				projectZ = projectZFn;
				maxDynamicShared = shared;
				context = created;
				ready = true;
				tried = true;
				CinemaLog.info(CinemaLog.AUDIO,
					"CUDA multi-box ARD dynamic shared: {} bytes", shared);
				CinemaLog.info(CinemaLog.AUDIO,
					"CUDA multi-box ARD context ready");
				success = true;
				return true;
			} catch (Throwable t) {
				clearContextState();
				driver = null;
				CinemaLog.warn(CinemaLog.AUDIO,
					"CUDA multi-box ARD unavailable: {}", t.toString());
				return false;
			} finally {
				if (created != null) {
					if (success) {
						try {
							cuda.cuCtxSetCurrent(null);
						} catch (Throwable ignored) {
							// The context stays usable; render sets it.
						}
					} else {
						CudaContext.destroyContextQuietly(cuda, created);
					}
				}
			}
		}
	}

	private static float[] run(ArdBoxPlan plan, List<ArdBoxModel> models,
							   int sourceBox, int receiverBox,
							   double fcHz, int sampleRate, int steps) {
		double dx = plan.dxMeters();
		double tau = 1.0 / (2.0 * Math.PI * Math.max(20.0, fcHz));
		double t0 = 4.0 * tau;
		int forceSteps = Math.max(4,
			(int) Math.ceil(12.0 * tau * sampleRate));
		List<GpuBox> boxes = new ArrayList<>(models.size());
		List<GpuInterface> interfaces = new ArrayList<>();
		DeviceScope scope = new DeviceScope();
		try {
			long out = scope.alloc(steps * 4L);
			long dummy = scope.alloc(4L);
			scope.zero(out, steps * 4L);
			scope.zero(dummy, 4L);
			for (int i = 0; i < models.size(); i++) {
				boxes.add(uploadBox(plan, plan.boxes().get(i), models.get(i)));
			}
			for (ArdBoxPlan.Interface face : plan.interfaces()) {
				interfaces.add(schedule(plan, boxes, face));
			}
			float[] source = new float[Math.min(steps, forceSteps)];
			for (int i = 0; i < source.length; i++) {
				double t = i / (double) sampleRate;
				double x = (t - t0) / tau;
				source[i] = (float) Math.exp(-0.5 * x * x);
			}
			for (int step = 0; step < steps; step++) {
				for (int i = 0; i < boxes.size(); i++) {
					GpuBox box = boxes.get(i);
					float s = i == sourceBox && step < source.length
						? source[step] : 0.0f;
					long target = i == receiverBox ? out + step * 4L : dummy;
					launch(stepFunction, grid(box.model.modes()), 256, 0,
						box.p, box.v, box.a, box.b, box.d, box.e,
						box.fp, box.fv, box.psi, (double) s,
						(i == sourceBox && step < source.length) ? 1 : 0,
						target, box.model.modes());
				}
				for (GpuInterface face : interfaces) {
					stepInterface(face, 1.0 / sampleRate);
				}
			}
			CudaContext.check(driver.cuCtxSynchronize(),
				"cuCtxSynchronize(ard-mb)");
			float[] result = new float[steps];
			Memory host = new Memory(steps * 4L);
			CudaContext.check(driver.cuMemcpyDtoHV2(host, out, steps * 4L),
				"cuMemcpyDtoH(ard-mb)");
			host.read(0, result, 0, steps);
			return result;
		} finally {
			for (GpuBox box : boxes) {
				box.free();
			}
			for (GpuInterface face : interfaces) {
				face.free();
			}
			scope.close();
		}
	}

	private static void stepInterface(GpuInterface face, double dtSeconds) {
		launch(face.evalA, 1, 256, face.evalSharedA, face.a.p, face.pxA,
			face.pRA, face.pSA, face.a6, face.a.model.nx(),
			face.a.model.ny(), face.a.model.nz(), face.loR, face.loS,
			face.nr, face.ns);
		launch(face.evalB, 1, 256, face.evalSharedB, face.b.p, face.pxB,
			face.pRB, face.pSB, face.b6, face.b.model.nx(),
			face.b.model.ny(), face.b.model.nz(), face.hiR, face.hiS,
			face.nr, face.ns);
		launch(residual, 1, 256, 0, face.a6, face.b6, face.fa3, face.fb3,
			343.0, face.dx, face.a.model.nx(), face.nr, face.ns);
		launch(face.projectA, 1, 256, face.projSharedA, face.fa3,
			face.pxA, face.pRA, face.pSA, face.a.v, dtSeconds, 3,
			face.a.model.nx(), face.a.model.ny(), face.a.model.nz(),
			face.loR, face.loS, face.nr, face.ns);
		launch(face.projectB, 1, 256, face.projSharedB, face.fb3,
			face.pxB, face.pRB, face.pSB, face.b.v, dtSeconds, 0,
			face.b.model.nx(), face.b.model.ny(), face.b.model.nz(),
			face.hiR, face.hiS, face.nr, face.ns);
	}

	private static GpuInterface schedule(ArdBoxPlan plan,
										 List<GpuBox> boxes,
										 ArdBoxPlan.Interface face) {
		ArdBoxPlan.Box a = plan.boxes().get(face.a());
		ArdBoxPlan.Box b = plan.boxes().get(face.b());
		boolean aLower = switch (face.axis()) {
			case X -> a.x1() < b.x0();
			case Y -> a.y1() < b.y0();
			case Z -> a.z1() < b.z0();
		};
		GpuBox lo = boxes.get(aLower ? face.a() : face.b());
		GpuBox hi = boxes.get(aLower ? face.b() : face.a());
		int sub = plan.subCells();
		int loR;
		int loS;
		int hiR;
		int hiS;
		int nr;
		int ns;
		switch (face.axis()) {
			case X -> {
				loR = (face.r0() - lo.plan.y0()) * sub;
				loS = (face.s0() - lo.plan.z0()) * sub;
				hiR = (face.r0() - hi.plan.y0()) * sub;
				hiS = (face.s0() - hi.plan.z0()) * sub;
				nr = (face.r1() - face.r0() + 1) * sub;
				ns = (face.s1() - face.s0() + 1) * sub;
			}
			case Y -> {
				loR = (face.r0() - lo.plan.x0()) * sub;
				loS = (face.s0() - lo.plan.z0()) * sub;
				hiR = (face.r0() - hi.plan.x0()) * sub;
				hiS = (face.s0() - hi.plan.z0()) * sub;
				nr = (face.r1() - face.r0() + 1) * sub;
				ns = (face.s1() - face.s0() + 1) * sub;
			}
			case Z -> {
				loR = (face.r0() - lo.plan.x0()) * sub;
				loS = (face.s0() - lo.plan.y0()) * sub;
				hiR = (face.r0() - hi.plan.x0()) * sub;
				hiS = (face.s0() - hi.plan.y0()) * sub;
				nr = (face.r1() - face.r0() + 1) * sub;
				ns = (face.s1() - face.s0() + 1) * sub;
			}
			default -> throw new IllegalStateException();
		}
		int[] dimsA = tangential(lo, face.axis());
		int[] dimsB = tangential(hi, face.axis());
		int evalSharedA = 12 * dimsA[0] * dimsA[1] * 4;
		int evalSharedB = 12 * dimsB[0] * dimsB[1] * 4;
		int projSharedA = 6 * dimsA[0] * dimsA[1] * 4;
		int projSharedB = 6 * dimsB[0] * dimsB[1] * 4;
		int a6Size = 6 * nr * ns;
		int f3Size = 3 * nr * ns;
		long pRA = face.axis() == ArdBoxPlan.Axis.X ? lo.py : lo.px;
		long pSA = face.axis() == ArdBoxPlan.Axis.Z ? lo.py : lo.pz;
		long pRB = face.axis() == ArdBoxPlan.Axis.X ? hi.py : hi.px;
		long pSB = face.axis() == ArdBoxPlan.Axis.Z ? hi.py : hi.pz;
		Pointer eval = face.axis() == ArdBoxPlan.Axis.X ? evalX
			: face.axis() == ArdBoxPlan.Axis.Y ? evalY : evalZ;
		Pointer project = face.axis() == ArdBoxPlan.Axis.X ? projectX
			: face.axis() == ArdBoxPlan.Axis.Y ? projectY : projectZ;
		DeviceScope scope = new DeviceScope();
		try {
			long a6 = scope.alloc(a6Size * 4L);
			long b6 = scope.alloc(a6Size * 4L);
			long fa3 = scope.alloc(f3Size * 4L);
			long fb3 = scope.alloc(f3Size * 4L);
			GpuInterface result = new GpuInterface(face.axis(), lo, hi,
				loR, loS, hiR, hiS, nr, ns, plan.dxMeters(),
				lo.last(face.axis()), hi.first(face.axis()),
				pRA, pSA, pRB, pSB, a6, b6, fa3, fb3,
				evalSharedA, evalSharedB, projSharedA, projSharedB,
				eval, eval, project, project);
			scope.commit();
			return result;
		} finally {
			scope.close();
		}
	}

	private static int[] tangential(GpuBox box, ArdBoxPlan.Axis axis) {
		return switch (axis) {
			case X -> new int[]{box.model.ny(), box.model.nz()};
			case Y -> new int[]{box.model.nx(), box.model.nz()};
			case Z -> new int[]{box.model.nx(), box.model.ny()};
		};
	}

	private static int[] tangential(ArdBoxModel model, ArdBoxPlan.Axis axis) {
		return switch (axis) {
			case X -> new int[]{model.ny(), model.nz()};
			case Y -> new int[]{model.nx(), model.nz()};
			case Z -> new int[]{model.nx(), model.ny()};
		};
	}

	private static void validateSharedMemory(ArdBoxPlan plan,
											 List<ArdBoxModel> models) {
		validateSharedMemory(plan, models, maxDynamicShared);
	}

	static void validateSharedMemory(ArdBoxPlan plan,
									 List<ArdBoxModel> models, int deviceMax) {
		int required = 0;
		for (ArdBoxPlan.Interface face : plan.interfaces()) {
			for (int index : new int[]{face.a(), face.b()}) {
				int[] dims = tangential(models.get(index), face.axis());
				int eval = 12 * dims[0] * dims[1] * 4;
				int project = 6 * dims[0] * dims[1] * 4;
				required = Math.max(required, Math.max(eval, project));
			}
		}
		if (required > deviceMax) {
			throw new IllegalArgumentException(String.format(
				java.util.Locale.ROOT,
				"multi-box plan needs %d dynamic shared bytes, device max %d",
				required, deviceMax));
		}
	}

	private static GpuBox uploadBox(ArdBoxPlan plan, ArdBoxPlan.Box box,
									ArdBoxModel model) {
		float[] px = basis(model.nx(), model.nx() * plan.dxMeters(), false);
		float[] py = basis(model.ny(), model.ny() * plan.dxMeters(), false);
		float[] pz = basis(model.nz(), model.nz() * plan.dxMeters(), false);
		float[] pxFirst = basis(model.nx(), model.nx() * plan.dxMeters(), true);
		float[] pxLast = basisLast(model.nx(), model.nx() * plan.dxMeters());
		float[] pyFirst = basis(model.ny(), model.ny() * plan.dxMeters(), true);
		float[] pyLast = basisLast(model.ny(), model.ny() * plan.dxMeters());
		float[] pzFirst = basis(model.nz(), model.nz() * plan.dxMeters(), true);
		float[] pzLast = basisLast(model.nz(), model.nz() * plan.dxMeters());
		DeviceScope scope = new DeviceScope();
		try {
			long p = scope.alloc(model.modes() * 4L);
			long v = scope.alloc(model.modes() * 4L);
			long a = scope.upload(model.a());
			long b = scope.upload(model.b());
			long d = scope.upload(model.d());
			long e = scope.upload(model.e());
			long fp = scope.upload(model.forceP());
			long fv = scope.upload(model.forceV());
			long psi = scope.upload(model.psiR());
			long pxDev = scope.upload(px);
			long pyDev = scope.upload(py);
			long pzDev = scope.upload(pz);
			long pxFirstPtr = scope.upload(pxFirst);
			long pxLastPtr = scope.upload(pxLast);
			long pyFirstPtr = scope.upload(pyFirst);
			long pyLastPtr = scope.upload(pyLast);
			long pzFirstPtr = scope.upload(pzFirst);
			long pzLastPtr = scope.upload(pzLast);
			scope.zero(p, model.modes() * 4L);
			scope.zero(v, model.modes() * 4L);
			GpuBox result = new GpuBox(box, model, p, v, a, b, d, e,
				fp, fv, psi, pxDev, pyDev, pzDev, pxFirstPtr, pxLastPtr,
				pyFirstPtr, pyLastPtr, pzFirstPtr, pzLastPtr);
			scope.commit();
			return result;
		} finally {
			scope.close();
		}
	}

	/** Full physical-grid DCT basis using grid-normalised rows. */
	private static float[] basis(int n, double length, boolean firstSix) {
		int rows = firstSix ? 6 : n;
		float[] values = new float[rows * n];
		double step = length / n;
		for (int row = 0; row < rows; row++) {
			double x = (row + 0.5) * step;
			for (int k = 0; k < n; k++) {
				values[row * n + k] = (float) ((k == 0 ? 1.0 / Math.sqrt(n)
					: Math.sqrt(2.0 / n)) * Math.cos(Math.PI * k * x / length));
			}
		}
		return values;
	}

	private static float[] basisLast(int n, double length) {
		float[] values = new float[6 * n];
		double step = length / n;
		for (int row = 0; row < 6; row++) {
			double x = (n - 6 + row + 0.5) * step;
			for (int k = 0; k < n; k++) {
				values[row * n + k] = (float) ((k == 0 ? 1.0 / Math.sqrt(n)
					: Math.sqrt(2.0 / n)) * Math.cos(Math.PI * k * x / length));
			}
		}
		return values;
	}

	private static Pointer loadModule(CudaContext.CudaDriver cuda,
									   String resource, String label)
		throws IOException {
		byte[] bytes;
		try (InputStream input = ArdMultiBoxCudaSolver.class
			.getResourceAsStream(resource)) {
			if (input == null) {
				throw new IOException("missing " + label);
			}
			bytes = input.readAllBytes();
		}
		try (Memory ptx = new Memory(bytes.length + 1L)) {
			ptx.write(0, bytes, 0, bytes.length);
			ptx.setByte(bytes.length, (byte) 0);
			PointerByReference module = new PointerByReference();
			CudaContext.check(cuda.cuModuleLoadData(module, ptx),
				"cuModuleLoadData(" + label + ")");
			return module.getValue();
		}
	}

	private static Pointer function(CudaContext.CudaDriver cuda,
									Pointer module, String name) {
		PointerByReference fn = new PointerByReference();
		CudaContext.check(cuda.cuModuleGetFunction(fn, module, name),
			"cuModuleGetFunction(" + name + ")");
		return fn.getValue();
	}

	private static final class DeviceScope implements AutoCloseable {
		private final List<Long> pointers = new ArrayList<>();
		private boolean committed;

		private long alloc(long bytes) {
			long pointer = ArdMultiBoxCudaSolver.alloc(bytes);
			pointers.add(pointer);
			return pointer;
		}

		private long upload(float[] values) {
			long device = alloc(values.length * 4L);
			try (Memory host = new Memory(values.length * 4L)) {
				host.write(0, values, 0, values.length);
				CudaContext.check(driver.cuMemcpyHtoDV2(device, host,
					values.length * 4L), "cuMemcpyHtoD(ard-mb)");
			}
			return device;
		}

		private void zero(long device, long bytes) {
			ArdMultiBoxCudaSolver.zero(device, bytes);
		}

		private void commit() {
			committed = true;
		}

		@Override
		public void close() {
			if (committed) {
				return;
			}
			committed = true;
			for (long pointer : pointers) {
				CudaContext.freeQuietly(driver, pointer);
			}
			pointers.clear();
		}
	}

	private static void launch(Pointer fn, int grid, int block, int shared,
							   Object... args) {
		List<Memory> holders = new ArrayList<>(args.length);
		Memory params = new Memory(args.length * 8L);
		for (int i = 0; i < args.length; i++) {
			Memory value;
			if (args[i] instanceof Double d) {
				value = new Memory(4L);
				value.setFloat(0, (float) (double) d);
			} else if (args[i] instanceof Integer integer) {
				value = new Memory(4L);
				value.setInt(0, integer);
			} else if (args[i] instanceof Long l) {
				value = new Memory(8L);
				value.setLong(0, l);
			} else {
				throw new IllegalArgumentException("unsupported kernel arg");
			}
			holders.add(value);
			params.setPointer(i * 8L, value);
		}
		CudaContext.check(driver.cuLaunchKernel(fn, grid, 1, 1, block, 1, 1,
			shared, null, params, null), "cuLaunchKernel(ard-mb)");
		Reference.reachabilityFence(holders);
		Reference.reachabilityFence(params);
	}

	private static int grid(int modes) {
		return Math.min(1024, (modes + 255) / 256);
	}

	private static long alloc(long bytes) {
		LongByReference pointer = new LongByReference();
		CudaContext.check(driver.cuMemAllocV2(pointer, Math.max(4L, bytes)),
			"cuMemAlloc(ard-mb)");
		return pointer.getValue();
	}

	private static void free(long pointer) {
		CudaContext.freeQuietly(driver, pointer);
	}

	private static void zero(long device, long bytes) {
		try (Memory host = new Memory(Math.max(4L, bytes))) {
			host.clear();
			CudaContext.check(driver.cuMemcpyHtoDV2(device, host,
				Math.max(4L, bytes)), "cuMemcpyHtoD(zero)");
		}
	}

	private static final class GpuBox {
		private final ArdBoxPlan.Box plan;
		private final ArdBoxModel model;
		private final long p;
		private final long v;
		private final long a;
		private final long b;
		private final long d;
		private final long e;
		private final long fp;
		private final long fv;
		private final long psi;
		private final long px;
		private final long py;
		private final long pz;
		private final long pxFirst;
		private final long pxLast;
		private final long pyFirst;
		private final long pyLast;
		private final long pzFirst;
		private final long pzLast;

		private GpuBox(ArdBoxPlan.Box plan, ArdBoxModel model, long p, long v,
					   long a, long b, long d, long e, long fp, long fv,
					   long psi, long px, long py, long pz, long pxFirst,
					   long pxLast, long pyFirst, long pyLast, long pzFirst,
					   long pzLast) {
			this.plan = plan;
			this.model = model;
			this.p = p;
			this.v = v;
			this.a = a;
			this.b = b;
			this.d = d;
			this.e = e;
			this.fp = fp;
			this.fv = fv;
			this.psi = psi;
			this.px = px;
			this.py = py;
			this.pz = pz;
			this.pxFirst = pxFirst;
			this.pxLast = pxLast;
			this.pyFirst = pyFirst;
			this.pyLast = pyLast;
			this.pzFirst = pzFirst;
			this.pzLast = pzLast;
		}

		private long first(ArdBoxPlan.Axis axis) {
			return switch (axis) {
				case X -> pxFirst;
				case Y -> pyFirst;
				case Z -> pzFirst;
			};
		}

		private long last(ArdBoxPlan.Axis axis) {
			return switch (axis) {
				case X -> pxLast;
				case Y -> pyLast;
				case Z -> pzLast;
			};
		}

		private void free() {
			for (long pointer : new long[]{p, v, a, b, d, e, fp, fv, psi,
				px, py, pz, pxFirst, pxLast, pyFirst, pyLast, pzFirst,
				pzLast}) {
				ArdMultiBoxCudaSolver.free(pointer);
			}
		}
	}

	private static final class GpuInterface {
		private final ArdBoxPlan.Axis axis;
		private final GpuBox a;
		private final GpuBox b;
		private final int loR;
		private final int loS;
		private final int hiR;
		private final int hiS;
		private final int nr;
		private final int ns;
		private final double dx;
		private final long pxA;
		private final long pxB;
		private final long pRA;
		private final long pSA;
		private final long pRB;
		private final long pSB;
		private final long a6;
		private final long b6;
		private final long fa3;
		private final long fb3;
		private final int evalSharedA;
		private final int evalSharedB;
		private final int projSharedA;
		private final int projSharedB;
		private final Pointer evalA;
		private final Pointer evalB;
		private final Pointer projectA;
		private final Pointer projectB;

		private void free() {
			for (long pointer : new long[]{a6, b6, fa3, fb3}) {
				ArdMultiBoxCudaSolver.free(pointer);
			}
		}

		private GpuInterface(ArdBoxPlan.Axis axis, GpuBox a, GpuBox b,
							 int loR, int loS, int hiR, int hiS,
							 int nr, int ns, double dx, long pxA, long pxB,
							 long pRA, long pSA, long pRB, long pSB,
							 long a6, long b6, long fa3, long fb3,
							 int evalSharedA, int evalSharedB,
							 int projSharedA, int projSharedB,
							 Pointer evalA, Pointer evalB,
							 Pointer projectA, Pointer projectB) {
			this.axis = axis;
			this.a = a;
			this.b = b;
			this.loR = loR;
			this.loS = loS;
			this.hiR = hiR;
			this.hiS = hiS;
			this.nr = nr;
			this.ns = ns;
			this.dx = dx;
			this.pxA = pxA;
			this.pxB = pxB;
			this.pRA = pRA;
			this.pSA = pSA;
			this.pRB = pRB;
			this.pSB = pSB;
			this.a6 = a6;
			this.b6 = b6;
			this.fa3 = fa3;
			this.fb3 = fb3;
			this.evalSharedA = evalSharedA;
			this.evalSharedB = evalSharedB;
			this.projSharedA = projSharedA;
			this.projSharedB = projSharedB;
			this.evalA = evalA;
			this.evalB = evalB;
			this.projectA = projectA;
			this.projectB = projectB;
		}
	}
}
