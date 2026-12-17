package com.example.cinema.client.command;

import com.example.cinema.client.media.audio.m0.M0SceneExporter;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.util.Locale;

/**
 * {@code /cinema_m0 export [name] [margin]} writes the current room as an
 * offline PFFDTD bundle under {@code <game>/cinema-m0/}.
 *
 * <p>The command is intentionally client-thread only and does not stop or
 * restart playback. See {@code docs/acoustics/stages/M0-PFFDTD-VALIDATION.md}.
 */
public final class ClientM0Command {
	private ClientM0Command() {
	}

	public static void register(CommandDispatcher<FabricClientCommandSource> dispatcher) {
		dispatcher.register(ClientCommandManager.literal("cinema_m0")
			.then(ClientCommandManager.literal("export")
				.executes(context -> export(context.getSource(), "room", 8))
				.then(ClientCommandManager.argument("name",
						StringArgumentType.word())
					.executes(context -> export(context.getSource(),
						StringArgumentType.getString(context, "name"), 8))
					.then(ClientCommandManager.argument("margin",
							IntegerArgumentType.integer(0, 32))
						.executes(context -> export(context.getSource(),
							StringArgumentType.getString(context, "name"),
							IntegerArgumentType.getInteger(context, "margin")))))));
	}

	private static int export(FabricClientCommandSource source, String name,
							  int margin) {
		try {
			M0SceneExporter.Result result =
				M0SceneExporter.export(Minecraft.getInstance(), name, margin);
			source.sendFeedback(Component.literal(String.format(Locale.ROOT,
				"cinema_m0: wrote %s (%dx%dx%d, solid=%d, quads=%d, "
					+ "speakers=%d, materials=%s, fingerprint=%s)",
				result.directory(), result.sizeX(), result.sizeY(),
				result.sizeZ(), result.solidCells(), result.quads(),
				result.speakers(), result.materials(), result.fingerprint())));
			source.sendFeedback(Component.literal(
				"cinema_m0: next -> /cinema_ir 5 (high-frequency reference), "
					+ "then run tools/m0/m0_pffdtd.py with --engine cpu-python "
					+ "(Windows) or default CUDA; see "
					+ "docs/acoustics/stages/M0-PFFDTD-VALIDATION.md"));
			return 1;
		} catch (IOException | RuntimeException e) {
			source.sendError(Component.literal(
				"cinema_m0: export failed: " + e.getMessage()));
			return 0;
		}
	}
}
