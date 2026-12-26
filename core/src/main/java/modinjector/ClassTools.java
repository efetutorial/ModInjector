package modinjector;

import java.lang.invoke.MethodType;
import java.lang.ref.Reference;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.security.CodeSource;
import java.util.Set;
import java.util.function.Consumer;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;

import static modinjector.State.classLoader;
import static modinjector.State.modClasses;
import static modinjector.State.trusted;

public final class ClassTools {

	public static boolean printDebugClasses = false;
	public static Constructor<ClassWriter> classWriterConstructor = null;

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
				boolean isDuplicate = cause instanceof LinkageError && String.valueOf(cause.getMessage()).contains("duplicate class definition");
				if (!isDuplicate) throw new Exception("Can't load " + name, cause);
				clazz = findClass(name);
			}
			if (loadedCallback != null) loadedCallback.accept(clazz);
		}
	}

	public static ClassNode readClass(byte[] bytes) {
		ClassReader reader = new ClassReader(bytes);
		ClassNode classNode = new ClassNode();
		reader.accept(classNode, ClassReader.EXPAND_FRAMES);
		return classNode;
	}

	// par1 Reference KnotClassDelegate.class
	public static byte[] getClassBytes(Object knotClassDelegateInst, String className) throws NoSuchMethodException, InvocationTargetException, IllegalAccessException {
		// Класс KnotClassDelegate.class
		Class<?> kClassDelegate = knotClassDelegateInst.getClass();
		// Получает метод дающий байт-код класса после применения миксин
		Method methodGetBytes = kClassDelegate
				.getDeclaredMethod("getPostMixinClassByteArray", String.class, boolean.class);

		methodGetBytes.setAccessible(true);
		@SuppressWarnings("UnnecessaryLocalVariable")
		byte[] clazzAfterMixins = (byte[]) methodGetBytes.invoke(knotClassDelegateInst, className, false); // true тут юзается только для Log4j класса (судя по MinecraftGameProvider.setupLogHandler)

		return clazzAfterMixins;
	}

	public static byte[] generateFixedWriter() {
		ClassWriter cw = new ClassWriter(0);
		String writerName = "modinjector/injection/FixedClassWriter";

		cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC + Opcodes.ACC_SUPER, writerName, null, "org/objectweb/asm/ClassWriter", null);

		// Добавляем поле для хранения лоадера
		cw.visitField(Opcodes.ACC_PRIVATE + Opcodes.ACC_FINAL, "loader", "Ljava/lang/ClassLoader;", null, null).visitEnd();

		// Конструктор: public FixedClassWriter(int flags, ClassLoader loader)
		{
			MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(ILjava/lang/ClassLoader;)V", null, null);
			mv.visitCode();
			mv.visitVarInsn(Opcodes.ALOAD, 0); // this
			mv.visitVarInsn(Opcodes.ILOAD, 1); // flags
			mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "org/objectweb/asm/ClassWriter", "<init>", "(I)V", false);

			mv.visitVarInsn(Opcodes.ALOAD, 0); // this
			mv.visitVarInsn(Opcodes.ALOAD, 2); // loader
			mv.visitFieldInsn(Opcodes.PUTFIELD, writerName, "loader", "Ljava/lang/ClassLoader;");

			mv.visitInsn(Opcodes.RETURN);
			mv.visitMaxs(3, 3); // enough for this, flags and loader
			mv.visitEnd();
		}

		// Переопределяем getClassLoader()
		{
			MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PROTECTED, "getClassLoader", "()Ljava/lang/ClassLoader;", null, null);
			mv.visitCode();
			mv.visitVarInsn(Opcodes.ALOAD, 0); // this
			mv.visitFieldInsn(Opcodes.GETFIELD, writerName, "loader", "Ljava/lang/ClassLoader;");
			mv.visitInsn(Opcodes.ARETURN);
			mv.visitMaxs(1, 1);
			mv.visitEnd();
		}

		cw.visitEnd();
		return cw.toByteArray();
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
			return (Method[]) trusted.findVirtual(Class.class, "getDeclaredMethods0", MethodType.methodType(Method[].class, boolean.class)).invoke(clazz, false);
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

	public static ClassWriter newWriter(int flags) throws ReflectiveOperationException {
		classWriterConstructor.setAccessible(true);
		return classWriterConstructor.newInstance(flags, classLoader);
	}

	public static byte[] toByteArray(ClassNode targetClass, boolean flags) throws Exception {
		ClassWriter cw = newWriter(flags ? ClassWriter.COMPUTE_MAXS | ClassWriter.COMPUTE_FRAMES : 0);
		targetClass.accept(cw);
		return cw.toByteArray();
	}

	public static int depth(String name) {
		ClassNode node = modClasses.get(name);
		if (node == null) return 0;
		return 1 + Math.max(depth(node.superName), node.interfaces.stream().mapToInt(ClassTools::depth).max().orElse(0));
	}

	public static Class<?> findClass(String internalName) throws ClassNotFoundException {
		return Class.forName(internalName.replace('/', '.'), false, classLoader);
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
