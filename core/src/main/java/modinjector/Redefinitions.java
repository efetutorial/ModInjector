package modinjector;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import static modinjector.Natives.loadedBytes;
import static modinjector.Natives.redefineClasses;

public final class Redefinitions {

	// HOOKS

	/** Each rebuild stops the game, so they are collected here while a mod is loading and applied with one call. */
	private static volatile Map<Class<?>, byte[]> pending;

	/** From now on {@link #redefineClass} only remembers new versions of classes. */
	static void collect() {
		pending = new LinkedHashMap<>();
	}

	static boolean isCollecting() {
		return pending != null;
	}

	/** Drops the collected versions that have not been applied. */
	static void discard() {
		pending = null;
	}

	public static byte[] classBytes(Class<?> clazz) {
		Map<Class<?>, byte[]> changes = pending;
		return changes != null && changes.containsKey(clazz) ? changes.get(clazz) : loadedBytes(clazz);
	}

	public static void redefineClass(Class<?> clazz, byte[] bytes) {
		Map<Class<?>, byte[]> changes = pending;
		if (changes != null) changes.put(clazz, bytes);
		else redefine(Collections.singletonMap(clazz, bytes));
	}

	public static void applyRedefinitions() {
		Map<Class<?>, byte[]> changes = pending;
		if (!changes.isEmpty()) redefine(changes);
		pending = null;
	}

	public static void redefine(Map<Class<?>, byte[]> changes) {
		Class<?>[] classes = changes.keySet().toArray(new Class<?>[0]);
		String[] errors = redefineClasses(classes, changes.values().toArray(new byte[0][]));
		for (int i = 0; i < classes.length; i++) {
			String result = errors[i] == null ? "Redefined " : "JVM rejected the new version (" + errors[i] + ") of ";
			System.out.println("[Injector] " + result + classes[i].getName());
		}
	}
}
