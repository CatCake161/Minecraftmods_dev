package com.example.cinema.client.media;

import com.example.cinema.block.entity.AvReceiverBlockEntity;
import com.example.cinema.Cinema;
import com.example.cinema.client.media.audio.debug.SourceDebugPoint;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.ChunkPos;

import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Client-side registry of receiver playback proxies.
 *
 * <p>Receivers are discovered from loaded chunks near the player and then kept
 * tracked until their block entity or chunk disappears. Each receiver owns its
 * own player, video texture and audio engine, so multiple receivers can play
 * independently.
 */
public final class AvReceiverPlaybackManager {
	private static final int SCAN_RADIUS_BLOCKS = 64;
	private static final int SYNC_INTERVAL_TICKS = 10;
	private static final Map<BlockPos, AvReceiverPlayback> playbacks = new HashMap<>();
	private static final AtomicInteger textureSequence = new AtomicInteger();
	private static volatile boolean sourceDebugEnabled;
	private static ClientLevel lastLevel;
	private static int tickCounter;

	private AvReceiverPlaybackManager() {
	}

	public static void tick(Minecraft client) {
		CinemaPlayer.tickCleanup();
		if (client.level == null || client.player == null) {
			closeAll();
			lastLevel = null;
			return;
		}
		if (client.level != lastLevel) {
			closeAll();
			lastLevel = client.level;
			tickCounter = 0;
		}
		if (++tickCounter % SYNC_INTERVAL_TICKS == 0) {
			scan(client.level, client.player.blockPosition());
		} else {
			// State changes such as seek/play/pause must be observed every tick;
			// waiting for the next full receiver scan adds up to 0.5 s of input
			// latency. The expensive chunk scan stays at the lower interval.
			syncTracked(client.level);
		}
	}

	public static AvReceiverPlayback playbackAt(BlockPos receiverPos) {
		return receiverPos == null ? null : playbacks.get(receiverPos);
	}

	/** Immutable snapshot of the currently tracked receiver proxies. */
	public static List<AvReceiverPlayback> playbacks() {
		return List.copyOf(playbacks.values());
	}

	public static boolean sourceDebugEnabled() {
		return sourceDebugEnabled;
	}

	public static void setSourceDebugEnabled(boolean enabled) {
		sourceDebugEnabled = enabled;
	}

	/** World-space audio sources from every active receiver, for debug rendering. */
	public static List<SourceDebugPoint> debugSources() {
		if (playbacks.isEmpty()) {
			return List.of();
		}
		List<SourceDebugPoint> points = new ArrayList<>();
		for (AvReceiverPlayback playback : playbacks.values()) {
			points.addAll(playback.debugSources());
		}
		return List.copyOf(points);
	}

	public static void presentFrames() {
		for (AvReceiverPlayback playback : playbacks.values()) {
			playback.presentFrame();
		}
	}

	public static void shutdown() {
		closeAll();
		lastLevel = null;
	}

	static ResourceLocation nextTextureId() {
		return Cinema.id("video_receiver_" + textureSequence.incrementAndGet());
	}

	private static void scan(ClientLevel level, BlockPos center) {
		Set<BlockPos> seen = new HashSet<>();
		ChunkPos centerChunk = new ChunkPos(center);
		int radiusChunks = (int) Math.ceil(SCAN_RADIUS_BLOCKS / 16.0);
		for (int chunkX = centerChunk.x - radiusChunks; chunkX <= centerChunk.x + radiusChunks; chunkX++) {
			for (int chunkZ = centerChunk.z - radiusChunks; chunkZ <= centerChunk.z + radiusChunks; chunkZ++) {
				LevelChunk chunk = level.getChunkSource().getChunkNow(chunkX, chunkZ);
				if (chunk == null) {
					continue;
				}
				for (BlockEntity blockEntity : chunk.getBlockEntities().values()) {
					if (blockEntity instanceof AvReceiverBlockEntity receiver) {
						seen.add(receiver.getBlockPos());
						sync(level, receiver);
					}
				}
			}
		}
		Iterator<Map.Entry<BlockPos, AvReceiverPlayback>> iterator = playbacks.entrySet().iterator();
		while (iterator.hasNext()) {
			Map.Entry<BlockPos, AvReceiverPlayback> entry = iterator.next();
			if (seen.contains(entry.getKey())) {
				continue;
			}
			BlockEntity blockEntity = level.getBlockEntity(entry.getKey());
			if (blockEntity instanceof AvReceiverBlockEntity receiver
				&& entry.getValue().sync(level, receiver)) {
				continue;
			}
			entry.getValue().close();
			iterator.remove();
		}
	}

	private static void sync(ClientLevel level, AvReceiverBlockEntity receiver) {
		BlockPos pos = receiver.getBlockPos();
		AvReceiverPlayback playback = playbacks.computeIfAbsent(pos, AvReceiverPlayback::new);
		if (!playback.sync(level, receiver)) {
			playback.close();
			playbacks.remove(pos);
		}
	}

	private static void syncTracked(ClientLevel level) {
		Iterator<Map.Entry<BlockPos, AvReceiverPlayback>> iterator = playbacks.entrySet().iterator();
		while (iterator.hasNext()) {
			Map.Entry<BlockPos, AvReceiverPlayback> entry = iterator.next();
			if (level.getBlockEntity(entry.getKey()) instanceof AvReceiverBlockEntity receiver) {
				if (!entry.getValue().sync(level, receiver)) {
					entry.getValue().close();
					iterator.remove();
				}
			} else {
				entry.getValue().close();
				iterator.remove();
			}
		}
	}

	private static void closeAll() {
		for (AvReceiverPlayback playback : playbacks.values()) {
			playback.close();
		}
		playbacks.clear();
	}
}
