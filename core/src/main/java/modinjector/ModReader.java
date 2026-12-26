package modinjector;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import net.fabricmc.api.EnvType;
import net.fabricmc.loader.api.metadata.ModDependency;
import net.fabricmc.loader.impl.FabricLoaderImpl;
import net.fabricmc.loader.impl.discovery.ModCandidateImpl;
import net.fabricmc.loader.impl.metadata.DependencyOverrides;
import net.fabricmc.loader.impl.metadata.LoaderModMetadata;
import net.fabricmc.loader.impl.metadata.ModMetadataParser;
import net.fabricmc.loader.impl.metadata.NestedJarEntry;
import net.fabricmc.loader.impl.metadata.VersionOverrides;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;

import static modinjector.ModResources.modResources;

public final class ModReader {

	public static void readMod(byte[] jar, String name, Map<ModCandidateImpl, Map<String, byte[]>> mods) throws Exception {
		FabricLoaderImpl loader = FabricLoaderImpl.INSTANCE;
		Map<String, byte[]> files = readJar(jar);
		if (!files.containsKey("fabric.mod.json")) {
			System.out.println("[Injector] No fabric.mod.json in " + name);
			return;
		}
		LoaderModMetadata metadata = ModMetadataParser.parseMetadata(
				new ByteArrayInputStream(files.get("fabric.mod.json")), name, Collections.emptyList(),
				new VersionOverrides(), new DependencyOverrides(loader.getConfigDir()), false
		);
		if (!metadata.loadsInEnvironment(loader.getEnvironmentType())) return;
		if (loader.isModLoaded(metadata.getId()) || mods.keySet().stream().anyMatch(mod -> hasId(mod, metadata.getId()))) {
			System.out.println("[Injector] " + metadata.getId() + " is already loaded");
			return;
		}

		for (NestedJarEntry nested : metadata.getJars()) {
			byte[] content = files.get(nested.getFile());
			if (content != null) readMod(content, nested.getFile(), mods);
		}
		Path path = Files.createTempFile("fabric-" + metadata.getId() + "-", ".jar"); // Fabric reads mod resources only from the disk
		path.toFile().deleteOnExit();
		Files.write(path, jar);
		Constructor<?> constructor = ModCandidateImpl.class.getDeclaredConstructors()[0];
		constructor.setAccessible(true);
		mods.put((ModCandidateImpl) constructor.newInstance(Collections.singletonList(path), null, -1L, metadata, false, Collections.emptyList()), files);
	}

	public static void checkDependencies(Set<ModCandidateImpl> mods) {
		for (ModCandidateImpl mod : mods) {
			for (ModDependency dependency : mod.getMetadata().getDependencies()) {
				if (dependency.getKind() != ModDependency.Kind.DEPENDS) continue;
				boolean isPresent = FabricLoaderImpl.INSTANCE.getModContainer(dependency.getModId()).map(other -> dependency.matches(other.getMetadata().getVersion())).orElse(false)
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
	public static void sortClasses(ModCandidateImpl mod, Map<String, byte[]> files, Map<String, String[]> configs, List<byte[]> mixins, List<byte[]> others) {
		EnvType environment = FabricLoaderImpl.INSTANCE.getEnvironmentType();
		Set<String> listed = new HashSet<>(), plugged = new HashSet<>();
		for (String name : mod.getMetadata().getMixinConfigs(environment)) {
			if (!files.containsKey(name)) throw new IllegalStateException("No mixin config " + name + " in " + mod.getId());
			String content = new String(files.get(name), StandardCharsets.UTF_8);
			JsonObject config = new Gson().fromJson(content, JsonObject.class);
			configs.put(name, new String[] {content, mod.getId()});

			String folder = config.has("package") ? config.get("package").getAsString().replace('.', '/') + "/" : "";
			if (config.has("plugin")) plugged.add(folder);
			for (String list : new String[] {"mixins", environment == EnvType.CLIENT ? "client" : "server"}) {
				if (config.has(list)) config.getAsJsonArray(list).forEach(mixin -> listed.add(folder + mixin.getAsString().replace('.', '/')));
			}
		}

		for (Map.Entry<String, byte[]> file : files.entrySet()) {
			String name = file.getKey();
			if (name.startsWith("META-INF/services/")) modResources.merge(name, file.getValue(), ModReader::joinLines);
			else if (!name.startsWith("META-INF/") && !name.equals("fabric.mod.json")) modResources.putIfAbsent(name, file.getValue());
			if (!name.endsWith(".class") || name.startsWith("META-INF/") || name.endsWith("module-info.class")) continue;
			name = name.substring(0, name.length() - ".class".length());
			if (!isMixin(file.getValue())) others.add(file.getValue());
			else if (listed.contains(name) || plugged.stream().anyMatch(name::startsWith)) mixins.add(file.getValue());
		}
	}

	/** Several mods may provide the same service, each of them has its own lines in the file. */
	private static byte[] joinLines(byte[] first, byte[] second) {
		return (new String(first, StandardCharsets.UTF_8) + "\n" + new String(second, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8);
	}

	public static boolean isMixin(byte[] bytecode) {
		ClassNode node = new ClassNode();
		new ClassReader(bytecode).accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG);
		return node.invisibleAnnotations != null && node.invisibleAnnotations.stream().anyMatch(annotation -> annotation.desc.equals("Lorg/spongepowered/asm/mixin/Mixin;"));
	}
}
