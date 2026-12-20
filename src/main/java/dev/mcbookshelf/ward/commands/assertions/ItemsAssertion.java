package dev.mcbookshelf.ward.commands.assertions;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;

import net.minecraft.commands.CommandBuildContext;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.commands.arguments.SlotsArgument;
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.commands.arguments.item.ItemPredicateArgument;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.server.commands.ExecuteCommand;

import dev.mcbookshelf.ward.Messages;
import dev.mcbookshelf.ward.test.AssertResult;

class ItemsAssertion implements Assertion {
	@Override
	public void attach(
			LiteralArgumentBuilder<CommandSourceStack> root,
			CommandDispatcher<CommandSourceStack> dispatcher,
			CommandBuildContext context,
			Mode mode) {
		root.then(Commands.literal("items")
				.then(Commands.literal("entity").then(Commands.argument("entities", EntityArgument.entities())
						.then(Commands.argument("slots", SlotsArgument.slots())
								.then(Commands.argument("predicate", ItemPredicateArgument.itemPredicate(context))
										.executes(ctx -> mode.check(ctx, ItemsAssertion::countForEntity))))))
				.then(Commands.literal("block").then(Commands.argument("pos", BlockPosArgument.blockPos())
						.then(Commands.argument("slots", SlotsArgument.slots())
								.then(Commands.argument("predicate", ItemPredicateArgument.itemPredicate(context))
										.executes(ctx -> mode.check(ctx, ItemsAssertion::countForBlock)))))));
	}

	private static AssertResult countForBlock(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
		return result(context, ExecuteCommand.countItems(
				context.getSource(),
				BlockPosArgument.getLoadedBlockPos(context, "pos"),
				SlotsArgument.getSlots(context, "slots"),
				ItemPredicateArgument.getItemPredicate(context, "predicate")));
	}

	private static AssertResult countForEntity(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
		return result(context, ExecuteCommand.countItems(
				context.getArgument("entities", EntitySelector.class).findEntities(context.getSource()),
				SlotsArgument.getSlots(context, "slots"),
				ItemPredicateArgument.getItemPredicate(context, "predicate")));
	}

	private static AssertResult result(CommandContext<CommandSourceStack> context, int count) {
		return AssertResult.of(count, negated -> Messages.translatable(
				negated ? "ward.assert.not_items" : "ward.assert.items",
				Assertion.getRawArgument(context, "predicate"), count));
	}
}
