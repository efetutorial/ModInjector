package modinjector;

import java.util.Collections;
import java.util.Map;

import static modinjector.Natives.loadedBytes;
import static modinjector.Natives.redefineClasses;

public final class Redefinitions {

	// HOOKS

	/** Each rebuild stops the game, so they are collected here while a mod is loading and applied with one call. */
	public static volatile Map<Class<?>, byte[]> pending = null;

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
			System.out.println("[Injector] " + (errors[i] == null ? "Redefined " : "JVM rejected the new version (" + errors[i] + ") of ") + classes[i].getName());
		}
	}
}
