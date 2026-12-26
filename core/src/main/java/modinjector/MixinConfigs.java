package modinjector;

import java.io.File;
import java.io.StringReader;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.spongepowered.asm.mixin.FabricUtil;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.Mixins;
import org.spongepowered.asm.mixin.extensibility.IMixinConfig;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigSource;
import org.spongepowered.asm.mixin.transformer.Config;
import org.spongepowered.asm.mixin.transformer.ext.Extensions;
import org.spongepowered.asm.service.IMixinService;
import org.spongepowered.asm.service.MixinService;

import static modinjector.ClassTools.findClass;
import static modinjector.ClassTools.bytesAfterMixins;
import static modinjector.ClassTools.printDebugClasses;
import static modinjector.ClassTools.readClass;
import static modinjector.ClassTools.supertypes;
import static modinjector.MethodOverrides.overrideInherited;
import static modinjector.MixinApplier.delegate;
import static modinjector.MixinApplier.postApply;
import static modinjector.ModResources.modResources;
import static modinjector.Redefinitions.classBytes;
import static modinjector.Redefinitions.redefineClass;
import static modinjector.State.accessors;
import static modinjector.State.classLoader;
import static modinjector.State.erased;
import static modinjector.State.mixinsMap;
import static modinjector.State.modClasses;
import static modinjector.State.modIds;
import static modinjector.State.proxied;
import static modinjector.State.targets;

public final class MixinConfigs {

	public static Object mixinProcessor() throws ReflectiveOperationException {
		Field delegateField = classLoader.getClass().getDeclaredField("delegate");
		delegateField.setAccessible(true);
		Object delegate = delegateField.get(classLoader);
		Field transformerField = delegate.getClass().getDeclaredField("mixinTransformer");
		transformerField.setAccessible(true);
		Object transformer = transformerField.get(delegate);
		Field processorField = transformer.getClass().getDeclaredField("processor");
		processorField.setAccessible(true);
		return processorField.get(transformer);
	}

	public static List<?> mixinConfigs() throws ReflectiveOperationException {
		Object processor = mixinProcessor();
		Field configs = processor.getClass().getDeclaredField("configs");
		configs.setAccessible(true);
		return (List<?>) configs.get(processor);
	}

	// MIXINS

	/** Remembers mixins, their targetClasses and the interfaces they add. Returns the targetClasses. */
	public static Set<Class<?>> collectMixins(List<byte[]> mixins) throws Exception {
		Set<Class<?>> found = new HashSet<>();
		Map<ClassNode, List<String>> nodes = new LinkedHashMap<>();
		for (byte[] mixin : mixins) {
			ClassNode node = readClass(mixin);
			List<String> names = new ArrayList<>();
			for (String target : mixinTargets(node)) {
				try {
					found.add(findClass(target));
					names.add(target);
				} catch (ClassNotFoundException | NoClassDefFoundError e) {
					System.out.println("[Injector] " + node.name + " skips " + target + ", there is no such class");
				}
			}
			if (names.isEmpty()) continue;
			nodes.put(node, names);
			mixinsMap.put(node.name, mixin);
			modClasses.put(node.name, node);
		}
		targets.addAll(found);

		for (Map.Entry<ClassNode, List<String>> entry : nodes.entrySet()) {
			ClassNode node = entry.getKey();
			if ((node.access & Opcodes.ACC_INTERFACE) != 0) hideInterface(node.name, entry.getValue());
			else for (String itf : node.interfaces) addInterface(itf, entry.getValue());
		}
		return found;
	}

	public static void hideInterface(String name, List<String> names) {
		accessors.computeIfAbsent(name, k -> new CopyOnWriteArrayList<>()).addAll(names);
		erased.put(name, "java/lang/Object");
	}

	public static void addInterface(String name, List<String> names) throws ClassNotFoundException {
		ClassNode node = modClasses.get(name);
		if (node == null) {
			Class<?> itf = findClass(name);
			List<String> missing = new ArrayList<>(names);
			for (String target : names) if (itf.isAssignableFrom(findClass(target))) missing.remove(target);
			if (missing.isEmpty()) return;

			proxied.computeIfAbsent(name, k -> new CopyOnWriteArrayList<>()).addAll(missing);
			for (Class<?> parent : itf.getInterfaces()) addInterface(Type.getInternalName(parent), missing);
			return;
		}

		// A lambda needs the real type of the interface, so such an interface can't be replaced with Object
		if (modClasses.values().stream().anyMatch(c -> isLambdaIn(name, c))) proxied.computeIfAbsent(name, k -> new CopyOnWriteArrayList<>()).addAll(names);
		else hideInterface(name, names);
		for (String parent : node.interfaces) addInterface(parent, names);
	}

	public static boolean isLambdaIn(String itf, ClassNode node) {
		for (MethodNode method : node.methods) {
			for (AbstractInsnNode insn : method.instructions) {
				if (insn instanceof InvokeDynamicInsnNode && ((InvokeDynamicInsnNode) insn).desc.endsWith(")L" + itf + ";")) return true;
			}
		}
		return false;
	}

	public static List<String> mixinTargets(ClassNode mixin) {
		List<String> targets = new ArrayList<>();
		if (mixin.invisibleAnnotations == null) return targets;

		for (AnnotationNode annotation : mixin.invisibleAnnotations) {
			if (!annotation.desc.equals("Lorg/spongepowered/asm/mixin/Mixin;") || annotation.values == null) continue;

			for (int i = 0; i < annotation.values.size(); i += 2) {
				if (!(annotation.values.get(i + 1) instanceof List)) continue; // priority, remap
				for (Object target : (List<?>) annotation.values.get(i + 1)) { // value = Type, targets = String
					targets.add(target instanceof Type type ? type.getInternalName() : target.toString().replace('.', '/'));
				}
			}
		}
		return targets;
	}

	/**
	 * @param knotClassDelegate instance KnotClassDelegate.class
	 * @param configs           - mixin configs: name -> {content, mod id}
	 * @param changed           - classes that mixins have to be applied to
	 */
	public static void initMixins(Object knotClassDelegate, Map<String, String[]> configs, Set<Class<?>> changed) throws Exception {
		if (changed.isEmpty()) return;
		Object processor = mixinProcessor();
		Field pendingField = processor.getClass().getDeclaredField("pendingConfigs");
		pendingField.setAccessible(true);
		@SuppressWarnings("unchecked")
		List<Object> pendingConfigs = (List<Object>) pendingField.get(processor);

		for (Map.Entry<String, String[]> config : configs.entrySet()) {
			Object mixinConfig = registerConfig(config.getKey(), config.getValue()[0], config.getValue()[1]);
			if (mixinConfig != null) pendingConfigs.add(mixinConfig);
		}

		Field extensionsField = processor.getClass().getDeclaredField("extensions");
		extensionsField.setAccessible(true);
		Method prepareConfigsMethod = processor.getClass().getDeclaredMethod("prepareConfigs", MixinEnvironment.class, Extensions.class);
		prepareConfigsMethod.setAccessible(true);
		prepareConfigsMethod.invoke(processor, MixinEnvironment.getCurrentEnvironment(), extensionsField.get(processor));

		Map<Class<?>, byte[]> bytesAfter = new HashMap<>();
		for (Class<?> klass : changed) bytesAfter.put(klass, bytesAfterMixins(knotClassDelegate, klass.getName()));

		List<Class<?>> keys = new ArrayList<>(bytesAfter.keySet()); // parents before children
		keys.sort(Comparator.comparingInt(klass -> supertypes(klass, new HashSet<>()).size()));

		for (Class<?> aClass : keys) {
			byte[] before = classBytes(aClass);
			if (printDebugClasses) Files.write(new File("before_us_mixins.class").toPath(), before);
			redefineClass(aClass, postApply(readClass(before), readClass(bytesAfter.get(aClass))));
			overrideInherited(aClass);
		}
	}

	public static Object registerConfig(String name, String content, String modId) throws Exception {
		JsonObject json = new Gson().fromJson(content, JsonObject.class);
		json.addProperty("required", false);
		Class<?> mixinConfigClazz = Class.forName("org.spongepowered.asm.mixin.transformer.MixinConfig");
		// Mixin has its own version of Gson that reads everything in a different way.
		// It is used here because the config would be empty without it
		Object mixinConfig = new org.spongepowered.include.com.google.gson.Gson().fromJson(new StringReader(json.toString()), mixinConfigClazz);

		Method onLoad = mixinConfigClazz.getDeclaredMethod("onLoad", IMixinService.class, String.class, MixinEnvironment.class, IMixinConfigSource.class);
		onLoad.setAccessible(true);
		String uniqueName = modId + "_" + System.currentTimeMillis() + "_" + name;
		modResources.put(uniqueName, content.getBytes(StandardCharsets.UTF_8)); // MixinExtras reads the config again on its own
		if (!(boolean) onLoad.invoke(mixinConfig, MixinService.getService(), uniqueName, MixinEnvironment.getDefaultEnvironment(), (IMixinConfigSource) null)) {
			System.out.println("[Injector] Mixin rejected config " + name + " of " + modId);
			return null;
		}
		((IMixinConfig) mixinConfig).decorate(FabricUtil.KEY_MOD_ID, modId);
		modIds.add(modId);

		Method selectMethod = mixinConfigClazz.getDeclaredMethod("select", MixinEnvironment.class);
		selectMethod.setAccessible(true);
		selectMethod.invoke(mixinConfig, MixinEnvironment.getCurrentEnvironment());
		Method onSelectMethod = mixinConfigClazz.getDeclaredMethod("onSelect");
		onSelectMethod.setAccessible(true);
		onSelectMethod.invoke(mixinConfig);

		Method getHandleMethod = mixinConfigClazz.getDeclaredMethod("getHandle");
		getHandleMethod.setAccessible(true);
		Method registerConfiguration = Mixins.class.getDeclaredMethod("registerConfiguration", Config.class);
		registerConfiguration.setAccessible(true);
		registerConfiguration.invoke(null, getHandleMethod.invoke(mixinConfig));
		return mixinConfig;
	}
}
