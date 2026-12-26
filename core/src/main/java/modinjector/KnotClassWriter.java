package modinjector;

import java.util.HashSet;
import java.util.Set;

import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;

import static modinjector.ClassTools.findTarget;
import static modinjector.State.classLoader;
import static modinjector.State.modClasses;

/** With COMPUTE_FRAMES the usual ClassWriter looks for classes in the class loader of ASM, which does not know the game and mods. */
final class KnotClassWriter extends ClassWriter {

	private static final String OBJECT = "java/lang/Object";

	KnotClassWriter(int flags) {
		super(flags);
	}

	@Override
	protected ClassLoader getClassLoader() {
		return classLoader;
	}

	/** Classes of the mod may be not loaded yet, so their parents are taken from the bytecode. */
	@Override
	protected String getCommonSuperClass(String first, String second) {
		if (!modClasses.containsKey(first) && !modClasses.containsKey(second)) return super.getCommonSuperClass(first, second);
		Set<String> parents = new HashSet<>();
		for (String name = first; !name.equals(OBJECT); name = superName(name)) parents.add(name);
		String common = second;
		while (!common.equals(OBJECT) && !parents.contains(common)) common = superName(common);
		return common;
	}

	/** Object for interfaces: the verifier accepts it wherever an interface is expected. */
	private static String superName(String name) {
		ClassNode node = modClasses.get(name);
		if (node != null) return (node.access & Opcodes.ACC_INTERFACE) != 0 ? OBJECT : node.superName;
		Class<?> parent = findTarget(name).getSuperclass();
		return parent == null ? OBJECT : Type.getInternalName(parent);
	}
}
