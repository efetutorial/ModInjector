package modinjector;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.fabricmc.api.EnvType;
import net.fabricmc.loader.api.metadata.ModDependency;
import net.fabricmc.loader.impl.FabricLoaderImpl;
import net.fabricmc.loader.impl.discovery.ModCandidateImpl;
import net.fabricmc.loader.impl.launch.FabricLauncherBase;
import net.fabricmc.loader.impl.metadata.DependencyOverrides;
import net.fabricmc.loader.impl.metadata.LoaderModMetadata;
import net.fabricmc.loader.impl.metadata.ModMetadataParser;
import net.fabricmc.loader.impl.metadata.NestedJarEntry;
import net.fabricmc.loader.impl.metadata.VersionOverrides;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;


public final class ModReader {

	/** Loom adds it to the metadata that it makes for an ordinary Java library inside a mod. */
	private static final String LIBRARY_MARK = "fabric-loom:generated";

	/**
	 * A mixin config.
	 *
	 * @param parent - name of the config whose settings it inherits, null if there is none
	 */
	record ConfigFile(String content, String modId, String parent) {}

	/** Bytecode of the loaded mods and their mixin configs by name. */
	record Code(Map<String, ConfigFile> configs, List<byte[]> mixins, List<byte[]> classes) {

		Code() {
			this(new LinkedHashMap<>(), new ArrayList<>(), new ArrayList<>());
		}
	}

	public static void readMod(byte[] jar, String name, Map<ModCandidateImpl, Map<String, byte[]>> mods) throws Exception {
		readMod(jar, name, true, mods);
	}

	/** @return null if there is nothing to load */
	private static ModCandidateImpl readMod(byte[] jar, String name, boolean isRoot, Map<ModCandidateImpl, Map<String, byte[]>> mods) throws Exception {
		FabricLoaderImpl loader = FabricLoaderImpl.INSTANCE;
		Map<String, byte[]> files = readJar(jar);
		if (!files.containsKey("fabric.mod.json")) {
			System.out.println("[Injector] No fabric.mod.json in " + name);
			return null;
		}
		LoaderModMetadata metadata = ModMetadataParser.parseMetadata(
				new ByteArrayInputStream(files.get("fabric.mod.json")), name, Collections.emptyList(),
				new VersionOverrides(), new DependencyOverrides(loader.getConfigDir()), false
		);
		if (!metadata.loadsInEnvironment(loader.getEnvironmentType())) return null;
		if (loader.isModLoaded(metadata.getId()) || mods.keySet().stream().anyMatch(mod -> hasId(mod, metadata.getId()))) {
			System.out.println("[Injector] " + metadata.getId() + " is already loaded");
			return null;
		}

		List<ModCandidateImpl> nestedMods = new ArrayList<>();
		for (NestedJarEntry nested : metadata.getJars()) {
			byte[] content = files.get(nested.getFile());
			ModCandidateImpl mod = content == null ? null : readMod(content, nested.getFile(), false, mods);
			if (mod != null) nestedMods.add(mod);
		}
		Path path = Files.createTempFile("fabric-" + metadata.getId() + "-", ".jar"); // Fabric reads mod resources only from the disk
		path.toFile().deleteOnExit();
		Files.write(path, jar);
		Constructor<?> constructor = ModCandidateImpl.class.getDeclaredConstructors()[0];
		constructor.setAccessible(true);
		List<Path> paths = List.of(path);
		ModCandidateImpl mod = (ModCandidateImpl) constructor.newInstance(isRoot ? paths : null, isRoot ? null : name, -1L, metadata, false, nestedMods);
		mod.setPaths(paths);
		for (ModCandidateImpl nested : nestedMods) nested.getParentMods().add(mod);
		mods.put(mod, files);
		return mod;
	}

	public static void checkDependencies(Set<ModCandidateImpl> mods) {
		for (ModCandidateImpl mod : mods) {
			for (ModDependency dependency : mod.getMetadata().getDependencies()) {
				if (dependency.getKind() != ModDependency.Kind.DEPENDS) continue;
				boolean isPresent = FabricLoaderImpl.INSTANCE.getModContainer(dependency.getModId())
						.map(other -> dependency.matches(other.getMetadata().getVersion())).orElse(false)
						|| mods.stream().anyMatch(other -> hasId(other, dependency.getModId()) && dependency.matches(other.getVersion()));
				if (!isPresent) System.out.println("[Injector] " + mod.getId() + " needs " + dependency + ", it may not work");
			}
		}
	}

	public static boolean hasId(ModCandidateImpl mod, String id) {
		return mod.getId().equals(id) || mod.getMetadata().getProvides().contains(id);
	}

	public static Map<String, byte[]> readJar(byte[] jar) throws IOException {
		Map<String, byte[]> files = new LinkedHashMap<>();
		try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(jar))) {
			for (ZipEntry entry; (entry = zip.getNextEntry()) != null; ) if (!entry.isDirectory()) files.put(entry.getName(), zip.readAllBytes());
		}
		return files;
	}

	/** A mixin is a class with @Mixin listed in a config for this environment. If the config has a plugin, the list may be incomplete. */
	public static void sortClasses(ModCandidateImpl mod, Map<String, byte[]> files, Code code) {
		if (mod.getMetadata().containsCustomValue(LIBRARY_MARK)) { // knows nothing about the game, so Fabric can load what is needed of it
			mod.getPaths().forEach(FabricLauncherBase.getLauncher()::addToClassPath);
			return;
		}
		EnvType environment = FabricLoaderImpl.INSTANCE.getEnvironmentType();
		Set<String> listed = new HashSet<>(), plugged = new HashSet<>();
		for (String name : withParents(mod.getMetadata().getMixinConfigs(environment), files)) {
			if (!files.containsKey(name)) throw new IllegalStateException("No mixin config " + name + " in " + mod.getId());
			String content = new String(files.get(name), StandardCharsets.UTF_8);
			JsonObject config = new Gson().fromJson(content, JsonObject.class);
			code.configs.put(name, new ConfigFile(content, mod.getId(), parentOf(content)));

			String folder = config.has("package") ? config.get("package").getAsString().replace('.', '/') + "/" : "";
			if (config.has("plugin")) plugged.add(folder);
			for (String list : new String[] {"mixins", environment == EnvType.CLIENT ? "client" : "server"}) {
				if (config.has(list)) config.getAsJsonArray(list).forEach(mixin -> listed.add(folder + mixin.getAsString().replace('.', '/')));
			}
		}

		for (Map.Entry<String, byte[]> file : files.entrySet()) {
			String name = file.getKey();
			boolean isService = name.startsWith("META-INF/services/");
			if (isService || !name.startsWith("META-INF/") && !name.equals("fabric.mod.json")) ModResources.add(name, file.getValue());
			if (!name.endsWith(".class") || name.startsWith("META-INF/") || name.endsWith("module-info.class")) continue;
			name = name.substring(0, name.length() - ".class".length());
			if (!isMixin(file.getValue())) code.classes.add(file.getValue());
			else if (listed.contains(name) || plugged.stream().anyMatch(name::startsWith)) code.mixins.add(file.getValue());
		}
	}

	/** Configs can inherit settings of another one, it gets before them. */
	private static Set<String> withParents(Collection<String> configs, Map<String, byte[]> files) {
		Set<String> result = new LinkedHashSet<>();
		for (String config : configs) {
			Deque<String> chain = new ArrayDeque<>();
			for (String name = config; name != null && !chain.contains(name); ) {
				chain.push(name);
				name = files.containsKey(name) ? parentOf(new String(files.get(name), StandardCharsets.UTF_8)) : null;
			}
			result.addAll(chain);
		}
		return result;
	}

	private static String parentOf(String config) {
		JsonElement parent = new Gson().fromJson(config, JsonObject.class).get("parent");
		return parent == null ? null : parent.getAsString();
	}

	public static boolean isMixin(byte[] bytecode) {
		ClassNode node = new ClassNode();
		new ClassReader(bytecode).accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG);
		if (node.invisibleAnnotations == null) return false;
		return node.invisibleAnnotations.stream().anyMatch(annotation -> annotation.desc.equals("Lorg/spongepowered/asm/mixin/Mixin;"));
	}
}
