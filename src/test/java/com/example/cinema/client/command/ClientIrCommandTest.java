package com.example.cinema.client.command;

import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.network.chat.Component;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClientIrCommandTest {
	@Test
	void validationFailureReleasesRunningGuard() throws Exception {
		Field runningField = ClientIrCommand.class.getDeclaredField("RUNNING");
		runningField.setAccessible(true);
		AtomicBoolean running = (AtomicBoolean) runningField.get(null);
		running.set(false);
		try {
			AtomicReference<String> error = new AtomicReference<>();
			FabricClientCommandSource source = source(error);
			Method start = ClientIrCommand.class.getDeclaredMethod("start",
				FabricClientCommandSource.class, double.class, String.class);
			start.setAccessible(true);

			assertEquals(0, (int) start.invoke(null, source, 5.0, "ir"));
			assertTrue(error.get() != null && error.get().contains("no active receiver"),
				"first call should fail validation: " + error.get());
			assertFalse(running.get(), "early validation failure must release RUNNING");

			error.set(null);
			assertEquals(0, (int) start.invoke(null, source, 5.0, "ir"));
			assertTrue(error.get() != null && error.get().contains("no active receiver"),
				"second call must validate again instead of saying already running: "
					+ error.get());
			assertFalse(running.get());
		} finally {
			running.set(false);
		}
	}

	private static FabricClientCommandSource source(AtomicReference<String> error) {
		return (FabricClientCommandSource) Proxy.newProxyInstance(
			FabricClientCommandSource.class.getClassLoader(),
			new Class<?>[]{FabricClientCommandSource.class},
			(proxy, method, args) -> {
				if ("sendError".equals(method.getName())) {
					error.set(((Component) args[0]).getString());
					return null;
				}
				if ("sendFeedback".equals(method.getName())) {
					return null;
				}
				return defaultValue(method.getReturnType());
			});
	}

	private static Object defaultValue(Class<?> type) {
		if (!type.isPrimitive()) {
			return null;
		}
		if (type == boolean.class) {
			return false;
		}
		if (type == char.class) {
			return '\0';
		}
		if (type == byte.class) {
			return (byte) 0;
		}
		if (type == short.class) {
			return (short) 0;
		}
		if (type == int.class) {
			return 0;
		}
		if (type == long.class) {
			return 0L;
		}
		if (type == float.class) {
			return 0.0f;
		}
		return 0.0;
	}
}
