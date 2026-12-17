package com.example.cinema.network;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NetworkValidationRulesTest {
	@Test
	void receiverSeekVolumeMuteAndMetadataRulesRejectInvalidValues() {
		assertTrue(AvReceiverControlHandler.validSeek(0.0));
		assertTrue(AvReceiverControlHandler.validSeek(123.5));
		assertFalse(AvReceiverControlHandler.validSeek(-0.1));
		assertFalse(AvReceiverControlHandler.validSeek(Double.NaN));
		assertFalse(AvReceiverControlHandler.validSeek(Double.POSITIVE_INFINITY));

		assertTrue(AvReceiverControlHandler.validVolumeDb(-60.0));
		assertTrue(AvReceiverControlHandler.validVolumeDb(0.0));
		assertTrue(AvReceiverControlHandler.validVolumeDb(18.0));
		assertFalse(AvReceiverControlHandler.validVolumeDb(-60.1));
		assertFalse(AvReceiverControlHandler.validVolumeDb(18.1));
		assertFalse(AvReceiverControlHandler.validVolumeDb(Double.NaN));
		assertFalse(AvReceiverControlHandler.validVolumeDb(Double.NEGATIVE_INFINITY));

		assertTrue(AvReceiverControlHandler.validMute(0.0));
		assertTrue(AvReceiverControlHandler.validMute(0.5));
		assertTrue(AvReceiverControlHandler.validMute(1.0));
		assertFalse(AvReceiverControlHandler.validMute(-0.1));
		assertFalse(AvReceiverControlHandler.validMute(1.1));
		assertFalse(AvReceiverControlHandler.validMute(Double.NaN));

		assertTrue(AvReceiverControlHandler.validMediaMetadata(0L, 0.0));
		assertTrue(AvReceiverControlHandler.validMediaMetadata(1024L, 3600.0));
		assertTrue(AvReceiverControlHandler.validMediaMetadata(Long.MAX_VALUE, 1e9));
		assertFalse(AvReceiverControlHandler.validMediaMetadata(-1L, 1.0));
		assertFalse(AvReceiverControlHandler.validMediaMetadata(1L, -0.1));
		assertFalse(AvReceiverControlHandler.validMediaMetadata(1L, Double.NaN));
		assertFalse(AvReceiverControlHandler.validMediaMetadata(1L, Double.POSITIVE_INFINITY));
	}

	@Test
	void speakerLevelAndProjectorSettingsRulesUseSharedBounds() {
		assertTrue(SpeakerLevelHandler.validLevel(-60.0));
		assertTrue(SpeakerLevelHandler.validLevel(0.0));
		assertTrue(SpeakerLevelHandler.validLevel(12.0));
		assertFalse(SpeakerLevelHandler.validLevel(-60.1));
		assertFalse(SpeakerLevelHandler.validLevel(12.1));
		assertFalse(SpeakerLevelHandler.validLevel(Double.NaN));
		assertFalse(SpeakerLevelHandler.validLevel(Double.POSITIVE_INFINITY));

		assertTrue(ProjectorSettingsHandler.validValues(1.75, -1.0, -30.0, 30.0, 1.0, 0.0));
		assertTrue(ProjectorSettingsHandler.validValues(-1.0, 10.0, 0.0, 0.0, 0.01, 1.0));
		assertFalse(ProjectorSettingsHandler.validValues(Double.NaN, -1.0, 0.0, 0.0, 1.0, 0.5));
		assertFalse(ProjectorSettingsHandler.validValues(4.1, -1.0, 0.0, 0.0, 1.0, 0.5));
		assertFalse(ProjectorSettingsHandler.validValues(1.75, Double.POSITIVE_INFINITY,
			0.0, 0.0, 1.0, 0.5));
		assertFalse(ProjectorSettingsHandler.validValues(1.75, -1.0, 30.1, 0.0, 1.0, 0.5));
		assertFalse(ProjectorSettingsHandler.validValues(1.75, -1.0, 0.0,
			Double.NEGATIVE_INFINITY, 1.0, 0.5));
		assertFalse(ProjectorSettingsHandler.validValues(1.75, -1.0, 0.0, 0.0, 0.0, 0.5));
		assertFalse(ProjectorSettingsHandler.validValues(1.75, -1.0, 0.0, 0.0, 1.0, -0.1));
	}
}
