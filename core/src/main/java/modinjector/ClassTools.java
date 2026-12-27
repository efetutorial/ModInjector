package modinjector;

import java.lang.invoke.MethodType;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.security.CodeSource;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;

import static modinjector.Environment.classLoader;
import static modinjector.Environment.trusted;

public final class ClassTools {

	/** Turn on to get generated classes as files in the folder of the game. */
	static final boolean printDebugClasses = false;
	/** The major version of a class file, the upper half of ClassNode.version is the minor one. */
	private static final int MAJOR_VERSION_MASK = 0xFFFF;
	private static final AtomicInteger names = new AtomicInteger();

	/** Defines classes in Knot. A class that is already loaded (like an inner class of a mixin of the previous mod) stays as it is. */
	public static void loadClasses(byte[][] classes, Consumer<Class<?>> loadedCallback) throws Exception {
		ClassLoader loader = ClassTools.class.getClassLoader();
		Method define = loader.getClass().getMethod("defineClassFwd", String.class, byte[].class, int.class, int.class, CodeSource.class);
		define.setAccessible(true);

		for (byte[] bytecode : classes) {
			String name = new ClassReader(bytecode).getClassName();
			Class<?> clazz;
			try {
				clazz = (Class<?>) define.invoke(loader, null, bytecode, 0, bytecode.length, null);
			} catch (InvocationTargetException e) {
				Throwable cause = e.getCause();
				if (cause instanceof NoClassDefFoundError) { // support of a mod that is not installed
					System.out.println("[Injector] Skipped " + name + ", it needs " + cause.getMessage());
					continue;
				}
				boolean isDuplicate = cause instanceof LinkageError && String.valueOf(cause.getMessage()).contains("attempted duplicate");
				if (!isDuplicate) throw new Exception("Can't load " + name, cause);
				clazz = findClass(name);
			}
			if (loadedCallback != null) loadedCallback.accept(clazz);
		}
	}

	/** The JVM rejects invokedynamic and method handles in classes of older versions. */
	static boolean supportsDynamicCalls(ClassNode node) {
		return (node.version & MAJOR_VERSION_MASK) >= Opcodes.V1_7;
	}

	public static ClassNode readClass(byte[] bytes) {
		ClassReader reader = new ClassReader(bytes);
		ClassNode classNode = new ClassNode();
		reader.accept(classNode, ClassReader.EXPAND_FRAMES);
		return classNode;
	}

	/** Bytecode of a class of the game after all mixins, as Knot would load it. */
	public static byte[] bytesAfterMixins(Object knotClassDelegate, String className) throws ReflectiveOperationException {
		Method getBytes = knotClassDelegate.getClass().getDeclaredMethod("getPostMixinClassByteArray", String.class, boolean.class);
		getBytes.setAccessible(true);
		// true is only used for a Log4j class, see MinecraftGameProvider.setupLogHandler
		return (byte[]) getBytes.invoke(knotClassDelegate, className, false);
	}

	public static Class<?> findTarget(String internalName) {
		try {
			return findClass(internalName);
		} catch (ClassNotFoundException e) {
			throw new IllegalStateException(e);
		}
	}

	/** Unlike getDeclaredMethods, does not show the methods added by mods, see {@link ReflectionPatcher#expose}. */
	public static Method[] declaredMethods(Class<?> clazz) {
		try {
			MethodType type = MethodType.methodType(Method[].class, boolean.class);
			return (Method[]) trusted.findVirtual(Class.class, "getDeclaredMethods0", type).invoke(clazz, false);
		} catch (Throwable e) {
			throw ClassTools.<RuntimeException>sneaky(e);
		}
	}

	/** The class itself, then its superclasses from the nearest one, then interfaces. */
	public static Set<Class<?>> supertypes(Class<?> clazz, Set<Class<?>> result) {
		for (Class<?> c = clazz; c != null; c = c.getSuperclass()) result.add(c);
		for (Class<?> c = clazz; c != null; c = c.getSuperclass()) for (Class<?> itf : c.getInterfaces()) supertypes(itf, result);
		return result;
	}

	public static byte[] toByteArray(ClassNode node, boolean computeFrames) {
		ClassWriter writer = new KnotClassWriter(computeFrames ? ClassWriter.COMPUTE_MAXS | ClassWriter.COMPUTE_FRAMES : 0);
		node.accept(writer);
		return writer.toByteArray();
	}

	public static int depth(String name) {
		ClassNode node = ModClasses.get(name);
		if (node == null) return 0;
		return 1 + Math.max(depth(node.superName), node.interfaces.stream().mapToInt(ClassTools::depth).max().orElse(0));
	}

	public static Class<?> findClass(String internalName) throws ClassNotFoundException {
		return Class.forName(internalName.replace('/', '.'), false, classLoader);
	}

	/** For a generated class or file. A mod can be loaded several times, so a name must never repeat. */
	static String newName(String prefix) {
		return "modinjector/generated/" + prefix + "_" + names.incrementAndGet();
	}

	/** Whether the static initializer has run already. */
	static boolean isInitialized(Class<?> clazz) {
		try {
			Class<?> unsafeClass = Class.forName("jdk.internal.misc.Unsafe");
			Object unsafe = trusted.findStatic(unsafeClass, "getUnsafe", MethodType.methodType(unsafeClass)).invoke();
			MethodType type = MethodType.methodType(boolean.class, Class.class);
			return !(boolean) trusted.findVirtual(unsafeClass, "shouldBeInitialized", type).invoke(unsafe, clazz);
		} catch (Throwable e) {
			throw ClassTools.<RuntimeException>sneaky(e);
		}
	}

	public static boolean isAccessible(Class<?> clazz) {
		return (clazz.getModifiers() & (Modifier.PUBLIC | Modifier.PROTECTED)) != 0; // a protected inner class is public for the JVM
	}

	public static String accessibleSuper(Class<?> clazz) {
		do clazz = clazz.getSuperclass(); while (clazz != null && !isAccessible(clazz));
		return clazz == null ? "java/lang/Object" : Type.getInternalName(clazz);
	}

	@SuppressWarnings("unchecked")
	public static <T extends Throwable> T sneaky(Throwable e) throws T {
		throw (T) e;
	}
}
