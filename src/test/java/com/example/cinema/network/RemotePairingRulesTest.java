package com.example.cinema.network;

import com.example.cinema.item.RemoteBinding;
import com.example.cinema.network.RemotePairingListPayload.TargetKind;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RemotePairingRulesTest {
	@Test
	void compatibilityAllowsOnlySupportedAnchorTargetPairs() {
		assertTrue(RemotePairingHandler.compatible(RemoteBinding.Kind.RECEIVER,
			TargetKind.PROJECTOR));
		assertTrue(RemotePairingHandler.compatible(RemoteBinding.Kind.RECEIVER,
			TargetKind.SPEAKER));
		assertFalse(RemotePairingHandler.compatible(RemoteBinding.Kind.RECEIVER,
			TargetKind.SCREEN));

		assertTrue(RemotePairingHandler.compatible(RemoteBinding.Kind.PROJECTOR,
			TargetKind.SCREEN));
		assertFalse(RemotePairingHandler.compatible(RemoteBinding.Kind.PROJECTOR,
			TargetKind.PROJECTOR));
		assertFalse(RemotePairingHandler.compatible(RemoteBinding.Kind.PROJECTOR,
			TargetKind.SPEAKER));

		assertFalse(RemotePairingHandler.compatible(null, TargetKind.PROJECTOR));
		assertFalse(RemotePairingHandler.compatible(RemoteBinding.Kind.RECEIVER, null));
	}

	@Test
	void declaredTargetKindMustMatchActualTargetDevice() {
		assertTrue(RemotePairingHandler.matchesTargetKind(TargetKind.PROJECTOR,
			TargetKind.PROJECTOR));
		assertTrue(RemotePairingHandler.matchesTargetKind(TargetKind.SPEAKER,
			TargetKind.SPEAKER));
		assertTrue(RemotePairingHandler.matchesTargetKind(TargetKind.SCREEN,
			TargetKind.SCREEN));
		assertFalse(RemotePairingHandler.matchesTargetKind(TargetKind.PROJECTOR,
			TargetKind.SPEAKER));
		assertFalse(RemotePairingHandler.matchesTargetKind(TargetKind.SCREEN,
			TargetKind.PROJECTOR));
		assertFalse(RemotePairingHandler.matchesTargetKind(null, TargetKind.PROJECTOR));
		assertFalse(RemotePairingHandler.matchesTargetKind(TargetKind.PROJECTOR, null));
		assertFalse(RemotePairingHandler.matchesTargetKind(null, null));
	}

	@Test
	void actionRequiresBothCompatibleAnchorAndMatchingRealTarget() {
		assertTrue(RemotePairingHandler.actionAllowed(RemoteBinding.Kind.RECEIVER,
			TargetKind.PROJECTOR, TargetKind.PROJECTOR));
		assertTrue(RemotePairingHandler.actionAllowed(RemoteBinding.Kind.RECEIVER,
			TargetKind.SPEAKER, TargetKind.SPEAKER));
		assertTrue(RemotePairingHandler.actionAllowed(RemoteBinding.Kind.PROJECTOR,
			TargetKind.SCREEN, TargetKind.SCREEN));

		assertFalse(RemotePairingHandler.actionAllowed(RemoteBinding.Kind.RECEIVER,
			TargetKind.PROJECTOR, TargetKind.SPEAKER));
		assertFalse(RemotePairingHandler.actionAllowed(RemoteBinding.Kind.RECEIVER,
			TargetKind.SPEAKER, TargetKind.PROJECTOR));
		assertFalse(RemotePairingHandler.actionAllowed(RemoteBinding.Kind.RECEIVER,
			TargetKind.SCREEN, TargetKind.SCREEN));
		assertFalse(RemotePairingHandler.actionAllowed(RemoteBinding.Kind.PROJECTOR,
			TargetKind.SCREEN, TargetKind.PROJECTOR));
		assertFalse(RemotePairingHandler.actionAllowed(RemoteBinding.Kind.PROJECTOR,
			TargetKind.PROJECTOR, TargetKind.PROJECTOR));
		assertFalse(RemotePairingHandler.actionAllowed(null, TargetKind.SCREEN,
			TargetKind.SCREEN));
	}
}
