package com.example.cinema.command;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.tree.CommandNode;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProjectorCommandTest {
	@Test
	void projectorCommandRequiresGameMasterPermission() {
		CommandDispatcher<CommandSourceStack> dispatcher = new CommandDispatcher<>();
		ProjectorCommand.register(dispatcher);
		CommandNode<CommandSourceStack> root = dispatcher.getRoot().getChild("cinema_projector");
		assertNotNull(root);
		assertEquals(2, ProjectorCommand.PERMISSION_LEVEL);
		assertFalse(root.getRequirement().test(source(0)));
		assertFalse(root.getRequirement().test(source(1)));
		assertTrue(root.getRequirement().test(source(2)));
		assertTrue(root.getRequirement().test(source(4)));
	}

	private static CommandSourceStack source(int permissionLevel) {
		return new CommandSourceStack(CommandSource.NULL, Vec3.ZERO,
			new Vec2(0.0f, 0.0f), null, permissionLevel, "test",
			Component.literal("test"), null, null);
	}
}
