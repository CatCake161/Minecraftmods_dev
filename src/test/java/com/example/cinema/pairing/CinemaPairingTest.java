package com.example.cinema.pairing;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CinemaPairingTest {
	@Test
	void unloadedPreviousScreenOwnerCannotBeStolen() {
		assertFalse(CinemaPairing.canReclaimScreen(false, false));
		assertFalse(CinemaPairing.canReclaimScreen(false, true));
		assertFalse(CinemaPairing.canReclaimScreen(true, true));
		assertTrue(CinemaPairing.canReclaimScreen(true, false));
	}
}
