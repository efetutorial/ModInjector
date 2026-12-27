package modinjector;

import java.lang.invoke.MethodHandle;
import java.lang.reflect.Field;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.objectweb.asm.Type;

import static modinjector.Natives.loadedBytes;
import static modinjector.Natives.redefineClasses;

public final class Redefinitions {

	// HOOKS

	/** Each rebuild stops the game, so they are collected here while a mod is loading and applied with one call. */
	private static volatile Map<Class<?>, byte[]> pending;
	/** Static fields that get null together with the new versions of classes -> their setters. */
	private static final Map<Field, MethodHandle> cleared = new ConcurrentHashMap<>();

	/** From now on {@link #redefineClass} only remembers new versions of classes. */
	static void collect() {
		pending = new LinkedHashMap<>();
	}

	static boolean isCollecting() {
		return pending != null;
	}

	/** Whether the code runs because a mod is loading, and not because the game has called it meanwhile. */
	static boolean isLoadingHere() {
		return isCollecting() && Thread.holdsLock(Environment.class);
	}

	static void clearLater(Field field, MethodHandle setter) {
		cleared.put(field, setter);
	}

	/** Cancels {@link #clearLater}: the field has got another value. */
	static void keep(Field field) {
		cleared.remove(field);
	}

	/** Drops everything collected that has not been applied. */
	static void discard() {
		pending = null;
		cleared.clear();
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

	/** Applies only new versions of classes of mods: the game does not use them yet, but the mods themselves will during initialization. */
	static void applyToMods() {
		Map<Class<?>, byte[]> changes = new LinkedHashMap<>(pending);
		changes.keySet().removeIf(clazz -> !ModClasses.contains(Type.getInternalName(clazz)));
		if (changes.isEmpty()) return;
		redefine(changes);
		pending.keySet().removeAll(changes.keySet());
	}

	public static void applyRedefinitions() throws Throwable {
		Map<Class<?>, byte[]> changes = pending;
		if (!changes.isEmpty()) redefine(changes);
		for (MethodHandle setter : cleared.values()) setter.invoke((Object) null);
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
