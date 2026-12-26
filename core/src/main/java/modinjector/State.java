package modinjector;

import java.lang.invoke.MethodHandles;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.objectweb.asm.tree.ClassNode;

/** What is known about the mods loaded so far. {@link Injector#snapshot} saves it, so that a mod that failed leaves nothing here. */
final class State {

	static final Map<String, byte[]> mixinsMap = new ConcurrentHashMap<>();
	static ClassLoader classLoader;
	static final Set<Class<?>> targets = ConcurrentHashMap.newKeySet();
	/** All classes of the mod, including mixins. */
	static final Map<String, ClassNode> modClasses = new ConcurrentHashMap<>();
	/** Types that mod code can't access -> the accessible type that replaces them. */
	static final Map<String, String> erased = new ConcurrentHashMap<>();
	/** An interface of the mod (an accessor or one added with implements) -> targetClasses that do not really implement it. */
	static final Map<String, List<String>> accessors = new ConcurrentHashMap<>();
	/** targetClass -> the generated class with moved methods. */
	static final Map<String, Class<?>> handlers = new ConcurrentHashMap<>();
	static MethodHandles.Lookup trusted;
	/** An interface from outside the mod added with implements -> targetClasses. Such objects need a wrapper. */
	static final Map<String, List<String>> proxied = new ConcurrentHashMap<>();
	/** Classes of the mod moved to the package of their inaccessible parent. */
	static final Map<String, String> renamed = new ConcurrentHashMap<>();
	static final Set<String> modIds = ConcurrentHashMap.newKeySet();
}
