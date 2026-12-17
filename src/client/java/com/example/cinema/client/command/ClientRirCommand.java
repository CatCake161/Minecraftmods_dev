package com.example.cinema.client.command;

import com.example.cinema.CinemaLog;
import com.example.cinema.client.config.CinemaClientConfig;
import com.example.cinema.client.media.AvReceiverPlayback;
import com.example.cinema.client.media.AvReceiverPlaybackManager;
import com.example.cinema.client.media.audio.ir.IrAcousticSnapshot;
import com.example.cinema.client.media.audio.ir.LoopbackIrEngine;
import com.example.cinema.client.media.audio.playback.CinemaAudioEngine;
import com.example.cinema.client.media.audio.acoustics.scene.AcousticScene;
import com.example.cinema.client.media.audio.acoustics.truth.AcousticSceneAnalysis;
import com.example.cinema.client.media.audio.acoustics.truth.AcousticSceneTruth;
import com.example.cinema.client.media.audio.rir.ArdBoxPlan;
import com.example.cinema.client.media.audio.rir.ArdBoxSceneBuilder;
import com.example.cinema.client.media.audio.rir.ArdMultiBoxWaveRirSolver;
import com.example.cinema.client.media.audio.rir.ArdWaveRirSolver;
import com.example.cinema.client.media.audio.rir.LowRirDebugStore;
import com.example.cinema.client.media.audio.rir.LowRirSet;
import com.example.cinema.client.media.audio.rir.RirOptions;
import com.example.cinema.client.media.audio.rir.RirRequest;
import com.example.cinema.client.media.audio.rir.SpatialRir;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.world.phys.Vec3;

import java.util.List;
import java.util.Locale;

/**
 * Debug command for the R1 continuous-RIR direct path.
 *
 * <pre>
 * /cinema_rir            status
 * /cinema_rir status     status
 * /cinema_rir on|off     runtime toggle (next audio block)
 * /cinema_rir reset      clear convolution history
 * </pre>
 *
 * <p>The toggle only replaces the direct per-speaker FIR. Reflections and the
 * late bus are controlled independently; late RIR is enabled by default.
 */
public final class ClientRirCommand {
	private ClientRirCommand() {
	}

	public static void register(CommandDispatcher<FabricClientCommandSource> dispatcher) {
		dispatcher.register(ClientCommandManager.literal("cinema_rir")
			.executes(context -> status(context.getSource()))
			.then(ClientCommandManager.literal("status")
				.executes(context -> status(context.getSource())))
			.then(ClientCommandManager.literal("info")
				.executes(context -> status(context.getSource())))
			.then(ClientCommandManager.literal("on")
				.executes(context -> setEnabled(context.getSource(), true)))
			.then(ClientCommandManager.literal("off")
				.executes(context -> setEnabled(context.getSource(), false)))
			.then(ClientCommandManager.literal("reset")
				.executes(context -> reset(context.getSource())))
			.then(ClientCommandManager.literal("late")
				.executes(context -> lateStatus(context.getSource()))
				.then(ClientCommandManager.literal("on")
					.executes(context -> setLate(context.getSource(), true)))
				.then(ClientCommandManager.literal("off")
					.executes(context -> setLate(context.getSource(), false))))
			.then(ClientCommandManager.literal("diffraction")
				.executes(context -> diffractionStatus(context.getSource()))
				.then(ClientCommandManager.literal("on")
					.executes(context -> setDiffraction(context.getSource(),
						true)))
				.then(ClientCommandManager.literal("off")
					.executes(context -> setDiffraction(context.getSource(),
						false)))
				.then(ClientCommandManager.literal("gain")
					.then(ClientCommandManager.argument("db",
							DoubleArgumentType.doubleArg(
								CinemaClientConfig.MIN_DIFFRACTION_GAIN_DB,
								CinemaClientConfig.MAX_DIFFRACTION_GAIN_DB))
						.executes(context -> setDiffractionGain(
							context.getSource(),
							DoubleArgumentType.getDouble(context, "db"))))))
			.then(ClientCommandManager.literal("low")
				.executes(context -> lowStatus(context.getSource()))
				.then(ClientCommandManager.literal("clear")
					.executes(context -> lowClear(context.getSource())))
				.then(ClientCommandManager.literal("on")
					.executes(context -> setLow(context.getSource(), true)))
				.then(ClientCommandManager.literal("off")
					.executes(context -> setLow(context.getSource(), false)))
				.then(ClientCommandManager.literal("gain")
					.then(ClientCommandManager.argument("db",
							DoubleArgumentType.doubleArg(-24.0, 24.0))
						.executes(context -> lowGain(context.getSource(),
							DoubleArgumentType.getDouble(context, "db")))))
				.then(ClientCommandManager.literal("ard")
					.executes(context -> lowArd(context.getSource())))
));
	}

	private static int status(FabricClientCommandSource source) {
		boolean enabled = CinemaAudioEngine.rirEngineEnabled();
		AvReceiverPlayback playback = nearestPlayback();
		CinemaAudioEngine.RirDiagnostics info = playback == null ? null
			: playback.rirDiagnostics();
		source.sendFeedback(Component.literal(String.format(Locale.ROOT,
			"§6cinema_rir§7: §f%s§7, direct sources %d, late physical §f%s",
			enabled ? "ENABLED" : "OFF (legacy)",
			playback == null ? 0 : playback.directSources(),
			CinemaAudioEngine.lateRirEnabled() ? "ON" : "OFF")));
		if (playback == null) {
			source.sendFeedback(Component.literal(
				"§7no active AV receiver within tracking range"));
			return 1;
		}
		if (info == null) {
			source.sendFeedback(Component.literal(
				"§7receiver audio engine is not running"));
			return 1;
		}
		sendLate(source, info, playback);
		if (!info.active()) {
			source.sendFeedback(Component.literal(String.format(Locale.ROOT,
				"§7RIR kernel not built (channels %d); start playback and wire speakers",
				info.channels())));
			return 1;
		}
		source.sendFeedback(Component.literal(String.format(Locale.ROOT,
			"§7kernel §f%d taps / %d partitions§7, solver §f%s§7, "
				+ "processed §f%d§7 blocks, §f%.2f ms§7/block (≈§f%.2f%%§7 core)",
			info.kernelFrames(), info.partitions(), info.solverId(),
			info.processedBlocks(), info.averageBlockMillis(),
			info.corePercent())));
		source.sendFeedback(Component.literal(String.format(Locale.ROOT,
			"§7block §f%d§7, latency §f%d§7 frames (§f%.1f ms§7), "
				+ "room/speaker versions §f%d/%d",
			info.blockFrames(), info.latencyFrames(),
			info.latencyFrames() * 1000.0 / CinemaAudioEngine.SAMPLE_RATE,
			info.roomVersion(), info.speakerVersion())));
		return 1;
	}

	private static void sendLate(FabricClientCommandSource source,
								 CinemaAudioEngine.RirDiagnostics info,
								 AvReceiverPlayback playback) {
		source.sendFeedback(Component.literal(String.format(Locale.ROOT,
			"§7late §f%.2f ms§7/block (≈§f%.2f%%§7 core), path §f%s§7, "
				+ "blocks §f%d",
			info.lateBlockMillis(), info.lateCorePercent(),
			info.lateRirActive() ? "RIR" : "discrete",
			info.lateRirBlocks())));
		String status = playback.lateRirStatus();
		if (status != null) {
			source.sendFeedback(Component.literal(
				"§7late RIR: §f" + status));
		}
	}

	private static int setEnabled(FabricClientCommandSource source,
								  boolean enabled) {
		CinemaAudioEngine.setRirEngineEnabled(enabled);
		CinemaLog.info(CinemaLog.AUDIO,
			"cinema_rir: direct RIR path {}", enabled ? "enabled" : "disabled");
		source.sendFeedback(Component.literal(String.format(Locale.ROOT,
			"§6cinema_rir§7: §f%s§7; switches on the next audio block "
				+ "(may click; pause for a clean A/B). "
				+ "Reflections/late bus settings are independent.",
			enabled ? "ENABLED" : "OFF (legacy)")));
		return 1;
	}

	private static int reset(FabricClientCommandSource source) {
		AvReceiverPlayback playback = nearestPlayback();
		if (playback == null) {
			source.sendError(Component.literal(
				"cinema_rir: no active receiver"));
			return 0;
		}
		playback.resetRirDirect();
		source.sendFeedback(Component.literal(
			"§6cinema_rir§7: requested direct RIR history reset"));
		return 1;
	}

	private static int lateStatus(FabricClientCommandSource source) {
		source.sendFeedback(Component.literal(String.format(Locale.ROOT,
			"§6cinema_rir late§7: physical mapping §f%s§7 "
				+ "(24 wet sources %s)",
			CinemaAudioEngine.lateRirEnabled() ? "ON" : "OFF",
			CinemaAudioEngine.lateRirEnabled() ? "disabled" : "enabled")));
		source.sendFeedback(Component.literal(
			"§7toggle applies on the next audio/late update; pause for a clean A/B"));
		return 1;
	}

	private static int setLate(FabricClientCommandSource source,
							   boolean enabled) {
		CinemaAudioEngine.setLateRirEnabled(enabled);
		CinemaLog.info(CinemaLog.AUDIO,
			"cinema_rir: late physical mapping {}", enabled ? "enabled"
				: "disabled");
		source.sendFeedback(Component.literal(String.format(Locale.ROOT,
			"§6cinema_rir late§7: §f%s§7; wet sources will be %s. "
				+ "Takes effect on the next late update; pause for a clean A/B.",
			enabled ? "ON" : "OFF",
			enabled ? "disabled" : "enabled")));
		return 1;
	}

	private static int diffractionStatus(FabricClientCommandSource source) {
		CinemaClientConfig config = CinemaClientConfig.get();
		AvReceiverPlayback playback = nearestPlayback();
		source.sendFeedback(Component.literal(String.format(Locale.ROOT,
			"§6cinema_rir diffraction§7: §f%s§7, gain §f%+.1f dB§7, "
				+ "active taps §f%d§7 (Maekawa single-edge; early bus only)",
			config.diffractionEnabled() ? "ON" : "OFF",
			config.diffractionGainDb(),
			playback == null ? 0 : playback.diffractionTapCount())));
		source.sendFeedback(Component.literal(
			"§7applies on the next reflection update; pause for a clean A/B"));
		return 1;
	}

	private static int setDiffraction(FabricClientCommandSource source,
									  boolean enabled) {
		CinemaClientConfig config = CinemaClientConfig.get();
		config.setDiffractionEnabled(enabled);
		config.save();
		CinemaLog.info(CinemaLog.AUDIO,
			"cinema_rir: diffraction {}", enabled ? "enabled" : "disabled");
		source.sendFeedback(Component.literal(String.format(Locale.ROOT,
			"§6cinema_rir diffraction§7: §f%s§7; takes effect on the next "
				+ "reflection update.",
			enabled ? "ON" : "OFF")));
		return 1;
	}

	private static int setDiffractionGain(FabricClientCommandSource source,
										  double db) {
		CinemaClientConfig config = CinemaClientConfig.get();
		config.setDiffractionGainDb(db);
		config.save();
		source.sendFeedback(Component.literal(String.format(Locale.ROOT,
			"§6cinema_rir diffraction§7: gain §f%+.1f dB§7.",
			config.diffractionGainDb())));
		return 1;
	}

	private static int lowStatus(FabricClientCommandSource source) {
		LowRirSet set = LowRirDebugStore.getSet();
		if (set == null) {
			source.sendFeedback(Component.literal(
				"cinema_rir low: none; use /cinema_rir low ard"));
			return 1;
		}
		source.sendFeedback(Component.literal(
			"§6cinema_rir low§7: §f" + LowRirDebugStore.status()));
		AvReceiverPlayback playback = nearestPlayback();
		if (playback != null) {
			source.sendFeedback(Component.literal(
				"cinema_rir low: volume " + playback.volumeStatus()));
			String status = playback.lowFrequencyStatus();
			source.sendFeedback(Component.literal(
				"§7R3 low path: §f" + (status == null ? "no engine" : status)));
		}
		return 1;
	}

	private static int lowClear(FabricClientCommandSource source) {
		CinemaAudioEngine.setR3LowEnabled(false);
		LowRirDebugStore.clear();
		source.sendFeedback(Component.literal(
			"§6cinema_rir low§7: cleared"));
		return 1;
	}

	private static int setLow(FabricClientCommandSource source,
							  boolean enabled) {
		if (enabled) {
			LowRirSet set = LowRirDebugStore.getSet();
			AvReceiverPlayback playback = nearestPlayback();
			if (set == null || playback == null) {
				source.sendError(Component.literal(
					"cinema_rir low: run /cinema_rir low ard first"));
				return 0;
			}
			playback.setLowRirSet(set);
		}
		CinemaAudioEngine.setR3LowEnabled(enabled);
		source.sendFeedback(Component.literal(
			"§6cinema_rir low§7: §f" + (enabled ? "ON" : "OFF")));
		return 1;
	}

	private static int lowGain(FabricClientCommandSource source, double db) {
		AvReceiverPlayback playback = nearestPlayback();
		if (playback == null) {
			source.sendError(Component.literal(
				"cinema_rir low: no active receiver"));
			return 0;
		}
		playback.setR3LowGainDb((float) db);
		source.sendFeedback(Component.literal(String.format(Locale.ROOT,
			"§6cinema_rir low gain§7: §f%+.1f dB", db)));
		return 1;
	}

	private static int lowArd(FabricClientCommandSource source) {
		AvReceiverPlayback playback = nearestPlayback();
		if (playback == null) {
			source.sendError(Component.literal(
				"cinema_rir low ard: no active receiver"));
			return 0;
		}
		AcousticSceneTruth scene = AcousticScene.truth();
		AcousticSceneAnalysis room = scene == null ? null : scene.analysis();
		List<Vec3> sources = playback.directSourcePositions();
		if (scene == null || room == null || !room.valid() || sources.isEmpty()) {
			source.sendError(Component.literal(
				"cinema_rir low ard: no room/speakers"));
			return 0;
		}
		ArdBoxPlan plan = ArdBoxSceneBuilder.build(
			Minecraft.getInstance().level, room,
			scene.listener().eye(), ArdWaveRirSolver.DEFAULT_FC_HZ);
		int boxCount = plan == null ? 1 : plan.boxCount();
		RirRequest request = new RirRequest(null, scene,
			ArdWaveRirSolver.DEFAULT_FC_HZ, 5.0,
			CinemaAudioEngine.SAMPLE_RATE, scene.version(), 0L,
			new RirOptions(RirOptions.ENGINE_ARD, 0, false));
		source.sendFeedback(Component.literal(String.format(Locale.ROOT,
			"cinema_rir low ard: solving %d sources (ARD fc %.0f Hz, "
				+ "%d box(es), crossover %.0f Hz) in background...",
			sources.size(), ArdWaveRirSolver.DEFAULT_FC_HZ, boxCount,
			CinemaAudioEngine.R3_CROSSOVER_HZ)));
		Thread worker = new Thread(() -> {
			try {
				List<SpatialRir> rirs;
				if (plan != null && plan.boxCount() > 1) {
					try {
						rirs = ArdMultiBoxWaveRirSolver.solveAll(plan, scene,
							sources, 5.0);
					} catch (Throwable multiBoxFailure) {
						CinemaLog.warn(CinemaLog.AUDIO,
							"cinema_rir low ard multi-box failed, "
								+ "falling back to single box: {}",
							multiBoxFailure.toString());
						rirs = new ArdWaveRirSolver(sources.get(0))
							.solveAll(request, sources);
					}
				} else {
					rirs = new ArdWaveRirSolver(sources.get(0))
						.solveAll(request, sources);
				}
				LowRirSet set = LowRirSet.of(rirs);
				Minecraft.getInstance().execute(() -> {
					LowRirDebugStore.setSet(set);
					AvReceiverPlayback current = nearestPlayback();
					if (current == null) {
						return;
					}
					current.setLowRirSet(set);
					source.sendFeedback(Component.literal(String.format(
						Locale.ROOT,
						"cinema_rir low ard: %d sources ready (%d Hz, %.3f s)",
						set.entries().size(), set.sampleRate(),
						set.frames() / (double) set.sampleRate())));
					IrAcousticSnapshot snapshot = current.irSnapshot();
					if (snapshot == null) {
						return;
					}
					source.sendFeedback(Component.literal(
						"cinema_rir low ard: calibrating no-low "
							+ "80-521 Hz level..."));
					Thread calibrator = new Thread(() -> {
						try {
							LoopbackIrEngine.Levels levels =
								LoopbackIrEngine.bandLevels(snapshot, 80.0,
									CinemaAudioEngine.R3_CROSSOVER_HZ);
							double noLow = levels.noLowRms();
							double low = levels.lowRms();
							float gain = (float) (noLow
								/ Math.max(low, 1.0e-12));
							double gainDb = 20.0 * Math.log10(Math.max(
								gain, 1.0e-12));
							Minecraft.getInstance().execute(() -> {
								current.setLowCalibrationGain(gain);
								source.sendFeedback(Component.literal(
									String.format(Locale.ROOT,
										"cinema_rir low ard: calibrated "
											+ "noLow 80-521=%.1f dB, "
											+ "low=%.1f dB, gain %+.1f dB",
										20.0 * Math.log10(Math.max(noLow,
											1.0e-12)),
										20.0 * Math.log10(Math.max(low,
											1.0e-12)), gainDb)));
							});
						} catch (Throwable t) {
							CinemaLog.warn(CinemaLog.AUDIO,
								"cinema_rir low ard calibration failed: {}",
								t.toString());
						}
					}, "cinema-low-cal");
					calibrator.setDaemon(true);
					calibrator.start();
				});
			} catch (Throwable t) {
				CinemaLog.warn(CinemaLog.AUDIO,
					"cinema_rir low ard failed: {}", t.toString());
				Minecraft.getInstance().execute(() -> source.sendError(
					Component.literal("cinema_rir low ard: "
						+ t.getMessage())));
			}
		}, "cinema-ard-low");
		worker.setDaemon(true);
		worker.start();
		return 1;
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
