package modinjector;

import java.lang.reflect.Constructor;
import java.lang.reflect.Member;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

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

public final class AccessWideners {

	/** Members of an access widener whose classes are already loaded: name + desc (owner + name + desc for constructors). */
	private static final Set<String> widened = ConcurrentHashMap.newKeySet();
	/** Those of them that even subclasses can't use, owner + "." + name + desc. */
	private static final Set<String> hidden = ConcurrentHashMap.newKeySet();
	/** Loaded final classes that mods extend. They stay open even if the mod fails to load. */
	private static final Set<String> opened = new LinkedHashSet<>();

	static boolean isWidened(String owner, String name, String desc) {
		return widened.contains(memberKey(owner, name, desc));
	}

	/** Whether a class of a mod inherits a widened member that the JVM still hides from it. */
	static boolean inheritsHidden(String owner, String name, String desc) {
		if (!isWidened(owner, name, desc)) return false;
		String parent = owner;
		for (ClassNode node; (node = ModClasses.get(parent)) != null; parent = node.superName) {
			if (node.methods.stream().anyMatch(method -> method.name.equals(name) && method.desc.equals(desc))) return false;
			if (node.fields.stream().anyMatch(field -> field.name.equals(name) && field.desc.equals(desc))) return false;
		}
		try {
			return hiddenOwner(findClass(parent), name, desc) != null;
		} catch (ClassNotFoundException e) {
			return false; // it extends a class of a mod that is not installed and will not be loaded
		}
	}

	/** The class or its parent where the member is hidden, null if it is not. */
	static Class<?> hiddenOwner(Class<?> clazz, String name, String desc) {
		for (Class<?> parent = clazz; parent != null; parent = parent.getSuperclass()) {
			if (hidden.contains(hiddenKey(parent, name, desc))) return parent;
		}
		return null;
	}

	private static String hiddenKey(Class<?> owner, String name, String desc) {
		return Type.getInternalName(owner) + "." + name + desc;
	}

	static boolean hasOpened() {
		return !opened.isEmpty();
	}

	/** Members are inherited, so their owner in the code may be a subclass. Constructors are not. */
	private static String memberKey(String owner, String name, String desc) {
		return (name.equals("<init>") ? owner : "") + name + desc;
	}

	/**
	 * Fabric itself widens the classes that are not loaded yet. Access of the loaded ones can't be changed anymore,
	 * so {@link CodeRedirector#redirect} redirects the mod code that uses them.
	 */
	public static void applyAccessWidener(String accessWidener) throws Exception {
		ClassTweakerReader.create(FabricLoaderImpl.INSTANCE.getClassTweaker()).read(
				accessWidener.getBytes(StandardCharsets.UTF_8),
				FabricLauncherBase.getLauncher().getMappingConfiguration().getRuntimeNamespace()
		);

		for (String line : accessWidener.split("\\R")) {
			Entry entry = Entry.parse(line);
			if (entry != null && FabricLauncherBase.getLauncher().isClassLoaded(entry.owner.replace('/', '.'))) apply(entry);
		}
	}

	/** A line of an access widener, name and desc are null when it is about a class. */
	private record Entry(String access, String owner, String name, String desc, String line) {

		/** null - there is nothing to do with this line. */
		static Entry parse(String line) {
			String[] words = line.replaceFirst("#.*", "").trim().split("\\s+"); // access kind owner [name desc]
			if (words[0].endsWith("extend-enum") && FabricLauncherBase.getLauncher().isClassLoaded(words[1].replace('/', '.'))) {
				throw new UnsupportedOperationException(
						"The mod adds " + words[2] + " to " + words[1] + ", constants of a loaded enum can't be changed");
			}
			if (words.length < 3 || !List.of("class", "method", "field").contains(words[1])) return null;
			boolean isMember = words.length == 5;
			return new Entry(words[0], words[2], isMember ? words[3] : null, isMember ? words[4] : null, line);
		}

		boolean isExtendable() {
			return access.endsWith("extendable");
		}

		boolean isConstructor() {
			return "<init>".equals(name);
		}
	}

	private static void apply(Entry entry) throws Exception {
		if (entry.isExtendable() && !opened.contains(entry.owner)) openLoadedClass(entry.owner, entry.line);
		if (entry.isExtendable() && entry.name != null && !entry.isConstructor()) forceOverrides(entry.owner, entry.name, entry.desc);
		if (entry.name != null) widened.add(memberKey(entry.owner, entry.name, entry.desc));

		Class<?> owner = findClass(entry.owner);
		if (entry.name != null && isHidden(owner, entry)) hidden.add(hiddenKey(owner, entry.name, entry.desc));
		List<ClassNode> children = ModClasses.all().stream().filter(node -> node.superName.equals(entry.owner)).toList();
		if (entry.isConstructor() && !children.isEmpty()) openPrivateConstructor(owner, entry);

		boolean hasHiddenConstructor = (entry.isExtendable() || entry.isConstructor())
				&& Arrays.stream(owner.getDeclaredConstructors()).anyMatch(c -> isPackagePrivate(c.getModifiers()));
		if (isAccessible(owner) && !hasHiddenConstructor) return;
		if (!isAccessible(owner)) TypeNames.erase(entry.owner, accessibleSuper(owner));
		String ownerPackage = entry.owner.substring(0, entry.owner.lastIndexOf('/') + 1);
		for (ClassNode child : children) TypeNames.rename(child.name, ownerPackage + child.name.replace('/', '_'));
	}

	private static boolean isHidden(Class<?> owner, Entry entry) {
		Stream<Member> members = entry.desc.startsWith("(")
				? Arrays.stream(owner.getDeclaredMethods()).filter(method -> Type.getMethodDescriptor(method).equals(entry.desc)).map(Member.class::cast)
				: Arrays.stream(owner.getDeclaredFields()).filter(field -> Type.getDescriptor(field.getType()).equals(entry.desc)).map(Member.class::cast);
		return members.filter(member -> member.getName().equals(entry.name))
				.anyMatch(member -> Modifier.isPrivate(member.getModifiers()) || isPackagePrivate(member.getModifiers()));
	}

	private static boolean isPackagePrivate(int modifiers) {
		return (modifiers & (Modifier.PUBLIC | Modifier.PROTECTED | Modifier.PRIVATE)) == 0;
	}

	private static void openPrivateConstructor(Class<?> owner, Entry entry) {
		for (Constructor<?> constructor : owner.getDeclaredConstructors()) {
			if (!Modifier.isPrivate(constructor.getModifiers()) || !Type.getConstructorDescriptor(constructor).equals(entry.desc)) continue;
			if (!openConstructor(owner, constructor)) {
				System.out.println("[Injector] This JVM can't call private constructor from a subclass: " + entry.line);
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
		for (MethodNode m : node.methods) {
			boolean isVirtual = (m.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) == 0 && !m.name.startsWith("<");
			if (isVirtual) forceOverrides(name, m.name, m.desc);
		}
	}
}
