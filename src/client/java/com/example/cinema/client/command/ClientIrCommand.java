package com.example.cinema.client.command;

import com.example.cinema.CinemaLog;
import com.example.cinema.client.media.AvReceiverPlayback;
import com.example.cinema.client.media.AvReceiverPlaybackManager;
import com.example.cinema.client.media.audio.ir.IrAcousticSnapshot;
import com.example.cinema.client.media.audio.ir.IrWavWriter;
import com.example.cinema.client.media.audio.ir.LoopbackIrEngine;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.world.phys.Vec3;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * {@code /cinema_ir [seconds]} and {@code /cinema_ir export} render the
 * listener-position impulse response through the same OpenAL Soft loopback and
 * write a mono 48 kHz 24-bit WAV. The export path uses the current R1 direct
 * RIR, R2 late matrix (including R4 bands/continuous tail) and R3 low RIR.
 *
 * <p>The measurement runs on a background thread, so no operating-system APO,
 * no audio hardware and no GPU is involved. The live receiver playback is not
 * touched: the loopback device is private and its context is restored when the
 * thread finishes.
 */
public final class ClientIrCommand {
	private static final DateTimeFormatter FILE_STAMP =
		DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
	private static final AtomicBoolean RUNNING = new AtomicBoolean();

	private ClientIrCommand() {
	}

	public static void register(CommandDispatcher<FabricClientCommandSource> dispatcher) {
		dispatcher.register(ClientCommandManager.literal("cinema_ir")
			.executes(context -> start(context.getSource(), 5.0))
			.then(ClientCommandManager.literal("export")
				.executes(context -> export(context.getSource())))
			.then(ClientCommandManager.literal("dump")
				.executes(context -> dump(context.getSource())))
			.then(ClientCommandManager.argument("seconds",
					DoubleArgumentType.doubleArg(1.0, 30.0))
				.executes(context -> start(context.getSource(),
					DoubleArgumentType.getDouble(context, "seconds")))));
	}

	private static int start(FabricClientCommandSource source, double seconds) {
		return start(source, seconds, "ir");
	}

	private static int start(FabricClientCommandSource source, double seconds,
							 String prefix) {
		if (!RUNNING.compareAndSet(false, true)) {
			source.sendError(Component.literal(
				"cinema_ir: a measurement is already running"));
			return 0;
		}
		boolean started = false;
		try {
			AvReceiverPlayback playback = nearestPlayback();
			if (playback == null) {
				source.sendError(Component.literal(
					"cinema_ir: no active receiver (start playback first)"));
				return 0;
			}
			IrAcousticSnapshot snapshot = playback.irSnapshot();
			if (snapshot == null) {
				source.sendError(Component.literal(
					"cinema_ir: receiver audio engine is not running"));
				return 0;
			}
			if (snapshot.directSourceCount() <= 0) {
				source.sendError(Component.literal(
					"cinema_ir: no speakers are wired to "
						+ playback.receiverPos().toShortString()));
				return 0;
			}
			if (snapshot.lateTaps().isEmpty()
				&& snapshot.reflections().isEmpty()
				&& snapshot.lateMatrix() == null
				&& snapshot.directRir() == null
				&& snapshot.lowRir() == null) {
				source.sendError(Component.literal(
					"cinema_ir: no reflection or late taps yet; wait a moment "
						+ "after playback starts"));
				return 0;
			}
			String receiver = playback.receiverPos().toShortString();
			CinemaLog.info(CinemaLog.AUDIO,
				"cinema_ir: paths direct={}, late={}, low={}",
				snapshot.directRir() != null ? "R1"
					: snapshot.filters().length > 0 ? "legacy" : "none",
				snapshot.lateMatrix() != null ? "R2" : "discrete",
				snapshot.lowRir() != null ? "R3" : "none");
			double duration = Math.max(1.0, Math.min(30.0, seconds));
			Minecraft client = Minecraft.getInstance();
			Thread worker = new Thread(
				() -> measure(client, source, snapshot, duration, receiver,
					prefix, playback),
				"cinema-ir-measure");
			worker.setDaemon(true);
			worker.start();
			started = true;
			source.sendFeedback(Component.literal(String.format(Locale.ROOT,
				"cinema_ir: %s %.1f s sweep for %s via loopback "
					+ "(no APO); this takes a few seconds",
				"ir-export".equals(prefix) ? "exporting" : "measuring",
				duration, receiver)));
			return 1;
		} catch (RuntimeException e) {
			CinemaLog.error(CinemaLog.AUDIO, "cinema_ir: could not start", e);
			source.sendError(Component.literal(
				"cinema_ir: could not start: " + e.getMessage()));
			return 0;
		} finally {
			if (!started) {
				RUNNING.set(false);
			}
		}
	}

	private static int export(FabricClientCommandSource source) {
		return start(source, 5.0, "ir-export");
	}

	private static int dump(FabricClientCommandSource source) {
		AvReceiverPlayback playback = nearestPlayback();
		if (playback == null) {
			source.sendError(Component.literal(
				"cinema_ir: no active receiver (start playback first)"));
			return 0;
		}
		String path = playback.dumpLateRir();
		if (path == null) {
			source.sendError(Component.literal(
				"cinema_ir: no late RIR bake yet; wait for the receiver "
					+ "to publish a late field"));
			return 0;
		}
		source.sendFeedback(Component.literal(
			"cinema_ir: dumped unified late taps -> " + path));
		return 1;
	}

	private static void measure(Minecraft client, FabricClientCommandSource source,
								IrAcousticSnapshot snapshot, double seconds,
								String receiver, String prefix,
								AvReceiverPlayback playback) {
		try {
			LoopbackIrEngine.Result result =
				LoopbackIrEngine.render(snapshot, seconds);
			Path folder = FabricLoader.getInstance().getGameDir()
				.resolve("cinema-ir");
			Path file = uniqueFile(folder, prefix);
			IrWavWriter.write24(file, result.ir(), result.sampleRate());
			String base = file.getFileName().toString()
				.replaceFirst("\\.wav$", "");
			java.nio.file.Path snapshotDir = folder.resolve("debug")
				.resolve(base);
			playback.dumpIrSnapshot(snapshot, snapshotDir);
			String summary = String.format(Locale.ROOT,
				"ir=%s samples=%d peak=%.1f dBFS (raw %.1f dBFS) "
					+ "decay60=%.2f s latency=%.1f ms sources=%d "
					+ "limiter=%s elapsed=%d ms%s",
				file, result.ir().length, -1.0,
				result.preNormalizePeakDbfs(), result.decay60Seconds(),
				result.peakSeconds() * 1_000.0, result.sources(),
				result.limiterEngaged() ? "engaged" : "idle",
				result.elapsedMillis(),
				result.note().isEmpty() ? "" : " (" + result.note() + ")");
			CinemaLog.info(CinemaLog.AUDIO,
				"cinema_ir: loopback (no APO) wrote {} (mono 48 kHz 24-bit) {}",
				file, summary);
			client.execute(() -> source.sendFeedback(Component.literal(
				"cinema_ir: loopback (no APO) -> " + file)));
			client.execute(() -> source.sendFeedback(Component.literal(
				String.format(Locale.ROOT,
					"cinema_ir: %s, %d samples, decay60=%.2f s, latency=%.1f ms, "
						+ "%d sources, limiter %s, %d ms",
					receiver, result.ir().length, result.decay60Seconds(),
					result.peakSeconds() * 1_000.0, result.sources(),
					result.limiterEngaged() ? "engaged" : "idle",
					result.elapsedMillis()))));
		} catch (LoopbackIrEngine.UnavailableException e) {
			CinemaLog.warn(CinemaLog.AUDIO,
				"cinema_ir: loopback (no APO) unavailable: {}", e.getMessage());
			client.execute(() -> source.sendError(Component.literal(
				"cinema_ir: loopback (no APO) unavailable: " + e.getMessage())));
		} catch (Throwable t) {
			CinemaLog.error(CinemaLog.AUDIO, "cinema_ir: measurement failed", t);
			client.execute(() -> source.sendError(Component.literal(
				"cinema_ir: measurement failed: " + t.getMessage())));
		} finally {
			RUNNING.set(false);
		}
	}

	private static Path uniqueFile(Path folder, String prefix) {
		String stamp = LocalDateTime.now().format(FILE_STAMP);
		String base = (prefix == null || prefix.isBlank() ? "ir" : prefix)
			+ "-" + stamp;
		Path file = folder.resolve(base + ".wav");
		int suffix = 2;
		while (Files.exists(file)) {
			file = folder.resolve(base + "-" + suffix + ".wav");
			suffix++;
		}
		return file;
	}

	/** Nearest tracked receiver to the local player, or {@code null}. */
	private static AvReceiverPlayback nearestPlayback() {
		List<AvReceiverPlayback> playbacks = AvReceiverPlaybackManager.playbacks();
		if (playbacks.isEmpty()) {
			return null;
		}
		Minecraft client = Minecraft.getInstance();
		Vec3 eye = client.player == null ? Vec3.ZERO
			: client.player.position();
		AvReceiverPlayback best = null;
		double bestDistance = Double.MAX_VALUE;
		for (AvReceiverPlayback playback : playbacks) {
			double distance = Vec3.atCenterOf(playback.receiverPos())
				.distanceToSqr(eye);
			if (distance < bestDistance) {
				bestDistance = distance;
				best = playback;
			}
		}
		return best;
	}
}
