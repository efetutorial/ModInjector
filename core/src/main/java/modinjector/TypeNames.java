package modinjector;

import java.util.HashMap;
import java.util.Map;

/** Types that are called differently in the loaded code of mods. */
final class TypeNames {

	/** Types that mod code can't access -> the accessible type that replaces them. */
	private static final Map<String, String> erased = Rollback.map();
	/** Classes of the mod moved to the package of their inaccessible parent. */
	private static final Map<String, String> renamed = Rollback.map();

	static void erase(String name, String replacement) {
		erased.put(name, replacement);
	}

	static void rename(String name, String current) {
		renamed.put(name, current);
	}

	static boolean isRenamed(String name) {
		return renamed.containsKey(name);
	}

	/** The name a class of the mod was loaded with. */
	static String current(String name) {
		return renamed.getOrDefault(name, name);
	}

	/** All replacements together. The caller may add its own ones. */
	static Map<String, String> replacements() {
		Map<String, String> result = new HashMap<>(erased);
		result.putAll(renamed);
		return result;
	}

	/** The type is replaced with another one and not just renamed. */
	static boolean isHidden(String name, Map<String, String> replacements) {
		return replacements.containsKey(name) && !isRenamed(name);
	}
}
