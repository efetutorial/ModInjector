package modinjector;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.loader.api.EntrypointException;
import net.fabricmc.loader.api.LanguageAdapter;
import net.fabricmc.loader.api.entrypoint.EntrypointContainer;
import net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint;
import net.fabricmc.loader.impl.FabricLoaderImpl;
import net.fabricmc.loader.impl.ModContainerImpl;
import net.fabricmc.loader.impl.discovery.ModCandidateImpl;
import net.fabricmc.loader.impl.entrypoint.EntrypointStorage;
import net.fabricmc.loader.impl.metadata.EntrypointMetadata;

import static modinjector.Assets.addAssets;
import static modinjector.Assets.call;
import static modinjector.Environment.classLoader;

public final class ModRegistry {

	/**
	 * Registers mods in Fabric, adds their resources and calls entrypoints.
	 *
	 * @return whether there are new blocks, items and so on
	 */
	public static boolean register(Map<ModCandidateImpl, Map<String, byte[]>> mods) throws Throwable {
		FabricLoaderImpl loader = FabricLoaderImpl.INSTANCE;
		Field storageField = FabricLoaderImpl.class.getDeclaredField("entrypointStorage");
		Field adaptersField = FabricLoaderImpl.class.getDeclaredField("adapterMap");
		storageField.setAccessible(true);
		adaptersField.setAccessible(true);
		EntrypointStorage storage = (EntrypointStorage) storageField.get(loader);
		@SuppressWarnings("unchecked")
		Map<String, LanguageAdapter> adapters = (Map<String, LanguageAdapter>) adaptersField.get(loader);
		Class<?> entrypointClass = Class.forName("net.fabricmc.loader.impl.metadata.V1ModMetadata$EntrypointMetadataImpl");
		Constructor<?> entrypointConstructor = entrypointClass.getDeclaredConstructor(String.class, String.class);
		entrypointConstructor.setAccessible(true);

		for (ModCandidateImpl mod : mods.keySet()) {
			for (Map.Entry<String, String> adapter : mod.getMetadata().getLanguageAdapterDefinitions().entrySet()) {
				Class<?> adapterClass = Class.forName(adapter.getValue(), true, classLoader);
				adapters.put(adapter.getKey(), (LanguageAdapter) adapterClass.getDeclaredConstructor().newInstance());
			}
		}
		for (ModCandidateImpl mod : mods.keySet()) {
			ModContainerImpl container = (ModContainerImpl) loader.getModContainer(mod.getId()).get();
			for (String key : mod.getMetadata().getEntrypointKeys()) {
				for (EntrypointMetadata entrypoint : mod.getMetadata().getEntrypoints(key)) {
					String[] value = entrypoint.getValue().split("::", 2);
					value[0] = TypeNames.current(value[0].replace('.', '/')).replace('/', '.');
					Object renamed = entrypointConstructor.newInstance(entrypoint.getAdapter(), String.join("::", value));
					storage.add(container, key, (EntrypointMetadata) renamed, adapters);
				}
			}
		}

		boolean isClient = loader.getEnvironmentType() == EnvType.CLIENT;
		if (isClient) addAssets(mods);
		Registries registries = openRegistries();
		boolean hasNewEntries = false;
		try {
			callEntrypoints(mods, "preLaunch", PreLaunchEntrypoint.class, PreLaunchEntrypoint::onPreLaunch);
			callEntrypoints(mods, "main", ModInitializer.class, ModInitializer::onInitialize);
			if (isClient) callEntrypoints(mods, "client", ClientModInitializer.class, ClientModInitializer::onInitializeClient);
			else callEntrypoints(mods, "server", DedicatedServerModInitializer.class, DedicatedServerModInitializer::onInitializeServer);
		} finally {
			if (registries != null) hasNewEntries = registries.close();
		}
		return hasNewEntries;
	}

	private static Registries openRegistries() {
		try {
			return Registries.open();
		} catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
			System.out.println("[Injector] New blocks and items are not supported in this version of the game: " + e);
			return null;
		}
	}

	public static <T> void callEntrypoints(Map<ModCandidateImpl, Map<String, byte[]>> mods, String key, Class<T> type, Consumer<T> call) {
		if (mods.keySet().stream().allMatch(mod -> mod.getMetadata().getEntrypoints(key).isEmpty())) return;
		List<EntrypointContainer<T>> containers;
		try {
			containers = FabricLoaderImpl.INSTANCE.getEntrypointContainers(key, type);
		} catch (EntrypointException e) {
			System.out.println("[Injector] Entrypoint " + key + " can't be created");
			e.printStackTrace();
			return;
		}
		for (EntrypointContainer<T> container : containers) {
			String id = container.getProvider().getMetadata().getId();
			if (mods.keySet().stream().noneMatch(mod -> mod.getId().equals(id))) continue;
			try {
				call.accept(container.getEntrypoint());
			} catch (Throwable e) {
				System.out.println("[Injector] Entrypoint " + key + " of " + id + " failed, the mod may not work");
				e.printStackTrace();
			}
		}
	}
}
