package com.example.cinema.client.media.audio.dsp;

import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.ptr.LongByReference;
import com.sun.jna.ptr.PointerByReference;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pure lifecycle tests using a fake CUDA driver. They cover failure cleanup,
 * retryability and use-after-close guards without touching the real driver.
 */
class CudaLifecycleTest {
	@Test
	void contextInitializationCleansUpAndRetries() throws Exception {
		Map<Field, Object> saved = snapshotStatics(CudaContext.class);
		resetStatics(CudaContext.class);
		try {
			FakeDriver fake = new FakeDriver();
			fake.failModuleGetFunction = true;
			assertFalse(CudaContext.ensureInitialized(() -> fake));
			assertEquals(1, fake.contextsCreated);
			assertEquals(1, fake.contextsDestroyed);
			assertEquals(0L, fake.currentContext);
			assertNull(staticField(CudaContext.class, "context"));
			assertFalse((Boolean) staticField(CudaContext.class, "initialized"));

			fake.failModuleGetFunction = false;
			assertTrue(CudaContext.ensureInitialized(() -> fake));
			assertEquals(2, fake.contextsCreated);
			assertTrue((Boolean) staticField(CudaContext.class, "initialized"));
			assertTrue(CudaContext.available());
			assertNotNull(staticField(CudaContext.class, "context"));
			assertNotNull(staticField(CudaContext.class, "function"));
			assertEquals(0L, fake.currentContext);

			fake.failModuleGetFunction = true;
			assertFalse(CudaContext.ensureRtInitialized());
			assertEquals(1, fake.modulesUnloaded);
			assertNull(staticField(CudaContext.class, "rtFunction"));
			assertFalse((Boolean) staticField(CudaContext.class, "rtInitialized"));
			assertEquals(0L, fake.currentContext);

			fake.failModuleGetFunction = false;
			assertTrue(CudaContext.ensureRtInitialized());
			assertNotNull(staticField(CudaContext.class, "rtFunction"));
			assertTrue((Boolean) staticField(CudaContext.class, "rtInitialized"));
			assertTrue((Boolean) staticField(CudaContext.class, "rtAvailable"));
			assertEquals(0L, fake.currentContext);
		} finally {
			restoreStatics(saved);
		}
	}

	@Test
	void ardRenderAllocationFailureFreesBuffersAndDestroysContext()
		throws Exception {
		Map<Field, Object> savedContext = snapshotStatics(CudaContext.class);
		Map<Field, Object> savedArd = snapshotStatics(ArdCudaSolver.class);
		resetStatics(CudaContext.class);
		resetStatics(ArdCudaSolver.class);
		try {
			FakeDriver fake = new FakeDriver();
			installFakeContext(fake);
			assertTrue(ArdCudaSolver.available());
			assertEquals(1, fake.contextsCreated);
			assertTrue(fake.liveAllocations.isEmpty());
			assertEquals(0L, fake.currentContext);

			int nextAlloc = fake.allocCalls + 5;
			fake.failAllocAt = nextAlloc;
			float[] values = {0.1f, -0.1f};
			ArdCudaSolver.Input input = new ArdCudaSolver.Input(values,
				values, values, values, values, values, values,
				4, 1, 0.01, 0.01, 0.0);
			assertThrows(IllegalStateException.class,
				() -> ArdCudaSolver.render(input));
			assertTrue(fake.liveAllocations.isEmpty());
			assertEquals(1, fake.contextsDestroyed);
			assertEquals(0L, fake.currentContext);
			assertFalse((Boolean) staticField(ArdCudaSolver.class, "ready"));
			assertFalse((Boolean) staticField(ArdCudaSolver.class, "tried"));
			assertNull(staticField(ArdCudaSolver.class, "context"));

			fake.failAllocAt = -1;
			assertTrue(ArdCudaSolver.available());
			assertEquals(2, fake.contextsCreated);
			assertTrue((Boolean) staticField(ArdCudaSolver.class, "ready"));
			assertEquals(0L, fake.currentContext);
		} finally {
			restoreStatics(savedArd);
			restoreStatics(savedContext);
		}
	}

	@Test
	void rayTracerOutputFailureRollsBackPartialAllocations() throws Exception {
		FakeDriver fake = new FakeDriver();
		fake.failAllocAt = 3;
		CudaRayTracer tracer = new CudaRayTracer();
		Method ensure = CudaRayTracer.class.getDeclaredMethod("ensureOutput",
			CudaContext.CudaDriver.class, int.class, int.class);
		ensure.setAccessible(true);
		InvocationTargetException failure = assertThrows(
			InvocationTargetException.class,
			() -> ensure.invoke(tracer, fake, 4, 2));
		assertTrue(failure.getCause() instanceof IllegalStateException);
		assertEquals(3, fake.allocCalls);
		assertEquals(2, fake.freeCalls);
		assertTrue(fake.liveAllocations.isEmpty());
		assertEquals(0L, instanceLong(tracer, "dDelay"));
		assertEquals(0L, instanceLong(tracer, "dEdr"));
		assertEquals(0, instanceInt(tracer, "outSlots"));
		assertEquals(0, instanceInt(tracer, "speakerOutStride"));

		fake.failAllocAt = -1;
		ensure.invoke(tracer, fake, 4, 2);
		assertEquals(13, fake.liveAllocations.size());
		assertEquals(4, instanceInt(tracer, "outSlots"));
		assertEquals(2, instanceInt(tracer, "speakerOutStride"));
		Method free = CudaRayTracer.class.getDeclaredMethod("freeOutput",
			CudaContext.CudaDriver.class);
		free.setAccessible(true);
		free.invoke(tracer, fake);
		assertTrue(fake.liveAllocations.isEmpty());
		assertEquals(0, instanceInt(tracer, "outSlots"));
	}

	@Test
	void specularOutputFailureRollsBackPartialAllocations() throws Exception {
		FakeDriver fake = new FakeDriver();
		fake.failAllocAt = 3;
		CudaSpecularSolver solver = new CudaSpecularSolver();
		Method ensure = CudaSpecularSolver.class.getDeclaredMethod(
			"ensureOutput", CudaContext.CudaDriver.class, int.class);
		ensure.setAccessible(true);
		InvocationTargetException failure = assertThrows(
			InvocationTargetException.class,
			() -> ensure.invoke(solver, fake, 4));
		assertTrue(failure.getCause() instanceof IllegalStateException);
		assertEquals(3, fake.allocCalls);
		assertEquals(2, fake.freeCalls);
		assertTrue(fake.liveAllocations.isEmpty());
		assertEquals(0L, instanceLong(solver, "dOutDelay"));
		assertEquals(0L, instanceLong(solver, "dOutCount"));
		assertEquals(0, instanceInt(solver, "outCapacity"));

		fake.failAllocAt = -1;
		ensure.invoke(solver, fake, 4);
		assertEquals(9, fake.liveAllocations.size());
		assertEquals(4, instanceInt(solver, "outCapacity"));
		Method free = CudaSpecularSolver.class.getDeclaredMethod(
			"freeOutput", CudaContext.CudaDriver.class);
		free.setAccessible(true);
		free.invoke(solver, fake);
		assertTrue(fake.liveAllocations.isEmpty());
		assertEquals(0, instanceInt(solver, "outCapacity"));
	}

	@Test
	void firBackendAllocationFailureCleansUpBuffers() throws Exception {
		Map<Field, Object> saved = snapshotStatics(CudaContext.class);
		resetStatics(CudaContext.class);
		try {
			FakeDriver fake = new FakeDriver();
			installFakeContext(fake);
			fake.failAllocAt = 3;
			assertThrows(IllegalStateException.class,
				() -> new CudaFirBackend(1, 8, 4));
			assertEquals(2, fake.freeCalls);
			assertTrue(fake.liveAllocations.isEmpty());
			assertEquals(0L, fake.currentContext);
		} finally {
			restoreStatics(saved);
		}
	}

	@Test
	void multiBoxInitializationFailureDestroysContextAndRetries()
		throws Exception {
		Map<Field, Object> savedContext = snapshotStatics(CudaContext.class);
		Map<Field, Object> savedMulti = snapshotStatics(
			ArdMultiBoxCudaSolver.class);
		resetStatics(CudaContext.class);
		resetStatics(ArdMultiBoxCudaSolver.class);
		try {
			FakeDriver fake = new FakeDriver();
			installFakeContext(fake);
			fake.failModuleGetFunction = true;
			assertFalse(ArdMultiBoxCudaSolver.available());
			assertEquals(1, fake.contextsCreated);
			assertEquals(1, fake.contextsDestroyed);
			assertEquals(0L, fake.currentContext);
			assertFalse((Boolean) staticField(ArdMultiBoxCudaSolver.class,
				"ready"));
			assertFalse((Boolean) staticField(ArdMultiBoxCudaSolver.class,
				"tried"));
			assertNull(staticField(ArdMultiBoxCudaSolver.class, "context"));

			fake.failModuleGetFunction = false;
			assertTrue(ArdMultiBoxCudaSolver.available());
			assertEquals(2, fake.contextsCreated);
			assertTrue((Boolean) staticField(ArdMultiBoxCudaSolver.class,
				"ready"));
			assertEquals(0L, fake.currentContext);
		} finally {
			restoreStatics(savedMulti);
			restoreStatics(savedContext);
		}
	}

	@Test
	void closedRayTracerAndSpecularRejectReuse() throws Exception {
		Map<Field, Object> saved = snapshotStatics(CudaContext.class);
		resetStatics(CudaContext.class);
		try {
			FakeDriver fake = new FakeDriver();
			installFakeContext(fake);
			Pointer function = new Pointer(fake.nextPointer());
			setStatic(CudaContext.class, "rtInitialized", true);
			setStatic(CudaContext.class, "rtAvailable", true);
			setStatic(CudaContext.class, "rtFunction", function);
			setStatic(CudaContext.class, "specularInitialized", true);
			setStatic(CudaContext.class, "specularAvailable", true);
			setStatic(CudaContext.class, "specularFunction", function);
			CudaRayTracer tracer = new CudaRayTracer();
			CudaSpecularSolver solver = new CudaSpecularSolver();
			tracer.close();
			tracer.close();
			solver.close();
			solver.close();
			int contextCalls = fake.contextCalls;
			assertEquals(0, tracer.trace(0.0f, 0.0f, 0.0f, 1, 1,
				1.0f, 1.0f, List.of()).length);
			assertFalse(solver.upload(null, null, null, null, 0L));
			assertNull(solver.solve(0.0f, 0.0f, 0.0f, 1));
			assertEquals(contextCalls, fake.contextCalls);
			assertEquals(0, fake.launchCalls);
		} finally {
			restoreStatics(saved);
		}
	}

	@Test
	void firBackendRejectsWorkAfterClose() throws Exception {
		Map<Field, Object> saved = snapshotStatics(CudaContext.class);
		resetStatics(CudaContext.class);
		try {
			FakeDriver fake = new FakeDriver();
			installFakeContext(fake);
			CudaFirBackend backend = new CudaFirBackend(1, 8, 4);
			assertEquals(5, fake.liveAllocations.size());
			backend.beginBlock(8);
			backend.process(0, new float[8], 0, 8, new float[8]);
			backend.close();
			assertTrue(fake.liveAllocations.isEmpty());
			int frees = fake.freeCalls;
			IllegalStateException error = assertThrows(
				IllegalStateException.class, backend::endBlock);
			assertEquals("CUDA backend is closed", error.getMessage());
			assertThrows(IllegalStateException.class,
				() -> backend.process(0, new float[8], 0, 8, new float[8]));
			backend.close();
			assertEquals(frees, fake.freeCalls);
			assertEquals(0, fake.launchCalls);
		} finally {
			restoreStatics(saved);
		}
	}

	private static void installFakeContext(FakeDriver fake) throws Exception {
		PointerByReference context = new PointerByReference();
		context.setValue(new Pointer(fake.nextPointer()));
		setStatic(CudaContext.class, "driver", fake);
		setStatic(CudaContext.class, "context", context);
		setStatic(CudaContext.class, "function",
			new Pointer(fake.nextPointer()));
		setStatic(CudaContext.class, "initialized", true);
		setStatic(CudaContext.class, "available", true);
	}

	private static Object staticField(Class<?> type, String name)
		throws Exception {
		Field field = type.getDeclaredField(name);
		field.setAccessible(true);
		return field.get(null);
	}

	private static void setStatic(Class<?> type, String name, Object value)
		throws Exception {
		Field field = type.getDeclaredField(name);
		field.setAccessible(true);
		field.set(null, value);
	}

	private static long instanceLong(Object target, String name)
		throws Exception {
		Field field = target.getClass().getDeclaredField(name);
		field.setAccessible(true);
		return field.getLong(target);
	}

	private static int instanceInt(Object target, String name)
		throws Exception {
		Field field = target.getClass().getDeclaredField(name);
		field.setAccessible(true);
		return field.getInt(target);
	}

	private static Map<Field, Object> snapshotStatics(Class<?> type)
		throws Exception {
		Map<Field, Object> values = new LinkedHashMap<>();
		for (Field field : type.getDeclaredFields()) {
			if (!Modifier.isStatic(field.getModifiers())
				|| Modifier.isFinal(field.getModifiers())) {
				continue;
			}
			field.setAccessible(true);
			values.put(field, field.get(null));
		}
		return values;
	}

	private static void restoreStatics(Map<Field, Object> values)
		throws Exception {
		for (Map.Entry<Field, Object> entry : values.entrySet()) {
			entry.getKey().set(null, entry.getValue());
		}
	}

	private static void resetStatics(Class<?> type) throws Exception {
		for (Field field : type.getDeclaredFields()) {
			if (!Modifier.isStatic(field.getModifiers())
				|| Modifier.isFinal(field.getModifiers())) {
				continue;
			}
			field.setAccessible(true);
			Class<?> kind = field.getType();
			if (kind == boolean.class) {
				field.setBoolean(null, false);
			} else if (kind == int.class) {
				field.setInt(null, 0);
			} else if (kind == long.class) {
				field.setLong(null, 0L);
			} else {
				field.set(null, null);
			}
		}
	}

	private static final class FakeDriver
		implements CudaContext.CudaDriver {
		private long next = 0x10000L;
		private final Set<Long> liveAllocations = new LinkedHashSet<>();
		private int allocCalls;
		private int freeCalls;
		private int failAllocAt = -1;
		private int contextsCreated;
		private int contextsDestroyed;
		private int modulesUnloaded;
		private int launchCalls;
		private int contextCalls;
		private long currentContext;
		private boolean failModuleGetFunction;

		private long nextPointer() {
			next += 0x1000L;
			return next;
		}

		@Override
		public int cuInit(int flags) {
			return 0;
		}

		@Override
		public int cuDeviceGetCount(IntByReference count) {
			count.setValue(1);
			return 0;
		}

		@Override
		public int cuDeviceGet(IntByReference device, int ordinal) {
			device.setValue(ordinal);
			return 0;
		}

		@Override
		public int cuDeviceGetName(Pointer name, int len, int device) {
			name.setString(0, "fake-cuda");
			return 0;
		}

		@Override
		public int cuDeviceGetAttribute(IntByReference value, int attribute,
										int device) {
			value.setValue(65536);
			return 0;
		}

		@Override
		public int cuCtxCreateV2(PointerByReference context, int flags,
								 int device) {
			contextCalls++;
			contextsCreated++;
			long pointer = nextPointer();
			currentContext = pointer;
			context.setValue(new Pointer(pointer));
			return 0;
		}

		@Override
		public int cuCtxDestroyV2(Pointer context) {
			contextCalls++;
			contextsDestroyed++;
			if (context != null
				&& currentContext == Pointer.nativeValue(context)) {
				currentContext = 0L;
			}
			return 0;
		}

		@Override
		public int cuCtxSetCurrent(Pointer context) {
			contextCalls++;
			currentContext = context == null ? 0L
				: Pointer.nativeValue(context);
			return 0;
		}

		@Override
		public int cuCtxSynchronize() {
			return 0;
		}

		@Override
		public int cuMemAllocV2(LongByReference devicePtr, long bytes) {
			allocCalls++;
			if (allocCalls == failAllocAt) {
				return 64;
			}
			long pointer = nextPointer();
			liveAllocations.add(pointer);
			devicePtr.setValue(pointer);
			return 0;
		}

		@Override
		public int cuMemFreeV2(long devicePtr) {
			freeCalls++;
			liveAllocations.remove(devicePtr);
			return 0;
		}

		@Override
		public int cuMemcpyHtoDV2(long dstDevice, Pointer srcHost,
								  long bytes) {
			return 0;
		}

		@Override
		public int cuMemcpyDtoHV2(Pointer dstHost, long srcDevice,
								  long bytes) {
			return 0;
		}

		@Override
		public int cuModuleLoadData(PointerByReference module,
									Pointer image) {
			module.setValue(new Pointer(nextPointer()));
			return 0;
		}

		@Override
		public int cuModuleUnload(Pointer module) {
			modulesUnloaded++;
			return 0;
		}

		@Override
		public int cuModuleGetFunction(PointerByReference function,
									   Pointer module, String name) {
			if (failModuleGetFunction) {
				return 65;
			}
			function.setValue(new Pointer(nextPointer()));
			return 0;
		}

		@Override
		public int cuLaunchKernel(Pointer function, int gridX, int gridY,
								  int gridZ, int blockX, int blockY,
								  int blockZ, int sharedMemBytes,
								  Pointer stream, Pointer kernelParams,
								  Pointer extra) {
			launchCalls++;
			return 0;
		}

		@Override
		public int cuFuncSetAttribute(Pointer function, int attribute,
									  int value) {
			return 0;
		}

		@Override
		public int cuGetErrorString(int error, PointerByReference message) {
			return 1;
		}
	}
}
