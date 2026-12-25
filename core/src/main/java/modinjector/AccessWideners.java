package modinjector;

import java.lang.reflect.Constructor;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import net.fabricmc.loader.impl.FabricLoaderImpl;
import net.fabricmc.loader.impl.launch.FabricLauncherBase;
import net.fabricmc.loader.impl.lib.classtweaker.api.ClassTweakerReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import static modinjector.ClassTools.accessibleSuper;
import static modinjector.ClassTools.findClass;
import static modinjector.ClassTools.isAccessible;
import static modinjector.ClassTools.readClass;
import static modinjector.MethodOverrides.forceOverrides;
import static modinjector.Natives.openClass;
import static modinjector.Natives.openConstructor;
import static modinjector.Redefinitions.classBytes;
import static modinjector.State.erased;
import static modinjector.State.modClasses;
import static modinjector.State.renamed;

public final class AccessWideners {

	/** Members of an access widener whose classes are already loaded: name + desc (owner + name + desc for constructors). */
	public static final Set<String> widened = ConcurrentHashMap.newKeySet();
	/** Loaded final classes that the mod extends. */
	public static final Set<String> opened = new LinkedHashSet<>();

	/**
	 * Fabric itself widens the classes that are not loaded yet. Access of the loaded ones can't be changed anymore,
	 * so {@link CodeRedirector#redirect} redirects the mod code that uses them.
	 */
	public static void applyAccessWidener(String accessWidener) throws Exception {
		ClassTweakerReader.create(FabricLoaderImpl.INSTANCE.getClassTweaker()).read(
				accessWidener.getBytes(StandardCharsets.UTF_8),
				FabricLauncherBase.getLauncher().getMappingConfiguration().getRuntimeNamespace()
		);

		String[] lines = accessWidener.split("\\R");
		for (int i = 1; i < lines.length; i++) {
			String[] entry = lines[i].replaceFirst("#.*", "").trim().split("\\s+"); // access kind owner [name desc]
			if (entry[0].endsWith("extend-enum") && FabricLauncherBase.getLauncher().isClassLoaded(entry[1].replace('/', '.'))) {
				throw new UnsupportedOperationException("The mod adds " + entry[2] + " to " + entry[1] + ", constants of a loaded enum can't be changed");
			}
			if (entry.length < 3 || !Arrays.asList("class", "method", "field").contains(entry[1])) continue;
			if (!FabricLauncherBase.getLauncher().isClassLoaded(entry[2].replace('/', '.'))) continue;

			boolean extendable = entry[0].endsWith("extendable");
			if (extendable && !opened.contains(entry[2])) openLoadedClass(entry[2], lines[i]);
			if (extendable && entry.length == 5 && !entry[3].equals("<init>")) forceOverrides(entry[2], entry[3], entry[4]);
			if (entry.length == 5) widened.add((entry[3].equals("<init>") ? entry[2] : "") + entry[3] + entry[4]);

			Class<?> owner = findClass(entry[2]);
			if (entry.length == 5 && entry[3].equals("<init>") && modClasses.values().stream().anyMatch(node -> node.superName.equals(entry[2]))) {
				for (Constructor<?> c : owner.getDeclaredConstructors()) {
					if (Modifier.isPrivate(c.getModifiers()) && Type.getConstructorDescriptor(c).equals(entry[4]) && !openConstructor(owner, c)) System.out.println("[Injector] This JVM can't call private constructor from a subclass: " + lines[i]);
				}
			}
			boolean hiddenConstructor = extendable && Arrays.stream(owner.getDeclaredConstructors()).anyMatch(c -> (c.getModifiers() & (Modifier.PUBLIC | Modifier.PROTECTED | Modifier.PRIVATE)) == 0);
			if (isAccessible(owner) && !hiddenConstructor) continue;
			if (!isAccessible(owner)) erased.put(entry[2], accessibleSuper(owner));
			for (ClassNode node : modClasses.values()) {
				if (node.superName.equals(entry[2])) renamed.put(node.name, entry[2].substring(0, entry[2].lastIndexOf('/') + 1) + node.name.replace('/', '_'));
			}
		}
	}

	public static void openLoadedClass(String name, String line) throws Exception {
		Class<?> clazz = findClass(name);
		if (!Modifier.isFinal(clazz.getModifiers()) && !clazz.isSealed()) return;

		ClassNode node = readClass(classBytes(clazz));
		String[] permitted = node.permittedSubclasses == null ? new String[0] : node.permittedSubclasses.toArray(new String[0]);
		if (openClass(clazz, node.access, permitted)) opened.add(name);
		else System.out.println("[Injector] This JVM can't extend loaded final or sealed class: " + line);
		if (!Modifier.isFinal(clazz.getModifiers())) return;
		// methods of a final class are not in the vtable
		for (MethodNode m : node.methods) if ((m.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) == 0 && !m.name.startsWith("<")) forceOverrides(name, m.name, m.desc);
	}
}
