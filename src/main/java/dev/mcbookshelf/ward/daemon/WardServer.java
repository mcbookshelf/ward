package dev.mcbookshelf.ward.daemon;

import java.io.IOException;
import java.net.Proxy;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import com.google.gson.JsonObject;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.serialization.Dynamic;
import org.jspecify.annotations.Nullable;

import net.minecraft.CrashReport;
import net.minecraft.SystemReport;
import net.minecraft.commands.Commands;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTestTicker;
import net.minecraft.gizmos.GizmoCollector;
import net.minecraft.gizmos.Gizmos;
import net.minecraft.nbt.NbtException;
import net.minecraft.nbt.ReportedNbtException;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.WorldLoader;
import net.minecraft.server.WorldStem;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.progress.LoggingLevelLoadListener;
import net.minecraft.server.notifications.EmptyNotificationService;
import net.minecraft.server.packs.repository.PackRepository;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.server.players.NameAndId;
import net.minecraft.server.players.PlayerList;
import net.minecraft.util.Util;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.util.debugchart.LocalSampleLogger;
import net.minecraft.util.debugchart.SampleLogger;
import net.minecraft.util.filefix.FileFixException;
import net.minecraft.util.worldupdate.UpgradeProgress;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.dimension.BuiltinDimensionTypes;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.levelgen.FlatLevelSource;
import net.minecraft.world.level.levelgen.WorldDimensions;
import net.minecraft.world.level.levelgen.WorldGenSettings;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.flat.FlatLayerInfo;
import net.minecraft.world.level.levelgen.flat.FlatLevelGeneratorSettings;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import net.minecraft.world.level.storage.LevelDataAndDimensions;
import net.minecraft.world.level.storage.LevelStorageSource;
import net.minecraft.world.level.storage.LevelSummary;
import net.minecraft.world.level.storage.PrimaryLevelData;

import dev.mcbookshelf.ward.Messages;
import dev.mcbookshelf.ward.Reporter;
import dev.mcbookshelf.ward.Ward;

public class WardServer extends MinecraftServer {
	private static final WorldOptions WORLD_OPTIONS = new WorldOptions(0L, false, false);
	private static final long HEARTBEAT_INTERVAL = TimeUnit.SECONDS.toNanos(5);

	private final LocalSampleLogger sampleLogger = new LocalSampleLogger(4);
	private final WardDaemon daemon;
	private final Runner.Options options;
	private final boolean fromSave;
	private @Nullable Runner runner;
	private boolean ended;
	private @Nullable Throwable failure;
	// Null until the first tick, whose heartbeat arms the client's timeout
	private @Nullable Long lastHeartbeat;

	static WardServer create(
			WardDaemon daemon,
			Thread thread,
			LevelStorageSource.LevelStorageAccess storage,
			PackRepository packs,
			Runner.Options options) {
		WorldLoader.PackConfig packConfig = new WorldLoader.PackConfig(packs, WorldDataConfiguration.DEFAULT, false, true);
		WorldLoader.InitConfig initConfig = new WorldLoader.InitConfig(
				packConfig,
				Commands.CommandSelection.DEDICATED,
				LevelBasedPermissionSet.OWNER);
		Dynamic<?> save = storage.hasWorldData() ? readSave(storage) : null;

		try {
			WorldStem worldStem = Util.blockUntilDone(executor -> WorldLoader.load(
					initConfig,
					context -> save == null ? createWorld(context) : loadWorld(storage, save, context),
					WorldStem::new,
					Util.backgroundExecutor(),
					executor)).get();
			return new WardServer(daemon, thread, storage, packs, worldStem, options, save != null);
		} catch (Exception e) {
			throw new RuntimeException("Failed to load datapacks: " + Messages.describe(e), e);
		}
	}

	/**
	 * The level data of the world the client put in the level folder, once its files are in the current layout.
	 */
	private static Dynamic<?> readSave(LevelStorageSource.LevelStorageAccess storage) {
		try {
			Dynamic<?> unfixed = storage.getUnfixedDataTag(false);
			LevelSummary summary = storage.fixAndGetSummaryFromTag(unfixed);

			if (summary.requiresManualConversion() || !summary.isCompatible()) {
				throw new IllegalStateException("it was saved by a version that is too old");
			}

			if (summary.isDowngrade()) {
				throw new IllegalStateException("it was saved by a newer version, " + summary.levelVersion().minecraftVersionName());
			}

			return DataFixers.getFileFixer().fix(storage, unfixed, new UpgradeProgress());
		} catch (IOException | NbtException | ReportedNbtException | FileFixException | IllegalStateException e) {
			throw new RuntimeException("Failed to load the world: " + Messages.describe(e), e);
		}
	}

	private static WorldLoader.DataLoadOutput<LevelDataAndDimensions.WorldDataAndGenSettings> loadWorld(
			LevelStorageSource.LevelStorageAccess storage,
			Dynamic<?> save,
			WorldLoader.DataLoadContext context) {
		LevelDataAndDimensions world = LevelStorageSource.getLevelDataAndDimensions(
				storage,
				save,
				context.dataConfiguration(),
				context.datapackDimensions().lookupOrThrow(Registries.LEVEL_STEM),
				context.datapackWorldgen());
		return new WorldLoader.DataLoadOutput<>(world.worldDataAndGenSettings(), world.dimensions().dimensionsRegistryAccess());
	}

	private static WorldLoader.DataLoadOutput<LevelDataAndDimensions.WorldDataAndGenSettings> createWorld(WorldLoader.DataLoadContext context) {
		HolderLookup.Provider worldgen = context.datapackWorldgen();
		Map<ResourceKey<LevelStem>, LevelStem> stems = new HashMap<>(worldgen.lookupOrThrow(Registries.WORLD_PRESET)
				.getOrThrow(WorldPresets.FLAT).value().createWorldDimensions().dimensions());
		stems.put(LevelStem.NETHER, flatStem(worldgen, BuiltinDimensionTypes.NETHER, Biomes.BASALT_DELTAS, Blocks.BASALT));
		stems.put(LevelStem.END, flatStem(worldgen, BuiltinDimensionTypes.END, Biomes.THE_END, Blocks.END_STONE));
		WorldDimensions dimensions = new WorldDimensions(stems);
		WorldDimensions.Complete complete = dimensions.bake(context.datapackDimensions().lookupOrThrow(Registries.LEVEL_STEM));

		LevelSettings settings = new LevelSettings(
				"Ward Test Level",
				GameType.CREATIVE,
				LevelSettings.DifficultySettings.DEFAULT,
				true,
				context.dataConfiguration());
		PrimaryLevelData levelData = new PrimaryLevelData(settings, complete.specialWorldProperty(), complete.lifecycle());

		return new WorldLoader.DataLoadOutput<>(
				new LevelDataAndDimensions.WorldDataAndGenSettings(levelData, new WorldGenSettings(WORLD_OPTIONS, dimensions)),
				complete.dimensionsRegistryAccess());
	}

	private static LevelStem flatStem(HolderLookup.Provider worldgen, ResourceKey<DimensionType> type, ResourceKey<Biome> biome, Block block) {
		HolderLookup.RegistryLookup<Biome> biomes = worldgen.lookupOrThrow(Registries.BIOME);
		FlatLevelGeneratorSettings settings = FlatLevelGeneratorSettings
				.getDefault(biomes, worldgen.lookupOrThrow(Registries.STRUCTURE_SET), worldgen.lookupOrThrow(Registries.PLACED_FEATURE))
				.withBiomeAndLayers(
						List.of(new FlatLayerInfo(1, Blocks.BEDROCK), new FlatLayerInfo(3, block)),
						Optional.empty(),
						biomes.getOrThrow(biome));
		return new LevelStem(worldgen.lookupOrThrow(Registries.DIMENSION_TYPE).getOrThrow(type), new FlatLevelSource(settings));
	}

	/**
	 * No weather and no mob a test did not summon; a test environment can turn them on.
	 */
	private static GameRules flatGameRules() {
		GameRules rules = MinecraftServer.DEFAULT_GAME_RULES.get();
		rules.set(GameRules.SPAWN_MOBS, false, null);
		rules.set(GameRules.ADVANCE_WEATHER, false, null);
		return rules;
	}

	private WardServer(
			WardDaemon daemon,
			Thread serverThread,
			LevelStorageSource.LevelStorageAccess storageSource,
			PackRepository packs,
			WorldStem worldStem,
			Runner.Options options,
			boolean fromSave) {
		super(
				serverThread,
				storageSource,
				packs,
				worldStem,
				fromSave ? Optional.empty() : Optional.of(flatGameRules()),
				Proxy.NO_PROXY,
				DataFixers.getDataFixer(),
				WardServices.offline(),
				LoggingLevelLoadListener.forDedicatedServer(),
				false);
		this.daemon = daemon;
		this.options = options;
		this.fromSave = fromSave;
	}

	@Override
	protected boolean initServer() {
		this.setPlayerList(new PlayerList(
				this,
				this.registries(),
				this.playerDataStorage,
				new EmptyNotificationService()) {
			@Override
			protected void save(ServerPlayer player) {
			}
		});
		Gizmos.withCollector(GizmoCollector.NOOP);

		this.loadLevel();

		this.setAutoSave(false);

		Ward.LOGGER.info("Ward test server started");
		return true;
	}

	/**
	 * Nothing is saved: this override is what keeps level.dat from being written.
	 */
	@Override
	public boolean saveAllChunks(boolean silent, boolean flush, boolean force) {
		return true;
	}

	@Override
	protected void tickServer(BooleanSupplier haveTime) {
		if (this.daemon.clientGone()) {
			Ward.LOGGER.info("The client disconnected, stopping the run");
			this.ended = true;
			this.halt(false);
			return;
		}

		sendHeartbeat();
		super.tickServer(haveTime);

		// Vanilla stops ticking tests while the game is frozen
		if (!this.tickRateManager().runsNormally()) {
			GameTestTicker.SINGLETON.tick();
		}

		try {
			if (this.runner == null) {
				this.runner = switch (this.options) {
					case TestRunner.Options tests -> new TestRunner(this, tests, this.fromSave);
					case BenchRunner.Options bench -> new BenchRunner(this, bench);
				};
			}

			if (this.runner.tick()) {
				this.ended = true;
				this.halt(false);
			}
		} catch (CommandSyntaxException | RuntimeException e) {
			this.failure = e;
			this.halt(false);
		}
	}

	private void sendHeartbeat() {
		long now = System.nanoTime();
		if (this.lastHeartbeat != null && now - this.lastHeartbeat < HEARTBEAT_INTERVAL) return;
		this.lastHeartbeat = now;
		Reporter.send("heartbeat", new JsonObject());
	}

	@Override
	protected void waitUntilNextTick() {
		// Ticks would outrun the chunk workers: wait for them, one tick at most
		if (!this.isRunning() || !(Util.backgroundExecutor().service() instanceof ForkJoinPool workers)) {
			this.runAllTasks();
			return;
		}

		long deadline = Util.getNanos() + this.tickRateManager().nanosecondsPerTick();
		this.managedBlock(() -> {
			this.runAllTasks();
			return workers.isQuiescent() || Util.getNanos() >= deadline;
		});
	}

	@Override
	protected void stopServer() {
		try {
			GameTestTicker.SINGLETON.clear();
		} finally {
			super.stopServer();
		}
	}

	@Override
	protected void onServerExit() {
		try {
			super.onServerExit();
		} finally {
			this.daemon.runEnded(this.ended ? null : Objects.requireNonNullElseGet(
					this.failure,
					() -> new IllegalStateException("Server stopped before the run finished")));
		}
	}

	@Override
	protected void onServerCrash(CrashReport report) {
		super.onServerCrash(report);
		this.daemon.crashed(report.getException());
	}

	@Override
	public LevelBasedPermissionSet operatorUserPermissions() {
		return LevelBasedPermissionSet.OWNER;
	}

	@Override
	public PermissionSet getFunctionCompilationPermissions() {
		return LevelBasedPermissionSet.OWNER;
	}

	@Override
	public boolean shouldRconBroadcast() {
		return false;
	}

	@Override
	protected SampleLogger getTickTimeLogger() {
		return this.sampleLogger;
	}

	@Override
	public boolean isTickTimeLoggingEnabled() {
		return false;
	}

	@Override
	public SystemReport fillServerSystemReport(SystemReport systemReport) {
		systemReport.setDetail("Type", "Ward Server");
		return systemReport;
	}

	@Override
	public boolean isDedicatedServer() {
		return false;
	}

	@Override
	public int getRateLimitPacketsPerSecond() {
		return 0;
	}

	@Override
	public boolean useNativeTransport() {
		return false;
	}

	@Override
	public boolean isPublished() {
		return false;
	}

	@Override
	public boolean shouldInformAdmins() {
		return false;
	}

	@Override
	public boolean isSingleplayerOwner(NameAndId nameAndId) {
		return false;
	}

	@Override
	public int getMaxPlayers() {
		return 1;
	}

	@Override
	public <T> T getOrThrow(Key<T> key) {
		throw new UnsupportedOperationException("Data resources are unsupported on the ward server");
	}
}
