package modinjector;

import java.lang.ref.SoftReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import net.fabricmc.loader.impl.FabricLoaderImpl;
import net.fabricmc.loader.impl.discovery.ModCandidateImpl;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;

import static modinjector.AccessWideners.applyAccessWidener;
import static modinjector.AccessWideners.opened;
import static modinjector.AddedFields.addedDefaults;
import static modinjector.AddedFields.cleanFields;
import static modinjector.AddedFields.initializers;
import static modinjector.BridgeInstaller.createBridge;
import static modinjector.ClassTools.classWriterConstructor;
import static modinjector.ClassTools.depth;
import static modinjector.ClassTools.findClass;
import static modinjector.ClassTools.generateFixedWriter;
import static modinjector.ClassTools.loadClasses;
import static modinjector.ClassTools.readClass;
import static modinjector.ClassTools.supertypes;
import static modinjector.CodeRedirector.dynamicCall;
import static modinjector.CodeRedirector.patchModClass;
import static modinjector.FinalFields.constants;
import static modinjector.FinalFields.openWrittenFields;
import static modinjector.FinalFields.written;
import static modinjector.GameRewriter.watchChangedClasses;
import static modinjector.KeyMappings.redirectKeys;
import static modinjector.Linker.addedMethods;
import static modinjector.MethodOverrides.OVERRIDE;
import static modinjector.MethodOverrides.forcedOverrides;
import static modinjector.MethodOverrides.originals;
import static modinjector.MethodOverrides.override;
import static modinjector.MethodOverrides.overrides;
import static modinjector.MethodOverrides.virtualOverrides;
import static modinjector.MixinApplier.appliedInitializers;
import static modinjector.MixinApplier.delegate;
import static modinjector.MixinConfigs.collectMixins;
import static modinjector.MixinConfigs.initMixins;
import static modinjector.MixinConfigs.mixinConfigs;
import static modinjector.ModReader.checkDependencies;
import static modinjector.ModReader.readMod;
import static modinjector.ModReader.sortClasses;
import static modinjector.ModRegistry.register;
import static modinjector.ModResources.generateMemoryURLConnection;
import static modinjector.ModResources.modResources;
import static modinjector.ModResources.urlMemoryConnectionConstructor;
import static modinjector.Natives.deoptimizeReaders;
import static modinjector.Natives.trustedLookup;
import static modinjector.Redefinitions.applyRedefinitions;
import static modinjector.Redefinitions.pending;
import static modinjector.ReflectionPatcher.expose;
import static modinjector.ReflectionPatcher.exposed;
import static modinjector.ReflectionPatcher.holderHistory;
import static modinjector.ReflectionPatcher.memberHolders;
import static modinjector.ReflectionPatcher.members;
import static modinjector.State.accessors;
import static modinjector.State.classLoader;
import static modinjector.State.erased;
import static modinjector.State.handlers;
import static modinjector.State.mixinsMap;
import static modinjector.State.modClasses;
import static modinjector.State.proxied;
import static modinjector.State.renamed;
import static modinjector.State.targets;
import static modinjector.State.trusted;

public final class Injector {

	/**
	 * Called from native code, once for each mod. The game notices nothing until {@link Redefinitions#applyRedefinitions}.
	 *
	 * @param jar - the whole mod with its nested jars
	 */
	public static void load(byte[] jar) {
		synchronized (State.class) {
			Runnable rollback = () -> {};
			Thread.currentThread().setContextClassLoader(Injector.class.getClassLoader()); // for ServiceLoader
			try {
				if (classLoader == null) start();
				pending = new LinkedHashMap<>();
				rollback = snapshot();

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
				EventReplay events = new EventReplay();
				boolean hasNewEntries = register(mods); // mixins are enabled last, otherwise the game would call them before the mod is ready
				applyRedefinitions();
				for (Class<?> target : changed) expose(target);
				events.run();
				ResourceReload.run(mods, hasNewEntries);
				System.out.println("[Injector] Finished");
			} catch (Throwable throwable) {
				System.out.println("[Injector] The mod is not loaded, the game is not changed");
				throwable.printStackTrace();
				rollback.run();
			} finally {
				pending = null;
			}
		}
	}

	public static void start() throws Exception {
		classLoader = Injector.class.getClassLoader();
		if (!classLoader.getClass().getName().endsWith("KnotClassLoader")) throw new IllegalStateException("Loaded by " + classLoader + ", not by KnotClassLoader");
		trusted = trustedLookup();

		// Нужно, потому что когда происходит COMPUTE_FRAMES
		// классрайтер пытается взять классы под ремапом из
		// своего лоадера (который его загрузил), а их там нет
		loadClasses(new byte[][] {generateFixedWriter()}, clazz -> {
			try {
				//noinspection unchecked
				classWriterConstructor = (Constructor<ClassWriter>) clazz.getDeclaredConstructor(int.class, ClassLoader.class);
			} catch (NoSuchMethodException e) {
				throw new RuntimeException(e);
			}
		});
		loadClasses(new byte[][] {generateMemoryURLConnection()}, clazz -> {
			try {
				urlMemoryConnectionConstructor = clazz.getDeclaredConstructor(URL.class, byte[].class);
			} catch (NoSuchMethodException e) {
				throw new RuntimeException(e);
			}
		});
		Method addUrlFwd = classLoader.getClass().getMethod("addUrlFwd", URL.class);
		addUrlFwd.setAccessible(true);
		addUrlFwd.invoke(classLoader, new URL("memory", "", -1, "/", new ModResources()));

		Thread cleaner = new Thread(AddedFields::cleanFields, "Added fields cleaner");
		cleaner.setDaemon(true);
		cleaner.setPriority(Thread.MIN_PRIORITY);
		cleaner.start();
	}

	/** Restores everything, so that a broken mod does not affect the next ones. */
	public static Runnable snapshot() throws Exception {
		List<Runnable> actions = new ArrayList<>();
		Field modMap = FabricLoaderImpl.class.getDeclaredField("modMap"), modList = FabricLoaderImpl.class.getDeclaredField("mods");
		modMap.setAccessible(true);
		modList.setAccessible(true);
		for (Map<?, ?> map : Arrays.asList((Map<?, ?>) modMap.get(FabricLoaderImpl.INSTANCE), mixinsMap, modResources, modClasses, erased, accessors, handlers, addedDefaults, initializers, members, exposed, memberHolders, virtualOverrides, proxied, originals, renamed, appliedInitializers)) {
			@SuppressWarnings("unchecked")
			Map<Object, Object> current = (Map<Object, Object>) map;
			Map<Object, Object> copy = new HashMap<>(current);
			copy.replaceAll((key, value) -> value instanceof CopyOnWriteArrayList ? new CopyOnWriteArrayList<>((List<?>) value) : value);
			actions.add(() -> {
				current.keySet().retainAll(copy.keySet());
				current.putAll(copy);
			});
		}
		for (Collection<?> collection : Arrays.asList(targets, overrides, written, forcedOverrides, holderHistory, mixinConfigs(), (List<?>) modList.get(FabricLoaderImpl.INSTANCE))) {
			@SuppressWarnings("unchecked")
			Collection<Object> current = (Collection<Object>) collection;
			List<Object> copy = new ArrayList<>(current);
			actions.add(() -> {
				current.clear();
				current.addAll(copy);
			});
		}
		return () -> actions.forEach(Runnable::run);
	}

	/** Prepares new versions of game classes, {@link Redefinitions#applyRedefinitions} enables them. */
	public static Set<Class<?>> applyMods(Map<ModCandidateImpl, Map<String, byte[]>> mods) throws Throwable {
		Field delegate = classLoader.getClass().getDeclaredField("delegate");
		delegate.setAccessible(true);

		Map<String, String[]> configs = new LinkedHashMap<>(); // name -> {content, mod id}
		List<byte[]> mixins = new ArrayList<>(), others = new ArrayList<>();
		mods.forEach((mod, files) -> sortClasses(mod, files, configs, mixins, others));

		for (byte[] bytecode : others) {
			ClassNode node = readClass(bytecode);
			redirectKeys(node);
			modClasses.put(node.name, node);
		}
		Set<Class<?>> changed = collectMixins(mixins);
		addDependentTargets(changed);
		for (Map.Entry<ModCandidateImpl, Map<String, byte[]>> mod : mods.entrySet()) {
			String accessWidener = mod.getKey().getMetadata().getClassTweaker();
			if (accessWidener != null) applyAccessWidener(new String(mod.getValue().get(accessWidener), StandardCharsets.UTF_8));
		}

		others.sort(Comparator.comparingInt(bytecode -> depth(new ClassReader(bytecode).getClassName()))); // parents before children
		byte[][] patched = new byte[others.size()][];
		for (int i = 0; i < patched.length; i++) patched[i] = patchModClass(readClass(others.get(i)));
		loadClasses(patched, null);
		System.out.println("[Injector] Loaded " + patched.length + " classes and " + mixins.size() + " mixins");

		for (Class<?> target : changed) originals.keySet().removeIf(method -> method.startsWith(Type.getInternalName(target) + "."));
		addedMethods.values().forEach(Map::clear);
		initMixins(delegate.get(classLoader), configs, changed);
		for (String[] o : forcedOverrides) {
			if (o[4] != null && !changed.contains(findClass(o[0]))) continue;
			o[4] = "applied";
			String child = renamed.getOrDefault(o[3], o[3]);
			override(findClass(o[0]), o[1], o[2], child, dynamicCall("(L" + o[0] + ";" + o[2].substring(1), Opcodes.INVOKEVIRTUAL, child, o[1] + OVERRIDE, o[2], child));
		}
		createBridge();
		openWrittenFields();
		if (!proxied.isEmpty() || !virtualOverrides.isEmpty() || !constants.isEmpty()) watchChangedClasses();
		if (!opened.isEmpty()) deoptimizeReaders(new String[0]);
		for (Class<?> target : changed) {
			members.remove(target);
			exposed.remove(target);
			trusted.findSetter(Class.class, "reflectionData", SoftReference.class).invoke(target, (SoftReference<?>) null);
			expose(target);
		}
		return changed;
	}

	/** Rebuilding a class removes jumps to the overrides in its subclasses, so the subclasses are applied again. */
	public static void addDependentTargets(Set<Class<?>> changed) {
		Set<Class<?>> dependent = new HashSet<>();
		for (Class<?> target : targets) {
			for (Class<?> parent : supertypes(target, new LinkedHashSet<>())) if (changed.contains(parent)) dependent.add(target);
		}
		changed.addAll(dependent);
	}
}
