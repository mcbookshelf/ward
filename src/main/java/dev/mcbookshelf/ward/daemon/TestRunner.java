package dev.mcbookshelf.ward.daemon;

import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import com.google.common.base.Stopwatch;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.serialization.DynamicOps;
import org.jspecify.annotations.Nullable;

import net.minecraft.commands.arguments.ResourceSelectorArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistrySynchronization;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTestBatch;
import net.minecraft.gametest.framework.GameTestBatchFactory;
import net.minecraft.gametest.framework.GameTestBatchListener;
import net.minecraft.gametest.framework.GameTestInstance;
import net.minecraft.gametest.framework.GameTestRunner;
import net.minecraft.gametest.framework.GameTestTicker;
import net.minecraft.gametest.framework.GlobalTestReporter;
import net.minecraft.gametest.framework.StructureGridSpawner;
import net.minecraft.gametest.framework.TestEnvironmentDefinition;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.RegistryLayer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.TagNetworkSerialization;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelData;

import dev.mcbookshelf.ward.Reporter;
import dev.mcbookshelf.ward.Ward;
import dev.mcbookshelf.ward.coverage.Coverage;
import dev.mcbookshelf.ward.dummy.Dummy;
import dev.mcbookshelf.ward.test.TestFunction;

final class TestRunner implements Runner {
	private static final int TEST_POSITION_RANGE = 14999992;
	private static final int TEST_HEIGHT_ABOVE_FLOOR = 5;

	private final MinecraftServer server;
	private final Options options;
	private final boolean fromSave;
	private final TestResults results = new TestResults();
	private final Stopwatch stopwatch = Stopwatch.createUnstarted();
	private final Queue<GameTestBatch> batches = new ArrayDeque<>();
	private final Map<ServerLevel, StructureGridSpawner> spawners = new HashMap<>();
	private @Nullable GameTestRunner runner;
	private BlockPos startPos = BlockPos.ZERO;

	record Options(String selector, boolean coverage, @Nullable BlockPos origin) implements Runner.Options {
		static Options parse(JsonObject request) {
			return new Options(
					request.has("selector") ? request.get("selector").getAsString() : "*:*",
					request.has("coverage") && request.get("coverage").getAsBoolean(),
					request.has("origin") ? parseOrigin(request.getAsJsonArray("origin")) : null);
		}

		private static BlockPos parseOrigin(JsonArray origin) {
			return new BlockPos(origin.get(0).getAsInt(), 0, origin.get(1).getAsInt());
		}
	}

	TestRunner(MinecraftServer server, Options options, boolean fromSave) {
		this.server = server;
		this.options = options;
		this.fromSave = fromSave;
	}

	@Override
	public boolean tick() throws CommandSyntaxException {
		if (this.runner == null) {
			start(this.server.overworld());
			return false;
		}

		if (!this.runner.stopped) {
			return false;
		}

		if (!this.batches.isEmpty()) {
			startNextBatch();
			return false;
		}

		long elapsed = this.stopwatch.stop().elapsed(TimeUnit.MILLISECONDS);
		Ward.LOGGER.info("Test run finished in {} ms", elapsed);

		if (Coverage.isEnabled()) {
			Reporter.send("coverage", Coverage.report());
		}

		this.results.finished(elapsed);
		return true;
	}

	private void start(ServerLevel overworld) throws CommandSyntaxException {
		if (Ward.AUDIT) {
			auditClientSync();
		}

		Collection<Holder.Reference<GameTestInstance>> tests = selectTests(overworld);
		reportMissingFunctions(tests);

		this.startPos = Objects.requireNonNullElseGet(this.options.origin(), () -> pickStartPosition(overworld));

		// A saved world keeps its spawn
		if (!this.fromSave) {
			overworld.setRespawnData(LevelData.RespawnData.of(overworld.dimension(), this.startPos, 0.0F, 0.0F));
		}

		this.batches.addAll(orderedBatches(tests));
		GlobalTestReporter.replaceWith(this.results);
		this.results.started(tests.size(), this.startPos);
		Ward.LOGGER.info("{} tests are now running at position {}!", tests.size(), this.startPos.toShortString());
		this.stopwatch.start();
		startNextBatch();
	}

	/**
	 * A vanilla runner only knows one level: each batch gets its own, and the batches of a level share its grid.
	 */
	private void startNextBatch() {
		GameTestBatch batch = this.batches.remove();
		ServerLevel level = levelOf(batch);
		GameTestTicker.SINGLETON.clear();

		this.runner = GameTestRunner.Builder.fromBatches(List.of(batch), level)
				.newStructureSpawner(this.spawners.computeIfAbsent(level, this::createSpawner))
				.build();
		this.runner.addListener(new BatchListener());
		this.runner.start();
	}

	static ServerLevel levelOf(GameTestBatch batch) {
		return batch.gameTestInfos().iterator().next().getLevel();
	}

	private static ResourceKey<Level> dimensionOf(Holder.Reference<GameTestInstance> test) {
		return BuiltInRegistries.TEST_FUNCTION.getValue(test.key().identifier()) instanceof TestFunction function
				? function.directives().dimension()
				: Level.OVERWORLD;
	}

	private Collection<Holder.Reference<GameTestInstance>> selectTests(ServerLevel level) throws CommandSyntaxException {
		String selector = this.options.selector();
		String pattern = selector.contains(":") || selector.startsWith("#") ? selector : "*:" + selector;
		List<Holder.Reference<GameTestInstance>> tests = level.registryAccess().lookupOrThrow(Registries.TEST_INSTANCE)
				.listElements()
				.filter(test -> isSelected(pattern, test.key().identifier()))
				.filter(test -> !test.key().identifier().getNamespace().equals(Identifier.DEFAULT_NAMESPACE))
				.filter(test -> !test.value().manualOnly())
				.filter(this::hasLevel)
				.toList();

		if (tests.isEmpty()) {
			throw new IllegalArgumentException("No tests found matching selector: " + selector);
		}

		return tests;
	}

	/**
	 * A case is selected by its own id or by the id of its file.
	 */
	private static boolean isSelected(String pattern, Identifier id) {
		TestFunction function = TestFunction.caseOf(id);
		return ResourceSelectorArgument.matches(pattern, id) || function != null && ResourceSelectorArgument.matches(pattern, function.id());
	}

	private List<GameTestBatch> orderedBatches(Collection<Holder.Reference<GameTestInstance>> tests) {
		return tests.stream().collect(Collectors.groupingBy(TestRunner::dimensionOf)).entrySet().stream()
				.flatMap(group -> GameTestBatchFactory.divideIntoBatches(
						group.getValue(), GameTestBatchFactory.DIRECT, this.server.getLevel(group.getKey())).stream())
				.sorted(Comparator.comparing((GameTestBatch batch) -> batch.environment().getRegisteredName())
						.thenComparing(batch -> levelOf(batch).dimension().identifier())
						.thenComparingInt(GameTestBatch::index))
				.toList();
	}

	private void auditClientSync() {
		DynamicOps<Tag> ops = this.server.registries().compositeAccess().createSerializationContext(NbtOps.INSTANCE);
		RegistrySynchronization.packRegistries(ops, this.server.registries().getAccessFrom(RegistryLayer.WORLDGEN), Set.of(), (_, _) -> { });
		TagNetworkSerialization.serializeTagsToNetwork(this.server.registries());
	}

	private void reportMissingFunctions(Collection<Holder.Reference<GameTestInstance>> tests) {
		tests.stream().map(test -> test.value().batch()).distinct()
				.forEach(environment -> reportMissingFunctions(environment.getRegisteredName(), environment.value()));
	}

	private void reportMissingFunctions(String environment, TestEnvironmentDefinition<?> definition) {
		if (definition instanceof TestEnvironmentDefinition.AllOf all) {
			all.definitions().forEach(child -> reportMissingFunctions(environment, child.value()));
			return;
		}

		if (!(definition instanceof TestEnvironmentDefinition.Functions functions)) {
			return;
		}

		Stream.of(functions.setupFunction(), functions.teardownFunction())
				.flatMap(Optional::stream)
				.filter(function -> this.server.getFunctions().get(function).isEmpty())
				.forEach(function -> Reporter.loadError("minecraft:test_environment", environment, "Unknown function '" + function + "'"));
	}

	private boolean hasLevel(Holder.Reference<GameTestInstance> test) {
		ResourceKey<Level> dimension = dimensionOf(test);

		if (this.server.getLevel(dimension) != null) {
			return true;
		}

		TestFunction function = TestFunction.caseOf(test.key().identifier());
		String id = (function == null ? test.key().identifier() : function.id()).toString();
		Ward.LOGGER.error("Test {} targets the unknown dimension {}", id, dimension.identifier());
		Reporter.loadError("ward:test", id, "Unknown dimension '" + dimension.identifier() + "'");
		return false;
	}

	private static BlockPos pickStartPosition(ServerLevel level) {
		RandomSource random = level.getRandom();
		int x = random.nextIntBetweenInclusive(-TEST_POSITION_RANGE, TEST_POSITION_RANGE);
		int z = random.nextIntBetweenInclusive(-TEST_POSITION_RANGE, TEST_POSITION_RANGE);
		return new BlockPos(x, 0, z);
	}

	private StructureGridSpawner createSpawner(ServerLevel level) {
		BlockPos corner = new BlockPos(this.startPos.getX(), level.getMinY() + TEST_HEIGHT_ABOVE_FLOOR, this.startPos.getZ());
		return new StructureGridSpawner(corner, GameTestRunner.DEFAULT_TESTS_PER_ROW, false);
	}

	private final class BatchListener implements GameTestBatchListener {
		@Override
		public void testBatchStarting(GameTestBatch batch) {
			Dummy.resetNames();
			TestRunner.this.results.batchStarted(batch);
		}

		@Override
		public void testBatchFinished(GameTestBatch batch) {
			TestRunner.this.server.tickRateManager().setFrozen(false);
			TestRunner.this.results.batchFinished(batch);
		}
	}
}
