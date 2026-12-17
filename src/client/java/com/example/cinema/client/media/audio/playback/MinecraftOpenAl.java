package com.example.cinema.client.media.audio.playback;

import com.example.cinema.client.mixin.LibraryAccessor;
import com.example.cinema.client.mixin.SoundEngineAccessor;
import com.example.cinema.client.mixin.SoundManagerAccessor;
import com.mojang.blaze3d.audio.Library;
import net.minecraft.client.Minecraft;
import net.minecraft.client.sounds.SoundEngine;

/**
 * Publishes the OpenAL device that Minecraft's SoundEngine owns. Minecraft
 * objects are only touched from the client thread via {@link #refresh()};
 * audio threads read the immutable snapshot instead.
 */
public final class MinecraftOpenAl {
	private static final OpenAlDeviceTracker TRACKER = new OpenAlDeviceTracker();

	private MinecraftOpenAl() {
	}

	/** Captures the current Minecraft OpenAL device on the client thread. */
	public static void refresh() {
		Minecraft minecraft = Minecraft.getInstance();
		if (minecraft == null) {
			TRACKER.update(0L, null);
			return;
		}
		SoundManagerAccessor soundManager =
			(SoundManagerAccessor) minecraft.getSoundManager();
		if (soundManager == null) {
			TRACKER.update(0L, null);
			return;
		}
		SoundEngine soundEngine = soundManager.cinema$getSoundEngine();
		if (soundEngine == null) {
			TRACKER.update(0L, null);
			return;
		}
		Library library = ((SoundEngineAccessor) soundEngine).cinema$getLibrary();
		if (library == null) {
			TRACKER.update(0L, null);
			return;
		}
		TRACKER.update(((LibraryAccessor) library).cinema$getCurrentDevice(),
			library);
	}

	/** Latest published device snapshot; safe from any thread. */
	public static OpenAlDeviceSnapshot snapshot() {
		return TRACKER.snapshot();
	}

	/** Latest published raw device handle, or {@code 0} when unavailable. */
	public static long device() {
		return snapshot().device();
	}
}
