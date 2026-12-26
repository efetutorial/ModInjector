package modinjector;

import java.util.Collection;
import java.util.Collections;
import java.util.Map;
import java.util.Set;

import org.objectweb.asm.tree.ClassNode;

/** Bytecode of all classes of the loaded mods, including mixins. */
final class ModClasses {

	private static final Map<String, ClassNode> classes = Rollback.map();
	private static final Set<String> mixins = Rollback.set();

	static void add(ClassNode node) {
		classes.put(node.name, node);
	}

	static void addMixin(ClassNode node) {
		add(node);
		mixins.add(node.name);
	}

	/** null - not a class of a mod. */
	static ClassNode get(String name) {
		return classes.get(name);
	}

	static boolean contains(String name) {
		return classes.containsKey(name);
	}

	static Collection<ClassNode> all() {
		return Collections.unmodifiableCollection(classes.values());
	}

	static boolean isMixin(String name) {
		return mixins.contains(name);
	}

	static Set<String> mixins() {
		return Collections.unmodifiableSet(mixins);
	}
}
