package dev.mcbookshelf.ward.mixin;

import java.util.Map;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.DynamicOps;
import org.slf4j.Logger;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import net.minecraft.core.Registry;
import net.minecraft.resources.FileToIdConverter;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.SimpleJsonResourceReloadListener;

import dev.mcbookshelf.ward.Reporter;
import dev.mcbookshelf.ward.coverage.DataCoverage;

/**
 * Loot data and advancements load through here, not through the registry loader.
 */
@Mixin(SimpleJsonResourceReloadListener.class)
public class SimpleJsonResourceReloadListenerMixin {
	@Unique
	private static final String SCAN = "scanDirectory(Lnet/minecraft/server/packs/resources/ResourceManager;Lnet/minecraft/resources/FileToIdConverter;Lcom/mojang/serialization/DynamicOps;Lcom/mojang/serialization/Codec;Ljava/util/Map;)V";

	/**
	 * What an element decodes is counted under the file it comes from.
	 */
	@WrapOperation(method = SCAN, at = @At(value = "INVOKE", target = "Lcom/mojang/serialization/Codec;parse(Lcom/mojang/serialization/DynamicOps;Ljava/lang/Object;)Lcom/mojang/serialization/DataResult;"))
	private static DataResult<?> tagElementDecode(
			Codec<?> codec,
			DynamicOps<?> ops,
			Object json,
			Operation<DataResult<?>> original,
			@Local(argsOnly = true) FileToIdConverter lister,
			@Local Map.Entry<Identifier, Resource> entry) {
		ResourceKey<?> key = ResourceKey.create(
				ResourceKey.<Registry<Object>>createRegistryKey(Identifier.withDefaultNamespace(lister.prefix())),
				lister.fileToId(entry.getKey()));
		DataResult<?> result = DataCoverage.track(key, entry.getValue(), json, () -> original.call(codec, ops, json));
		result.error().ifPresent(error -> Reporter.loadError(key.registry().toString(), key.identifier().toString(), error.message()));
		return result;
	}

	@WrapOperation(method = SCAN, at = @At(value = "INVOKE", target = "Lorg/slf4j/Logger;error(Ljava/lang/String;[Ljava/lang/Object;)V"))
	private static void catchReadError(
			Logger logger,
			String message,
			Object[] args,
			Operation<Void> original,
			@Local(argsOnly = true) FileToIdConverter lister) {
		original.call(logger, message, args);
		Reporter.loadError("minecraft:" + lister.prefix(), args[0].toString(), (Throwable) args[2]);
	}
}
