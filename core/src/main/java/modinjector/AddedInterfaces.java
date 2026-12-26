package modinjector;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.MethodNode;

import static modinjector.ClassTools.findClass;

/** Interfaces that mixins add to loaded classes. The JVM does not know about them. */
final class AddedInterfaces {

	/** An interface of the mod (an accessor or one added with implements) -> targetClasses. Mod code sees it as Object. */
	private static final Map<String, List<String>> accessors = Rollback.map();
	/** An interface that has to stay itself -> targetClasses. Such objects need a wrapper. */
	private static final Map<String, List<String>> wrapped = Rollback.map();

	static void addAccessor(String name, List<String> targets) {
		addTargets(accessors, name, targets);
		TypeNames.erase(name, "java/lang/Object");
	}

	/** Adds an interface with its parents. */
	static void add(String name, List<String> targets) throws ClassNotFoundException {
		ClassNode node = ModClasses.get(name);
		if (node == null) {
			Class<?> itf = findClass(name);
			List<String> missing = new ArrayList<>(targets);
			for (String target : targets) if (itf.isAssignableFrom(findClass(target))) missing.remove(target);
			if (missing.isEmpty()) return;

			addTargets(wrapped, name, missing);
			for (Class<?> parent : itf.getInterfaces()) add(Type.getInternalName(parent), missing);
			return;
		}

		// A lambda needs the real type of the interface, so such an interface can't be replaced with Object
		if (ModClasses.all().stream().anyMatch(c -> isLambdaIn(name, c))) addTargets(wrapped, name, targets);
		else addAccessor(name, targets);
		for (String parent : node.interfaces) add(parent, targets);
	}

	private static void addTargets(Map<String, List<String>> interfaces, String name, List<String> targets) {
		interfaces.computeIfAbsent(name, k -> new CopyOnWriteArrayList<>()).addAll(targets);
	}

	private static boolean isLambdaIn(String itf, ClassNode node) {
		for (MethodNode method : node.methods) {
			for (AbstractInsnNode insn : method.instructions) {
				if (insn instanceof InvokeDynamicInsnNode indy && indy.desc.endsWith(")L" + itf + ";")) return true;
			}
		}
		return false;
	}

	static boolean isAccessor(String name) {
		return accessors.containsKey(name);
	}

	static List<String> accessorTargets(String name) {
		return accessors.getOrDefault(name, Collections.emptyList());
	}

	static boolean isWrapped(String name) {
		return wrapped.containsKey(name);
	}

	static List<String> wrappedTargets(String name) {
		return wrapped.getOrDefault(name, Collections.emptyList());
	}

	static boolean hasWrapped() {
		return !wrapped.isEmpty();
	}

	/** An interface that needs a wrapper -> its targetClasses. */
	static Map<String, List<String>> wrapped() {
		return Collections.unmodifiableMap(wrapped);
	}

	/** Casts and checks of this type may get a wrapper: it is an interface that needs one, or its targetClass. */
	static boolean isConvertible(String name) {
		return isWrapped(name) || wrapped.values().stream().anyMatch(targets -> targets.contains(name));
	}

	/** What counts as an instance of a type: the type itself and the targetClasses it was added to. */
	static List<String> implementors(String name) {
		List<String> result = new ArrayList<>(accessorTargets(name));
		result.addAll(wrappedTargets(name));
		if (!ModClasses.isMixin(name)) result.add(name);
		return result;
	}

	/** Interfaces added to target, without accessors: those are mixins themselves. */
	static List<String> of(String target) {
		List<String> result = accessorsOf(target);
		wrapped.forEach((name, targets) -> {
			if (!ModClasses.isMixin(name) && targets.contains(target)) result.add(name);
		});
		return result;
	}

	/** The same as {@link #of}, but only the interfaces that do not need a wrapper. */
	static List<String> accessorsOf(String target) {
		List<String> result = new ArrayList<>();
		accessors.forEach((name, targets) -> {
			if (!ModClasses.isMixin(name) && targets.contains(target)) result.add(name);
		});
		return result;
	}
}
