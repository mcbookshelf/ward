package dev.mcbookshelf.ward.test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.functions.CommandParser;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.FileToIdConverter;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.PreparableReloadListener;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;

import dev.mcbookshelf.ward.Reporter;
import dev.mcbookshelf.ward.Ward;

public class TestLibrary implements PreparableReloadListener {
	private static final FileToIdConverter TEST_FUNCTION_LISTER = new FileToIdConverter("test", ".mcfunction");

	private final TestRegistries registries;
	private final CommandParser.Provider<CommandSourceStack> parserProvider;

	public TestLibrary(HolderLookup.Provider registries, CommandParser.Provider<CommandSourceStack> parserProvider) {
		this.registries = new TestRegistries(registries);
		this.parserProvider = parserProvider;
	}

	@Override
	public CompletableFuture<Void> reload(
			SharedState currentReload,
			Executor taskExecutor,
			PreparationBarrier preparationBarrier,
			Executor reloadExecutor) {
		ResourceManager manager = currentReload.resourceManager();
		CompletableFuture<RegistryAccess.Frozen> registryLoad = this.registries.load(manager, taskExecutor);
		CompletableFuture<Map<Identifier, TestFunction>> tests = CompletableFuture.supplyAsync(() -> parse(manager), taskExecutor);

		return CompletableFuture.allOf(registryLoad, tests)
				.thenCompose(preparationBarrier::wait)
				.thenAcceptAsync((_) -> this.registries.register(registryLoad.join(), tests.join()), reloadExecutor);
	}

	private Map<Identifier, TestFunction> parse(ResourceManager manager) {
		Map<Identifier, TestFunction> tests = new ConcurrentHashMap<>();

		TEST_FUNCTION_LISTER.listMatchingResources(manager).entrySet().parallelStream().forEach(entry -> {
			Identifier id = TEST_FUNCTION_LISTER.fileToId(entry.getKey());

			try {
				List<TestFunction> cases = TestFunction.fromLines(id, this.parserProvider, readLines(entry.getValue()));

				for (int index = 0; index < cases.size(); index++) {
					TestFunction test = cases.get(index);
					// A case is registered under the id of its file and its position, as vanilla does for a macro
					Identifier key = test.arguments() == null ? id : id.withSuffix("/" + (index + 1));

					if (tests.putIfAbsent(key, test) != null) {
						throw new IllegalArgumentException("The id " + key + " is used by two tests");
					}
				}
			} catch (RuntimeException e) {
				Ward.LOGGER.error("Failed to load test {}", id, e);
				Reporter.loadError("ward:test", id.toString(), e);
			}
		});

		return tests;
	}

	private static List<String> readLines(Resource resource) {
		try (BufferedReader reader = resource.openAsReader()) {
			return reader.lines().toList();
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}
}
