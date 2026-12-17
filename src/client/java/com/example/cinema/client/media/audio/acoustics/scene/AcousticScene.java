package com.example.cinema.client.media.audio.acoustics.scene;

import com.example.cinema.CinemaLog;
import com.example.cinema.client.media.audio.acoustics.truth.AcousticSceneTruth;
import com.example.cinema.client.media.audio.acoustics.truth.AcousticSceneTruthBuilder;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.phys.Vec3;

import java.util.List;

/**
 * Canonical client-side acoustic scene publisher. The scene is built once from
 * the loaded world around the listener and exposed as an immutable
 * {@link AcousticSceneTruth}; legacy room detection is no longer involved.
 */
public final class AcousticScene {
	private static final int MIN_UPDATE_INTERVAL_TICKS = 4;
	private static final int IDLE_UPDATE_INTERVAL_TICKS = 20;
	private static final double MOVE_THRESHOLD_SQR = 0.25 * 0.25;
	private static final double LOOK_DOT_THRESHOLD = 0.996;
	private static final Vec3 DEFAULT_LOOK = new Vec3(0.0, 0.0, -1.0);
	private static final Vec3 DEFAULT_UP = new Vec3(0.0, 1.0, 0.0);

	private static volatile AcousticSceneTruth truth;
	private static long lastGameTime;
	private static Vec3 lastEye = Vec3.ZERO;
	private static Vec3 lastLook = DEFAULT_LOOK;
	private static long version;
	private static String lastError = "";

	public static void tick(Minecraft client) {
		ClientLevel level = client.level;
		LocalPlayer player = client.player;
		if (level == null || player == null) {
			invalidate();
			return;
		}
		long now = level.getGameTime();
		Vec3 eye = player.getEyePosition();
		Vec3 look = normalizedLook(player.getLookAngle());
		AcousticSceneTruth current = truth;
		int interval = current == null ? 0
			: (eye.distanceToSqr(lastEye) > MOVE_THRESHOLD_SQR
				|| look.dot(lastLook) < LOOK_DOT_THRESHOLD
				? MIN_UPDATE_INTERVAL_TICKS : IDLE_UPDATE_INTERVAL_TICKS);
		if (current != null && now - lastGameTime < interval) {
			return;
		}
		version++;
		try {
			AcousticListener listener = new AcousticListener(eye, look,
				DEFAULT_UP);
			List<AcousticSpeaker> speakers = SpeakerScanner.scan(level, eye);
			truth = AcousticSceneTruthBuilder.fromWorld(level, listener, speakers,
				AcousticSceneTruthBuilder.DEFAULT_MARGIN, version);
			lastError = "";
			lastGameTime = now;
			lastEye = eye;
			lastLook = look;
		} catch (Throwable t) {
			truth = null;
			String message = t.getMessage() == null ? t.toString() : t.getMessage();
			if (!message.equals(lastError)) {
				lastError = message;
				CinemaLog.warn(CinemaLog.AUDIO, "room detection failed: {}", message);
			}
		}
	}

	public static AcousticSceneTruth refresh(Minecraft client) {
		ClientLevel level = client.level;
		LocalPlayer player = client.player;
		if (level == null || player == null) {
			invalidate();
			return null;
		}
		long now = level.getGameTime();
		Vec3 eye = player.getEyePosition();
		Vec3 look = normalizedLook(player.getLookAngle());
		version++;
		try {
			AcousticListener listener = new AcousticListener(eye, look,
				DEFAULT_UP);
			List<AcousticSpeaker> speakers = SpeakerScanner.scan(level, eye);
			truth = AcousticSceneTruthBuilder.fromWorld(level, listener, speakers,
				AcousticSceneTruthBuilder.DEFAULT_MARGIN, version);
			lastError = "";
			lastGameTime = now;
			lastEye = eye;
			lastLook = look;
			return truth;
		} catch (Throwable t) {
			truth = null;
			String message = t.getMessage() == null ? t.toString() : t.getMessage();
			if (!message.equals(lastError)) {
				lastError = message;
				CinemaLog.warn(CinemaLog.AUDIO, "room detection failed: {}", message);
			}
			return null;
		}
	}

	private static Vec3 normalizedLook(Vec3 look) {
		if (look == null || look.lengthSqr() < 1.0e-12) {
			return DEFAULT_LOOK;
		}
		return look.normalize();
	}

	public static AcousticSceneTruth truth() {
		return truth;
	}

	public static void invalidate() {
		truth = null;
		lastGameTime = 0L;
		lastEye = Vec3.ZERO;
		lastLook = DEFAULT_LOOK;
		lastError = "";
	}
}
