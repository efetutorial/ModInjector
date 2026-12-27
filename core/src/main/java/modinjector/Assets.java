package modinjector;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import net.fabricmc.loader.impl.FabricLoaderImpl;
import net.fabricmc.loader.impl.discovery.ModCandidateImpl;

import static modinjector.ClassTools.findClass;
import static modinjector.EventReplay.attempt;
import static modinjector.MixinApplier.code;

public final class Assets {

	/**
	 * Reloading all resources would take seconds, so the mod is added to the packs that are already open. Textures and other files
	 * that the game reads on demand, as well as translations, appear at once; atlases, models and sounds need F3 + T.
	 */
	public static void addAssets(Map<ModCandidateImpl, Map<String, byte[]>> mods) {
		List<ModCandidateImpl> added = new ArrayList<>();
		mods.forEach((mod, files) -> {
			if (files.keySet().stream().anyMatch(name -> name.startsWith("assets/"))) added.add(mod);
		});
		if (added.isEmpty()) return;

		try {
			String resources = "net/minecraft/server/packs/", language = "net/minecraft/client/resources/language/";
			Object game = call(findClass("net/minecraft/client/Minecraft"), null, "getInstance");
			Object manager = call(game.getClass(), game, "getResourceManager");
			Class<?> locationClass = findClass(resources + "PackLocationInfo"), sourceClass = findClass(resources + "repository/PackSource");

			List<Object> packs = new ArrayList<>(((Stream<?>) call(manager.getClass(), manager, "listPacks")).collect(Collectors.toList()));
			for (ModCandidateImpl mod : added) {
				Object title = findClass("net/minecraft/network/chat/Component").getMethod("literal", String.class)
						.invoke(null, mod.getMetadata().getName());
				Object source = sourceClass.getField("BUILT_IN").get(null);
				Object location = locationClass.getConstructors()[0].newInstance(mod.getId(), title, source, Optional.empty());
				Path root = FabricLoaderImpl.INSTANCE.getModContainer(mod.getId()).get().getRootPaths().get(0);
				packs.add(findClass(resources + "PathPackResources").getConstructor(locationClass, Path.class).newInstance(location, root));
			}
			Class<?> typeClass = findClass(resources + "PackType"), managerClass = findClass(resources + "resources/MultiPackResourceManager");
			Object type = typeClass.getField("CLIENT_RESOURCES").get(null);
			Object merged = managerClass.getConstructor(typeClass, List.class).newInstance(type, packs);
			Field current = manager.getClass().getDeclaredField("resources");
			current.setAccessible(true);
			Object before = current.get(manager);
			Rollback.add(() -> attempt(() -> current.set(manager, before)));
			current.set(manager, merged);

			if (added.stream().noneMatch(mod -> mods.get(mod).keySet().stream().anyMatch(name -> name.matches("assets/[^/]+/lang/.*")))) return;
			Object languages = call(game.getClass(), game, "getLanguageManager");
			String code = (String) call(languages.getClass(), languages, "getSelected");
			Object old = call(findClass("net/minecraft/locale/Language"), null, "getInstance");
			List<String> codes = code.equals("en_us") ? Collections.singletonList(code) : Arrays.asList("en_us", code);
			Object loaded = findClass(language + "ClientLanguage")
					.getMethod("loadFrom", findClass(resources + "resources/ResourceManager"), List.class, boolean.class)
					.invoke(null, manager, codes, call(old.getClass(), old, "isDefaultRightToLeft"));
			Method inject = findClass("net/minecraft/locale/Language").getMethod("inject", findClass("net/minecraft/locale/Language"));
			Rollback.add(() -> attempt(() -> inject.invoke(null, old)));
			inject.invoke(null, loaded);
		} catch (Throwable e) {
			System.out.println("[Injector] Assets will appear after F3 + T: " + e);
		}
	}

	public static Object call(Class<?> owner, Object self, String name) throws ReflectiveOperationException {
		return owner.getMethod(name).invoke(self);
	}
}
