package com.example.cinema.client.command;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClientReceiverCommandTest {
	@Test
	void acceptsOnlyFiniteSquaredDistancesWithinSixteenBlocks() {
		assertTrue(ClientReceiverCommand.withinSearchRadius(0.0));
		assertTrue(ClientReceiverCommand.withinSearchRadius(1.0));
		assertTrue(ClientReceiverCommand.withinSearchRadius(255.999));
		assertTrue(ClientReceiverCommand.withinSearchRadius(256.0));
		assertFalse(ClientReceiverCommand.withinSearchRadius(
			Math.nextUp(256.0)));
		assertFalse(ClientReceiverCommand.withinSearchRadius(289.0));
		assertFalse(ClientReceiverCommand.withinSearchRadius(
			Double.MAX_VALUE));
	}

	@Test
	void rejectsInvalidSquaredDistances() {
		assertFalse(ClientReceiverCommand.withinSearchRadius(-1.0));
		assertFalse(ClientReceiverCommand.withinSearchRadius(
			Double.NEGATIVE_INFINITY));
		assertFalse(ClientReceiverCommand.withinSearchRadius(
			Double.POSITIVE_INFINITY));
		assertFalse(ClientReceiverCommand.withinSearchRadius(Double.NaN));
	}

	@Test
	void reportsTheSameSixteenBlockRadiusAsTheSearch() {
		assertEquals("No AV receiver within 16 blocks",
			ClientReceiverCommand.noReceiverMessage());
	}
}
