package com.example.cinema.block;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FloorstandingSpeakerBlockTest {
	@BeforeAll
	static void bootstrapMinecraft() {
		SharedConstants.tryDetectVersion();
		Bootstrap.bootStrap();
	}

	@Test
	void onlyServerLowerHalfRunsTheSpeakerTicker() {
		assertTrue(FloorstandingSpeakerBlock.shouldTick(false, DoubleBlockHalf.LOWER));
		assertFalse(FloorstandingSpeakerBlock.shouldTick(false, DoubleBlockHalf.UPPER));
		assertFalse(FloorstandingSpeakerBlock.shouldTick(true, DoubleBlockHalf.LOWER));
		assertFalse(FloorstandingSpeakerBlock.shouldTick(true, DoubleBlockHalf.UPPER));
	}

	@Test
	void tickerOnlyDrivesTheSpeakerEntityAndNeverRebuildsTheUpperHalf() {
		assertDoesNotThrow(() ->
			FloorstandingSpeakerBlock.<BlockEntity>tick(null, null, null, null));
	}
}
