package modinjector;

import java.util.Collection;
import java.util.Map;

import static modinjector.Game.invoke;
import static modinjector.InjectorAnnotations.changes;
import static modinjector.MixinConfigs.mixinsOf;

/** Mods that change the start of the sound engine have missed it, so it starts again, as after choosing another sound device. */
final class SoundRestart {

	/** Class -> its method that runs only when the engine starts. */
	private static final Map<String, String> START = Map.of(
			"net/minecraft/client/sounds/SoundEngine", "loadLibrary",
			"com/mojang/blaze3d/audio/Library", "init"
	);

	static void run(Object client, Collection<Map<String, byte[]>> mods) throws ReflectiveOperationException {
		boolean isNeeded = START.entrySet().stream().anyMatch(start -> mods.stream()
				.flatMap(files -> mixinsOf(files, start.getKey()).stream()).flatMap(mixin -> mixin.methods.stream())
				.anyMatch(injector -> changes(injector, start.getValue())));
		if (isNeeded) invoke(invoke(client, "getSoundManager"), "reload");
	}
}
