package modinjector;

import java.lang.invoke.MethodHandles;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

public final class Natives {

	/** Bytecode of a class as it is loaded in the JVM now. Does not stop the game. */
	public static native byte[] loadedBytes(Class<?> clazz);
	/** Changes all classes at one moment. If the JVM rejects one of them, throws and changes none. */
	public static native void redefineClasses(Class<?>[] classes, byte[][] bytes);
	/** Writes to any field, including static final fields and records. */
	public static native void setField(Field field, Object self, Object value);
	/** A Lookup without access checks, also for JDK internals. */
	public static native MethodHandles.Lookup trustedLookup();
	/** Removes final and sealed from a loaded class. false - the layout of classes in this JVM is unknown. */
	public static native boolean openClass(Class<?> clazz, int access, String[] permitted);
	/** Removes final from a field of a loaded class. */
	public static native boolean openField(Class<?> clazz, String name, String desc);
	/** Allows subclasses to call a private constructor. */
	public static native boolean openConstructor(Class<?> clazz, Constructor<?> constructor);
	/** Puts a method of holder in the method tables of target and its subclasses instead of the method of parent. */
	public static native boolean patchVirtual(Class<?> target, Class<?> parent, Method original, Class<?> holder, Method replacement);
	/** Enables {@link GameRewriter#rewrite} for classes with casts to types, super calls of methods or mentions in the constant pool. */
	public static native void watchClasses(String[] types, String[] methods, String[] mentions);
	/** Enables {@link GameRewriter#rewrite} for classes that access the field. */
	public static native void watchField(String name, String desc);
	/** Drops compiled code of classes that access owner.name, and the code that still treats opened classes as final. */
	public static native void deoptimizeReaders(String[] ownersAndNames);
}
