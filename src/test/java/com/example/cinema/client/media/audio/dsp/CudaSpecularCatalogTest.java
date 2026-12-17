package com.example.cinema.client.media.audio.dsp;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pure host-catalog contract tests; they do not require CUDA.
 */
class CudaSpecularCatalogTest {
	@Test
	void catalogStartsAtKernelMinimumOrderAndIsOrderMajor() throws Exception {
		assertEquals(2, CudaSpecularSolver.MIN_ORDER,
			"host catalog must match rt_specular kernel order >= 2");

		Object catalog = buildCatalog(6,
			CudaSpecularSolver.DEFAULT_SEQUENCE_LIMIT,
			CudaSpecularSolver.MAX_ORDER);
		int size = size(catalog);
		int[] orders = orders(catalog);

		assertEquals(180, size, "30 order-2 + 150 order-3 sequences");
		int order2 = 0;
		int order3 = 0;
		for (int i = 0; i < size; i++) {
			assertTrue(orders[i] >= CudaSpecularSolver.MIN_ORDER,
				"row " + i + " order " + orders[i]);
			if (orders[i] == 2) {
				order2++;
				assertTrue(i < 30, "order-2 rows must form the prefix");
			} else if (orders[i] == 3) {
				order3++;
				assertTrue(i >= 30, "order-3 rows must follow order 2");
			}
		}
		assertEquals(30, order2);
		assertEquals(150, order3);
		assertFalse(truncated(catalog));
	}

	@Test
	void sequenceCapTruncatesAtMinimumOrder() throws Exception {
		Object catalog = buildCatalog(6, 20, CudaSpecularSolver.MAX_ORDER);

		assertEquals(20, size(catalog));
		assertTrue(truncated(catalog));
		String warning = warning(catalog);
		assertTrue(warning.contains("sequence cap 20"), warning);
		assertTrue(warning.contains("order 2"), warning);
		int[] orders = orders(catalog);
		for (int i = 0; i < size(catalog); i++) {
			assertEquals(2, orders[i], "row " + i);
		}
	}

	private static Object buildCatalog(int planeCount, int limit, int maxOrder)
		throws Exception {
		Method method = CudaSpecularSolver.class.getDeclaredMethod(
			"buildCatalog", int.class, int.class, int.class);
		method.setAccessible(true);
		return method.invoke(null, planeCount, limit, maxOrder);
	}

	private static int[] orders(Object catalog) throws Exception {
		return (int[]) field(catalog, "orders");
	}

	private static int size(Object catalog) throws Exception {
		return (Integer) field(catalog, "size");
	}

	private static boolean truncated(Object catalog) throws Exception {
		return (Boolean) field(catalog, "truncated");
	}

	private static String warning(Object catalog) throws Exception {
		return (String) field(catalog, "warning");
	}

	private static Object field(Object target, String name) throws Exception {
		Field field = target.getClass().getDeclaredField(name);
		field.setAccessible(true);
		return field.get(target);
	}
}
