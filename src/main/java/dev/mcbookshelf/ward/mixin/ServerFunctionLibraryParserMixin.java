package dev.mcbookshelf.ward.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import net.minecraft.resources.Identifier;
import net.minecraft.util.ProblemReporter;

import dev.mcbookshelf.ward.Reporter;
import dev.mcbookshelf.ward.test.TestFunction;

/**
 * The parser of one function file, which a test file borrows.
 */
@Mixin(targets = "net.minecraft.server.ServerFunctionLibrary$1")
public class ServerFunctionLibraryParserMixin implements TestFunction.KindHolder {
	@Shadow
	@Final
	Identifier val$id;

	@Unique
	private String ward$kind = "minecraft:function";

	@Override
	public void ward$kind(String kind) {
		this.ward$kind = kind;
	}

	/**
	 * Vanilla only logs a warning. An error fails the file, and is reported from there.
	 */
	@WrapOperation(method = "close", at = @At(value = "INVOKE", target = "Lnet/minecraft/util/ProblemReporter$Collector;hasAnyProblems()Z"))
	private boolean reportWarnings(ProblemReporter.Collector problems, Operation<Boolean> original) {
		problems.forEach((path, problem) -> {
			if (!problem.isError()) {
				String message = path.isEmpty() ? problem.description() : String.format("%s (at %s)", problem.description(), path);
				Reporter.loadWarning(this.ward$kind, this.val$id.toString(), message);
			}
		});

		return original.call(problems);
	}
}
