package com.example.cinema.block.entity;

import net.minecraft.core.Direction;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ScreenBlockEntityTest {
	@Test
	void screenConnectionStaysInTheFacingPlane() {
		assertTrue(ScreenBlockEntity.isSamePlaneStep(Direction.NORTH, Direction.WEST));
		assertTrue(ScreenBlockEntity.isSamePlaneStep(Direction.NORTH, Direction.EAST));
		assertTrue(ScreenBlockEntity.isSamePlaneStep(Direction.NORTH, Direction.UP));
		assertTrue(ScreenBlockEntity.isSamePlaneStep(Direction.NORTH, Direction.DOWN));
		assertFalse(ScreenBlockEntity.isSamePlaneStep(Direction.NORTH, Direction.NORTH));
		assertFalse(ScreenBlockEntity.isSamePlaneStep(Direction.NORTH, Direction.SOUTH));

		assertTrue(ScreenBlockEntity.isSamePlaneStep(Direction.EAST, Direction.NORTH));
		assertTrue(ScreenBlockEntity.isSamePlaneStep(Direction.EAST, Direction.UP));
		assertFalse(ScreenBlockEntity.isSamePlaneStep(Direction.EAST, Direction.EAST));
		assertFalse(ScreenBlockEntity.isSamePlaneStep(Direction.EAST, Direction.WEST));
	}
}
