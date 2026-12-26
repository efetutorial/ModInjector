package modinjector;

import game.Main;
import game.Subjects;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.zip.ZipInputStream;

/** The library calls load as in the game, but here it tests {@link Natives}. */
public final class Injector {

	interface Test { void run() throws Throwable; }

	public static void load(byte[] mod) {
		try {
			run("mod", () -> check(new ZipInputStream(new ByteArrayInputStream(mod)).getNextEntry() != null, "the mod is damaged"));
			run("trustedLookup", Injector::testLookup);
			run("setField", Injector::testSetField);
			run("openClass", Injector::testOpenClass);
			run("openField", Injector::testOpenField);
			run("patchVirtual", Injector::testPatchVirtual);
			run("redefineClasses", Injector::testRedefine);
			run("watchClasses", Injector::testWatch);
			run("deoptimizeReaders", Injector::testDeoptimize);
			run("errors", Injector::testErrors);
			run("threads", Injector::testThreads);
		} catch (Throwable e) {
			Main.error = e;
		} finally {
			Main.finished.countDown();
		}
	}

	static void run(String name, Test test) throws Throwable {
		try {
			test.run();
		} catch (Throwable e) {
			throw new AssertionError(name + " failed", e);
		}
		System.out.println("passed: " + name);
	}

	static void check(boolean condition, String message) {
		if (!condition) throw new AssertionError(message);
	}

	static void checkEquals(Object expected, Object actual) {
		check(expected.equals(actual), "expected " + expected + ", got " + actual);
	}

	static void checkThrows(Class<? extends Throwable> type, Test test) {
		try {
			test.run();
		} catch (Throwable e) {
			check(type.isInstance(e), "expected " + type + ", got " + e);
			return;
		}
		throw new AssertionError("expected " + type);
	}

	static byte[] fileOf(Class<?> clazz) throws Exception {
		try (InputStream in = clazz.getClassLoader().getResourceAsStream(clazz.getName().replace('.', '/') + ".class")) {
			return in.readAllBytes();
		}
	}

	/** A new class with the same name in its own class loader. */
	static Class<?> define(String name, byte[] bytes) {
		return new ClassLoader(Main.class.getClassLoader()) {
			Class<?> define() { return defineClass(name, bytes, 0, bytes.length); }
		}.define();
	}

	/** See Subjects. */
	static Object newChild(Class<?> compiled, String open, String shut) throws Throwable {
		String content = new String(fileOf(compiled), StandardCharsets.ISO_8859_1);
		// CONSTANT_Utf8 is a length and a text: this is the name of the superclass, the name of the child is longer
		String prefix = "\0" + (char) ("game/Subjects$" + open).length() + "game/Subjects$";
		check(content.contains(prefix + open), "no superclass in " + compiled);
		content = content.replace(prefix + open, prefix + shut);
		try {
			return define(compiled.getName(), content.getBytes(StandardCharsets.ISO_8859_1)).getDeclaredConstructor().newInstance();
		} catch (InvocationTargetException e) {
			throw e.getCause();
		}
	}

	static void testLookup() {
		check((Natives.trustedLookup().lookupModes() & MethodHandles.Lookup.PRIVATE) != 0 || Natives.trustedLookup().toString().contains("trusted"), "the lookup is not trusted");
	}

	static void set(Object self, String name, Object value) throws Exception {
		Field field = self.getClass().getDeclaredField(name);
		field.setAccessible(true);
		Natives.setField(field, self, value);
		checkEquals(value, field.get(self));
	}

	static void testSetField() throws Exception {
		Subjects.Values values = new Subjects.Values();
		set(values, "z", true);
		set(values, "b", (byte) 1);
		set(values, "c", 'z');
		set(values, "s", (short) 2);
		set(values, "i", 3);
		set(values, "j", 4L);
		set(values, "f", 5f);
		set(values, "d", 6d);
		set(values, "text", "new");
		set(new Subjects.Point(1), "x", 7);
		Object replaced = new Object();
		Natives.setField(Subjects.Values.class.getField("STATIC"), null, replaced);
		check(Subjects.Values.class.getField("STATIC").get(null) == replaced, "the static field has the old value");

		checkThrows(IllegalStateException.class, () -> set(values, "i", null));
		checkThrows(NoSuchMethodError.class, () -> set(values, "i", "text"));
		checkEquals(3, values.getClass().getField("i").get(values));
	}

	static void testOpenClass() throws Throwable {
		checkThrows(IncompatibleClassChangeError.class, () -> newChild(Subjects.OpenFinalChild.class, "OpenFinal", "ShutFinal"));
		new Subjects.ShutFinal();
		int access = Subjects.ShutFinal.class.getModifiers() & ~Modifier.STATIC;
		check(!Natives.openClass(Subjects.ShutFinal.class, access | Modifier.ABSTRACT, new String[0]), "accepted wrong flags");
		check(Natives.openClass(Subjects.ShutFinal.class, access, new String[0]), "the final class is not open");
		check(newChild(Subjects.OpenFinalChild.class, "OpenFinal", "ShutFinal") instanceof Subjects.ShutFinal, "wrong superclass");

		Class<?> sealed = Subjects.ShutSealed.class;
		new Object() { Object permitted = Class.forName("game.Subjects$Permitted"); };
		Constructor<?> constructor = sealed.getDeclaredConstructor();
		checkThrows(IncompatibleClassChangeError.class, () -> newChild(Subjects.OpenSealedChild.class, "OpenSealed", "ShutSealed"));
		access = sealed.getModifiers() & ~Modifier.STATIC;
		check(!Natives.openClass(sealed, access, new String[] {"game/Other"}), "found a wrong list of subclasses");
		check(Natives.openClass(sealed, access, new String[] {"game/Subjects$Permitted"}), "the sealed class is not open");
		checkThrows(IllegalAccessError.class, () -> newChild(Subjects.OpenSealedChild.class, "OpenSealed", "ShutSealed"));
		check(Natives.openConstructor(sealed, constructor), "the constructor is not open");
		check(Natives.openConstructor(sealed, constructor), "the constructor can't be opened twice");
		newChild(Subjects.OpenSealedChild.class, "OpenSealed", "ShutSealed");

		// a redefinition closes the classes for a moment: the JVM must see the original ones, and they must be open again after it
		for (Class<?> opened : new Class<?>[] {Subjects.ShutFinal.class, sealed}) checkRedefined(opened, fileOf(opened));
		check(new String(Natives.loadedBytes(sealed), StandardCharsets.ISO_8859_1).contains("PermittedSubclasses"), "permitted subclasses are lost");
		newChild(Subjects.OpenFinalChild.class, "OpenFinal", "ShutFinal");
		newChild(Subjects.OpenSealedChild.class, "OpenSealed", "ShutSealed");
	}

	static void checkOpenField(Class<?> clazz, String name, String desc) throws Exception {
		check(Natives.openField(clazz, name, desc), name + " is not open");
		check(!Natives.openField(clazz, name, desc), name + " is still final");
	}

	static void testOpenField() throws Exception {
		new Subjects.Fields();
		check(!Natives.openField(Subjects.Fields.class, "missing", "I"), "opened a missing field");
		check(!Natives.openField(Subjects.Fields.class, "name", "I"), "opened a field with another type");
		check(!Natives.openField(Subjects.Fields.class, "counter", "J"), "opened a field that is not final");
		check(!Natives.openField(String.class, "value", "[B"), "opened a field of the JDK");
		checkOpenField(Subjects.Fields.class, "name", "Ljava/lang/String;");
		checkOpenField(Subjects.Fields.class, "GENERIC", "Ljava/util/List;");
		checkOpenField(Subjects.Fields.class, "CONSTANT", "I");
		check(!Natives.openField(Subjects.Color.class, "RED", "Lgame/Subjects$Color;"), "opened a field of a class that is not ready");
		check(Subjects.Color.RED != null, "no constant");
		checkOpenField(Subjects.Color.class, "RED", "Lgame/Subjects$Color;"); // its flags take more than one byte
		for (Field field : Subjects.Fields.class.getDeclaredFields()) check(!Modifier.isFinal(field.getModifiers()), field + " is final");
		check(Modifier.isTransient(Subjects.Fields.class.getField("GENERIC").getModifiers()), "other flags have changed");
	}

	static void testPatchVirtual() throws Exception {
		new Subjects.Holder();
		checkEquals("parent", new Subjects.Child().name());
		check(Natives.patchVirtual(Subjects.Child.class, Subjects.Parent.class, Subjects.Parent.class.getMethod("name"), Subjects.Holder.class, Subjects.Holder.class.getMethod("name")), "not patched");
		checkEquals("patched", new Subjects.Child().name());
		checkEquals("parent", new Subjects.Parent().name());
		checkEquals("patched", new Subjects.LateChild().name()); // loaded after the patch
		checkEquals("default", new Subjects.LateChild().title());
		checkRedefined(Subjects.Child.class, fileOf(Subjects.Child.class)); // the JVM builds new method tables
		checkEquals("patched", new Subjects.Child().name());
	}

	static void checkRedefined(Class<?> clazz, byte[] bytes) {
		String error = Natives.redefineClasses(new Class<?>[] {clazz}, new byte[][] {bytes})[0];
		check(error == null, clazz + ": " + error);
	}

	static void testRedefine() throws Exception {
		checkEquals("before", Subjects.Redefined.text());
		byte[] changed = GameRewriter.replace(Natives.loadedBytes(Subjects.Redefined.class), "before", "edited");
		// a bad class must not affect the others
		String[] errors = Natives.redefineClasses(new Class<?>[] {Subjects.Point.class, Subjects.Redefined.class, Subjects.Hot.class}, new byte[][] {{1, 2, 3}, changed, fileOf(Subjects.Hot.class)});
		check(errors[0] != null && errors[0].startsWith("JVMTI_ERROR"), "no error for a bad class: " + errors[0]);
		check(errors[1] == null && errors[2] == null, "good classes are rejected");
		checkEquals("edited", Subjects.Redefined.text());
		check(new String(Natives.loadedBytes(Subjects.Redefined.class), StandardCharsets.ISO_8859_1).contains("edited"), "loadedBytes returns the old version");
		checkEquals(0, Natives.redefineClasses(new Class<?>[0], new byte[0][]).length);
	}

	static void testWatch() {
		checkEquals("before", Subjects.Watched.text());
		Natives.watchClasses(new String[0], new String[0], new String[] {"marker_field"});
		checkEquals("after!", Subjects.Watched.text()); // a loaded class
		Natives.watchField("marker_field", "I");
		checkEquals("after!0", Subjects.LateWatched.text()); // a new class
		GameRewriter.isBroken = true;
		Natives.watchClasses(new String[] {"game/Subjects$Watched"}, new String[0], new String[0]);
		GameRewriter.isBroken = false;
		check(!Thread.currentThread().isInterrupted() && Subjects.Watched.text() != null, "an exception of the rewriter broke the class");
	}

	static void testDeoptimize() {
		for (int i = 0; i < 20_000; i++) Subjects.Hot.read(10); // enough for JIT
		Natives.deoptimizeReaders(new String[] {"game/Subjects$Hot", "value"});
		Natives.deoptimizeReaders(new String[0]);
		checkEquals(10, Subjects.Hot.read(10));
	}

	static void testErrors() {
		checkThrows(IllegalStateException.class, () -> Natives.redefineClasses(new Class<?>[] {Subjects.Hot.class}, new byte[0][]));
		checkThrows(IllegalStateException.class, () -> Natives.redefineClasses(new Class<?>[] {Subjects.Hot.class}, new byte[1][]));
		checkThrows(IllegalStateException.class, () -> Natives.loadedBytes(int[].class));
		checkThrows(IllegalStateException.class, () -> Natives.openField(Subjects.Hot.class, null, "I"));
		checkThrows(IllegalStateException.class, () -> Natives.watchClasses(new String[] {null}, new String[0], new String[0]));
	}

	/** Everything at once from several threads while classes are being loaded. A deadlock ends with a timeout. */
	static void testThreads() throws Throwable {
		byte[] hot = fileOf(Subjects.Hot.class), child = fileOf(Subjects.LateChild.class);
		Class<?> sealed = Subjects.ShutSealed.class;
		List<Callable<?>> actions = List.of(
			() -> Natives.loadedBytes(sealed),
			() -> Natives.redefineClasses(new Class<?>[] {Subjects.Hot.class, sealed}, new byte[][] {hot, fileOf(sealed)}),
			() -> {
				Object late = define("game.Subjects$LateChild", child).getDeclaredConstructor().newInstance();
				checkEquals("patched", ((Subjects.Child) late).name());
				return null;
			},
			() -> Natives.openField(Subjects.Values.class, "text", "Ljava/lang/String;"),
			() -> { Natives.watchField("marker_field", "I"); return null; },
			() -> { Natives.deoptimizeReaders(new String[] {"game/Subjects$Hot", "value"}); return null; },
			() -> Natives.openConstructor(sealed, sealed.getDeclaredConstructor()),
			() -> Subjects.Hot.read(100_000)
		);
		ExecutorService threads = Executors.newFixedThreadPool(actions.size());
		List<Future<?>> results = new ArrayList<>();
		for (Callable<?> action : actions) results.add(threads.submit(() -> {
			for (int i = 0; i < 100; i++) action.call();
			return null;
		}));
		for (Future<?> result : results) result.get();
		threads.shutdown();
		newChild(Subjects.OpenSealedChild.class, "OpenSealed", "ShutSealed"); // still open
		checkEquals("patched", new Subjects.Child().name());
	}
}
