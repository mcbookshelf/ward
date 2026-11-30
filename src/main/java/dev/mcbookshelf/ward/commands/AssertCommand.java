package dev.mcbookshelf.ward.commands;

import com.mojang.brigadier.CommandDispatcher;

import net.minecraft.commands.CommandPermissionLevels;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;

import dev.mcbookshelf.ward.commands.assertions.Assertion;
import dev.mcbookshelf.ward.commands.assertions.Assertions;

public final class AssertCommand {
	private AssertCommand() {
	}

	public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
		Assertion.Mode plain = new Assertion.Mode(true, false);
		Assertion.Mode not = new Assertion.Mode(true, true);

		dispatcher.register(Assertions.build(Commands.literal("assert")
				.requires(Commands.hasPermission(CommandPermissionLevels.LEVEL_GAMEMASTERS))
				.then(Assertions.build(Commands.literal("not"), dispatcher, not)), dispatcher, plain));
	}
}
