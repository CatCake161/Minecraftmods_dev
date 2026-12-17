package com.example.cinema.client.media.audio.acoustics.scene;

import com.example.cinema.block.entity.SpeakerBlockEntity;
import com.example.cinema.block.entity.SpeakerType;
import com.example.cinema.client.media.audio.speaker.SpeakerDataAssignments;
import com.example.cinema.client.media.audio.speaker.SpeakerDataRegistry;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Scans loaded speakers near the listener for the canonical scene truth. */
public final class SpeakerScanner {
	private static final double SPEAKER_RADIUS = 48.0;

	private SpeakerScanner() {
	}

	public static List<AcousticSpeaker> scan(Level level, Vec3 listener) {
		List<AcousticSpeaker> speakers = new ArrayList<>();
		BlockPos centerPos = BlockPos.containing(listener);
		int centerChunkX = centerPos.getX() >> 4;
		int centerChunkZ = centerPos.getZ() >> 4;
		int chunkRadius = (int) Math.ceil(SPEAKER_RADIUS / 16.0);
		double radiusSqr = SPEAKER_RADIUS * SPEAKER_RADIUS;
		for (int cx = centerChunkX - chunkRadius; cx <= centerChunkX + chunkRadius; cx++) {
			for (int cz = centerChunkZ - chunkRadius; cz <= centerChunkZ + chunkRadius; cz++) {
				ChunkAccess chunk = level.getChunkSource().getChunkNow(cx, cz);
				if (!(chunk instanceof LevelChunk levelChunk)) {
					continue;
				}
				for (BlockEntity blockEntity : levelChunk.getBlockEntities().values()) {
					if (!(blockEntity instanceof SpeakerBlockEntity speaker)) {
						continue;
					}
					BlockPos pos = speaker.getBlockPos();
					if (Vec3.atCenterOf(pos).distanceToSqr(listener) > radiusSqr) {
						continue;
					}
					SpeakerType type = speaker.type();
					Vec3 forward = speaker.acousticForward();
					Vec3 position = speaker.acousticFrontPosition();
					speakers.add(new AcousticSpeaker(pos, speaker.role(), type,
						position, forward, speaker.acousticYawDegrees(),
						speaker.levelDb(), profileId(speaker), settings(speaker)));
				}
			}
		}
		speakers.sort(Comparator.comparingInt(speaker -> speaker.role().ordinal()));
		return List.copyOf(speakers);
	}

	private static String profileId(SpeakerBlockEntity speaker) {
		try {
			return SpeakerDataAssignments.settingsFor(speaker).profileId();
		} catch (Throwable t) {
			return "";
		}
	}

	private static SpeakerDataRegistry.SpeakerSettings settings(
		SpeakerBlockEntity speaker) {
		try {
			return SpeakerDataAssignments.settingsFor(speaker);
		} catch (Throwable t) {
			return null;
		}
	}
}
