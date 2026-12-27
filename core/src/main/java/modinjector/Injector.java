package modinjector;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

import modinjector.ModReader.Code;
import net.fabricmc.loader.impl.FabricLoaderImpl;
import net.fabricmc.loader.impl.discovery.ModCandidateImpl;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.launch.GlobalProperties;
import org.spongepowered.asm.mixin.Mixins;

import static modinjector.AccessWideners.applyAccessWidener;
import static modinjector.BridgeInstaller.createBridge;
import static modinjector.BridgeInstaller.patchesApplied;
import static modinjector.ClassTools.depth;
import static modinjector.ClassTools.loadClass;
import static modinjector.ClassTools.readClass;
import static modinjector.ClassTools.supertypes;
import static modinjector.CodeRedirector.patchModClass;
import static modinjector.EventReplay.attempt;
import static modinjector.FinalFields.openWrittenFields;
import static modinjector.Game.field;
import static modinjector.Game.get;
import static modinjector.GameRewriter.watchChangedClasses;
import static modinjector.KeyMappings.redirectKeys;
import static modinjector.Linker.forgetAddedMethods;
import static modinjector.MethodOverrides.applyForcedOverrides;
import static modinjector.MethodOverrides.overriddenJdkNames;
import static modinjector.MixinApplier.delegate;
import static modinjector.MixinConfigs.collectMixins;
import static modinjector.MixinConfigs.initMixins;
import static modinjector.MixinConfigs.mixinConfigs;
import static modinjector.ModReader.checkDependencies;
import static modinjector.ModReader.readMod;
import static modinjector.ModReader.sortClasses;
import static modinjector.ModRegistry.register;
import static modinjector.Natives.deoptimizeReaders;
import static modinjector.Pictures.redirectPictures;
import static modinjector.Redefinitions.applyRedefinitions;
import static modinjector.Redefinitions.applyToMods;
import static modinjector.Redefinitions.collect;
import static modinjector.Redefinitions.discard;
import static modinjector.ReflectionPatcher.expose;
import static modinjector.ReflectionPatcher.exposeAgain;
import static modinjector.Environment.classLoader;

public final class Injector {

	private static boolean isStarted;

	/**
	 * Called from native code, once for each mod. The game notices nothing until {@link Redefinitions#applyRedefinitions}.
	 *
	 * @param jar - the whole mod with its nested jars
	 */
	public static void load(byte[] jar) {
		synchronized (Environment.class) {
			Runnable rollback = () -> {};
			Thread.currentThread().setContextClassLoader(Injector.class.getClassLoader()); // for ServiceLoader
			try {
				if (!isStarted) start();
				collect();
				rollback = snapshot();
				Rollback.add(Listeners.snapshot());

				Map<ModCandidateImpl, Map<String, byte[]>> mods = new LinkedHashMap<>();
				readMod(jar, "injected mod", mods);
				if (mods.isEmpty()) {
					System.out.println("[Injector] Nothing to load");
					return;
				}
				checkDependencies(mods.keySet());
				Method addMod = FabricLoaderImpl.class.getDeclaredMethod("addMod", ModCandidateImpl.class);
				addMod.setAccessible(true);
				for (ModCandidateImpl mod : mods.keySet()) addMod.invoke(FabricLoaderImpl.INSTANCE, mod); // mixin plugins already look for their mod
				Set<Class<?>> changed = applyMods(mods);
				applyToMods();
				EventReplay events = new EventReplay();
				boolean hasNewEntries = register(mods); // mixins are enabled last, otherwise the game would call them before the mod is ready
				applyRedefinitions();
				attempt(() -> catchUp(mods, changed, events, hasNewEntries));
				System.out.println("[Injector] Finished");
			} catch (Throwable throwable) {
				System.out.println("[Injector] The mod is not loaded, the game is not changed");
				throwable.printStackTrace();
				discard();
				rollback.run();
			} finally {
				discard();
			}
		}
	}

	/** The mod works already, here it gets what it has missed since the start of the game. An error can't undo the loading anymore. */
	private static void catchUp(Map<ModCandidateImpl, Map<String, byte[]>> mods, Set<Class<?>> changed, EventReplay events, boolean hasNewEntries) throws ReflectiveOperationException {
		patchesApplied();
		for (Class<?> target : changed) expose(target);
		Object client = Game.client();
		if (client != null) {
			((Executor) client).execute(() -> attempt(() -> SoundRestart.run(client, mods.values())));
			((Executor) client).execute(() -> attempt(() -> ConstructorHooks.run(client, mods)));
		}
		events.run();
		ResourceReload.run(mods, hasNewEntries);
	}

	private static void start() throws Exception {
		if (!classLoader.getClass().getName().endsWith("KnotClassLoader")) {
			throw new IllegalStateException("Loaded by " + classLoader + ", not by KnotClassLoader");
		}

		Method addUrlFwd = classLoader.getClass().getMethod("addUrlFwd", URL.class);
		addUrlFwd.setAccessible(true);
		addUrlFwd.invoke(classLoader, new URL("memory", "", -1, "/", new ModResources()));

		Object processor = MixinConfigs.mixinProcessor();
		field(processor.getClass(), "configs").set(processor, new CopyOnWriteArrayList<>(mixinConfigs())); // other threads load classes meanwhile
		GlobalProperties.put((GlobalProperties.Keys) get(Mixins.class, "CONFIGS_KEY"), new CopyOnWriteArraySet<>(Mixins.getConfigs()));
		field(FabricLoaderImpl.class, "mods").set(FabricLoaderImpl.INSTANCE, new CopyOnWriteArrayList<>(FabricLoaderImpl.INSTANCE.getAllMods())); // and look at mods

		Thread cleaner = new Thread(FieldStorage::clean, "Added fields cleaner");
		cleaner.setDaemon(true);
		cleaner.setPriority(Thread.MIN_PRIORITY);
		cleaner.start();
		isStarted = true;
	}

	/** The returned action restores everything, so that a broken mod does not affect the next ones. */
	private static Runnable snapshot() throws ReflectiveOperationException {
		return Rollback.snapshot(
				List.of((Map<?, ?>) loaderField("modMap"), (Map<?, ?>) loaderField("adapterMap"), (Map<?, ?>) get(loaderField("entrypointStorage"), "entryMap")),
				List.of((List<?>) loaderField("mods"), mixinConfigs())
		);
	}

	private static Object loaderField(String name) throws ReflectiveOperationException {
		Field field = FabricLoaderImpl.class.getDeclaredField(name);
		field.setAccessible(true);
		return field.get(FabricLoaderImpl.INSTANCE);
	}

	/** Prepares new versions of game classes, {@link Redefinitions#applyRedefinitions} enables them. */
	public static Set<Class<?>> applyMods(Map<ModCandidateImpl, Map<String, byte[]>> mods) throws Throwable {
		Field delegate = classLoader.getClass().getDeclaredField("delegate");
		delegate.setAccessible(true);

		Code code = new Code();
		mods.forEach((mod, files) -> sortClasses(mod, files, code));

		List<ClassNode> classes = code.classes().parallelStream().map(ClassTools::readClass).toList();
		for (ClassNode node : classes) {
			redirectKeys(node);
			redirectPictures(node);
			ModClasses.add(node);
		}
		Set<Class<?>> changed = collectMixins(code.mixins());
		addDependentTargets(changed);
		for (Map.Entry<ModCandidateImpl, Map<String, byte[]>> mod : mods.entrySet()) {
			String accessWidener = mod.getKey().getMetadata().getClassTweaker();
			if (accessWidener != null) applyAccessWidener(new String(mod.getValue().get(accessWidener), StandardCharsets.UTF_8));
		}

		List<Supplier<byte[]>> writers = classes.stream().map(node -> node.name).distinct()
				.sorted(Comparator.comparingInt(ClassTools::depth)) // parents before children
				.map(CodeRedirector::patchModClass).toList();
		byte[][] patched = writers.parallelStream().map(Supplier::get).toArray(byte[][]::new);
		for (byte[] bytecode : patched) loadClass(bytecode);
		System.out.println("[Injector] Loaded " + patched.length + " classes and " + code.mixins().size() + " mixins");

		changed.forEach(MethodOverrides::forgetOriginals);
		forgetAddedMethods();
		initMixins(delegate.get(classLoader), code.configs(), changed);
		applyForcedOverrides(changed);
		createBridge();
		openWrittenFields();
		FieldCarriers.create();
		if (AddedInterfaces.hasWrapped() || !overriddenJdkNames().isEmpty() || !FieldCarriers.replaced().isEmpty()) watchChangedClasses();
		if (AccessWideners.hasOpened()) deoptimizeReaders(new String[0]);
		for (Class<?> target : changed) exposeAgain(target);
		return changed;
	}

	/** Rebuilding a class removes jumps to the overrides in its subclasses, so the subclasses are applied again. */
	public static void addDependentTargets(Set<Class<?>> changed) {
		Set<Class<?>> dependent = new HashSet<>();
		for (Class<?> target : MixinConfigs.targets()) {
			for (Class<?> parent : supertypes(target, new LinkedHashSet<>())) if (changed.contains(parent)) dependent.add(target);
		}
		changed.addAll(dependent);
	}
}
