package modinjector;

import org.objectweb.asm.ClassWriter;

import static modinjector.State.classLoader;

/** With COMPUTE_FRAMES the usual ClassWriter looks for classes in the class loader of ASM, which does not know the game and mods. */
final class KnotClassWriter extends ClassWriter {

	KnotClassWriter(int flags) {
		super(flags);
	}

	@Override
	protected ClassLoader getClassLoader() {
		return classLoader;
	}
}
