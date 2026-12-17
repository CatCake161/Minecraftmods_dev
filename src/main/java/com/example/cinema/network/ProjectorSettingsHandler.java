package com.example.cinema.network;

import com.example.cinema.block.entity.ProjectorBlockEntity;
import com.example.cinema.item.RemoteBinding;
import com.example.cinema.item.RemoteControlAccess;
import com.example.cinema.util.CinemaValidation;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.entity.BlockEntity;

/** Validates the projector GUI snapshot and applies it to the block entity. */
public final class ProjectorSettingsHandler {
	private static final double MAX_CONTROL_DISTANCE = 16.0;

	private ProjectorSettingsHandler() {
	}

	public static void handle(ProjectorSettingsPayload payload, ServerPlayNetworking.Context context) {
		ServerPlayer player = context.player();
		ServerLevel level = player.serverLevel();
		BlockPos pos = payload.projectorPos();
		boolean near = player.blockPosition().distSqr(pos)
			<= MAX_CONTROL_DISTANCE * MAX_CONTROL_DISTANCE;
		if (!level.isLoaded(pos)
			|| (!near && !RemoteControlAccess.canControl(player, pos,
				RemoteBinding.Kind.PROJECTOR)
				&& !RemoteControlAccess.canAccessLinkedProjector(player, pos))) {
			error(player, "Projector is out of range");
			return;
		}
		BlockEntity blockEntity = level.getBlockEntity(pos);
		if (!(blockEntity instanceof ProjectorBlockEntity projector)) {
			error(player, "No projector at " + pos.toShortString());
			return;
		}
		if (!valid(payload)) {
			error(player, "Invalid projector settings");
			return;
		}
		projector.applySettings(payload.throwRatio(), payload.focusDistance(),
			payload.keystoneVerticalDegrees(), payload.keystoneHorizontalDegrees(),
			payload.brightness(), payload.ambientWash(), payload.powered(),
			payload.simFocus(), payload.simKeystone(),
			payload.simWash(), payload.simWarmup());
	}

	private static boolean valid(ProjectorSettingsPayload payload) {
		return validValues(payload.throwRatio(), payload.focusDistance(),
			payload.keystoneVerticalDegrees(), payload.keystoneHorizontalDegrees(),
			payload.brightness(), payload.ambientWash());
	}

	static boolean validValues(double throwRatio, double focusDistance,
							   double keystoneVerticalDegrees, double keystoneHorizontalDegrees,
							   double brightness, double ambientWash) {
		return (throwRatio == -1.0
				|| CinemaValidation.inRange(throwRatio,
					ProjectorBlockEntity.MIN_THROW_RATIO, ProjectorBlockEntity.MAX_THROW_RATIO))
			&& (focusDistance == -1.0
				|| CinemaValidation.inRange(focusDistance,
					ProjectorBlockEntity.MIN_FOCUS_DISTANCE, ProjectorBlockEntity.MAX_FOCUS_DISTANCE))
			&& CinemaValidation.inRange(keystoneVerticalDegrees,
				ProjectorBlockEntity.MIN_KEYSTONE_DEGREES, ProjectorBlockEntity.MAX_KEYSTONE_DEGREES)
			&& CinemaValidation.inRange(keystoneHorizontalDegrees,
				ProjectorBlockEntity.MIN_KEYSTONE_DEGREES, ProjectorBlockEntity.MAX_KEYSTONE_DEGREES)
			&& CinemaValidation.inRange(brightness,
				ProjectorBlockEntity.MIN_BRIGHTNESS, ProjectorBlockEntity.MAX_BRIGHTNESS)
			&& CinemaValidation.inRange(ambientWash,
				ProjectorBlockEntity.MIN_AMBIENT_WASH, ProjectorBlockEntity.MAX_AMBIENT_WASH);
	}

	private static void error(ServerPlayer player, String message) {
		player.displayClientMessage(Component.literal(message), false);
	}
}
