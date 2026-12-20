package dev.mcbookshelf.ward.test;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ParseResults;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.tree.CommandNode;
import org.jspecify.annotations.Nullable;

import net.minecraft.commands.arguments.BooleanArgument;
import net.minecraft.commands.arguments.DimensionArgument;
import net.minecraft.commands.arguments.IdentifierArgument;
import net.minecraft.commands.arguments.IntegerArgument;
import net.minecraft.commands.arguments.NbtTagArgument;
import net.minecraft.commands.arguments.ResourceArgument;
import net.minecraft.commands.arguments.SerializableArgument;
import net.minecraft.commands.arguments.coordinates.Coordinates;
import net.minecraft.commands.arguments.coordinates.Vec3Argument;
import net.minecraft.commands.arguments.coordinates.WorldCoordinate;
import net.minecraft.commands.arguments.coordinates.WorldCoordinates;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTestEnvironments;
import net.minecraft.gametest.framework.TestData;
import net.minecraft.gametest.framework.TestEnvironmentDefinition;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.nbt.TagParser;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Rotation;

public record TestDirectives(TestData<Identifier> data, @Nullable Coordinates dummy, List<CompoundTag> cases) {
	/**
	 * Every directive as a command, its name then its value.
	 */
	public static final CommandDispatcher<Builder> DISPATCHER = new CommandDispatcher<>();

	static {
		ArgumentType<Identifier> environment = parsedBy(TestDirectives::parseId, new ResourceArgument(Registries.TEST_ENVIRONMENT));
		ArgumentType<Identifier> dimension = parsedBy(TestDirectives::parseId, DimensionArgument.INSTANCE);
		ArgumentType<Identifier> structure = parsedBy(TestDirectives::parseId, IdentifierArgument.INSTANCE);
		ArgumentType<Boolean> bool = parsedBy(TestDirectives::parseBool, BooleanArgument.INSTANCE);
		ArgumentType<Tag> tag = parsedBy(TagParser.create(NbtOps.INSTANCE)::parseAsArgument, NbtTagArgument.INSTANCE);

		register("environment", "id", environment, context ->
				context.getSource().environment = IdentifierArgument.getId(context, "id"));
		register("dimension", "id", dimension, context ->
				context.getSource().dimension = IdentifierArgument.getId(context, "id"));

		for (String name : List.of("template", "structure")) {
			register(name, "id", structure, context ->
					context.getSource().structure = IdentifierArgument.getId(context, "id"));
		}

		for (String name : List.of("timeout", "max_ticks")) {
			register(name, "ticks", IntegerArgument.integer(1), context ->
					context.getSource().maxTicks = IntegerArgument.getInteger(context, "ticks"));
		}

		register("setup_ticks", "ticks", IntegerArgument.integer(0), context ->
				context.getSource().setupTicks = IntegerArgument.getInteger(context, "ticks"));
		register("max_attempts", "count", IntegerArgument.integer(1), context ->
				context.getSource().maxAttempts = IntegerArgument.getInteger(context, "count"));
		register("required_successes", "count", IntegerArgument.integer(1), context ->
				context.getSource().requiredSuccesses = IntegerArgument.getInteger(context, "count"));
		register("padding", "blocks", IntegerArgument.integer(0, 128), context ->
				context.getSource().padding = IntegerArgument.getInteger(context, "blocks"));
		register("cases", "arguments", tag, context ->
				context.getSource().cases = Builder.cases(NbtTagArgument.getNbtTag(context, "arguments")));

		register("optional", context -> context.getSource().required = false);
		register("optional", "value", bool, context ->
				context.getSource().required = !BooleanArgument.getBool(context, "value"));

		for (String name : List.of("skyaccess", "sky_access")) {
			register(name, context -> context.getSource().skyAccess = true);
			register(name, "value", bool, context ->
					context.getSource().skyAccess = BooleanArgument.getBool(context, "value"));
		}

		WorldCoordinate here = new WorldCoordinate(true, 0);
		register("dummy", context -> context.getSource().dummy = new WorldCoordinates(here, here, here));
		register("dummy", "pos", Vec3Argument.vec3(), context ->
				context.getSource().dummy = Vec3Argument.getCoordinates(context, "pos"));

		register("rotation", "degrees", IntegerArgument.integer(), context ->
				context.getSource().rotation = Builder.rotation(IntegerArgument.getInteger(context, "degrees")));
	}

	private static void register(String name, Consumer<CommandContext<Builder>> setter) {
		DISPATCHER.register(LiteralArgumentBuilder.<Builder>literal(name).executes(run(setter)));
	}

	private static <T> void register(String name, String argument, ArgumentType<T> type, Consumer<CommandContext<Builder>> setter) {
		DISPATCHER.register(LiteralArgumentBuilder.<Builder>literal(name)
				.then(RequiredArgumentBuilder.<Builder, T>argument(argument, type).executes(run(setter))));
	}

	@SuppressWarnings("unchecked")
	private static <T> ArgumentType<T> parsedBy(ArgumentType<T> parser, SerializableArgument<?> exported) {
		return new ParsedArgument<>(parser, (SerializableArgument<T>) exported);
	}

	private static Identifier parseId(StringReader reader) {
		String id = reader.getRemaining().split(" ", 2)[0];
		reader.setCursor(reader.getCursor() + id.length());
		return Identifier.parse(id);
	}

	private static Boolean parseBool(StringReader reader) throws CommandSyntaxException {
		return BooleanArgument.INSTANCE.parse(new StringReader(reader.readUnquotedString().toLowerCase(Locale.ROOT)));
	}

	private static Command<Builder> run(Consumer<CommandContext<Builder>> setter) {
		return context -> {
			setter.accept(context);
			return Command.SINGLE_SUCCESS;
		};
	}

	public TestData<Holder<TestEnvironmentDefinition<?>>> createTestData(Registry<TestEnvironmentDefinition<?>> environments) {
		return this.data.map(id -> environments.getOrThrow(ResourceKey.create(Registries.TEST_ENVIRONMENT, id)));
	}

	public static class Builder {
		private Identifier environment = GameTestEnvironments.DEFAULT_KEY.identifier();
		private Identifier dimension = Level.OVERWORLD.identifier();
		private Identifier structure = Identifier.withDefaultNamespace("empty");
		private int maxTicks = 100;
		private int setupTicks = 0;
		private boolean required = true;
		private boolean skyAccess = false;
		private Rotation rotation = Rotation.NONE;
		private int maxAttempts = 1;
		private int requiredSuccesses = 1;
		private int padding = 0;
		private @Nullable Coordinates dummy = null;
		private List<CompoundTag> cases = List.of();

		public void add(String name, @Nullable String value) throws CommandSyntaxException {
			String directive = name.toLowerCase(Locale.ROOT);
			CommandNode<Builder> node = DISPATCHER.getRoot().getChild(directive);
			if (node == null) throw new IllegalArgumentException("Unknown directive");
			if (node.getCommand() == null && value == null) throw new IllegalArgumentException("Missing value");

			ParseResults<Builder> parsed = DISPATCHER.parse(value == null ? directive : directive + " " + value.trim(), this);

			if (parsed.getExceptions().isEmpty() && parsed.getReader().canRead()) {
				throw new IllegalArgumentException("Unexpected trailing input '" + parsed.getReader().getRemaining() + "'");
			}

			DISPATCHER.execute(parsed);
		}

		public TestDirectives build() {
			if (this.requiredSuccesses > this.maxAttempts) {
				throw new IllegalArgumentException("@required_successes is above @max_attempts, so the test can never pass");
			}

			TestData<Identifier> data = new TestData<>(
					this.environment,
					ResourceKey.create(Registries.DIMENSION, this.dimension),
					this.structure,
					this.maxTicks,
					this.setupTicks,
					this.required,
					this.rotation,
					false,
					this.maxAttempts,
					this.requiredSuccesses,
					this.skyAccess,
					this.padding);
			return new TestDirectives(data, this.dummy, this.cases);
		}

		private static Rotation rotation(int degrees) {
			return switch (Math.floorMod(degrees, 360)) {
				case 0 -> Rotation.NONE;
				case 90 -> Rotation.CLOCKWISE_90;
				case 180 -> Rotation.CLOCKWISE_180;
				case 270 -> Rotation.COUNTERCLOCKWISE_90;
				default -> throw new IllegalArgumentException("Rotation must be a multiple of 90 degrees");
			};
		}

		private static List<CompoundTag> cases(Tag value) {
			if (!(value instanceof ListTag list) || list.isEmpty() || !list.stream().allMatch(CompoundTag.class::isInstance)) {
				throw new IllegalArgumentException("Value must be a list of compounds, like [{x:1},{x:2}]");
			}

			List<CompoundTag> cases = list.stream().map(CompoundTag.class::cast).toList();
			if (new HashSet<>(cases).size() < cases.size()) throw new IllegalArgumentException("Two cases have the same arguments");
			return cases;
		}
	}

	/**
	 * Exported as a vanilla argument, but read without the registries and command source it may need.
	 */
	private record ParsedArgument<T>(ArgumentType<T> parser, SerializableArgument<T> argument) implements SerializableArgument.BrigadierWrapper<T> {
		@Override
		public T parse(StringReader reader) throws CommandSyntaxException {
			return this.parser.parse(reader);
		}
	}
}
