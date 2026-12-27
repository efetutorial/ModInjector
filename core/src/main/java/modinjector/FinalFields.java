package modinjector;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.objectweb.asm.Type;
import org.objectweb.asm.tree.FieldNode;

import static modinjector.ClassTools.findClass;
import static modinjector.ClassTools.isInitialized;
import static modinjector.ClassTools.readClass;
import static modinjector.ClassTools.sneaky;
import static modinjector.ClassTools.supertypes;
import static modinjector.GameRewriter.watchChangedClasses;
import static modinjector.Natives.deoptimizeReaders;
import static modinjector.Natives.openField;
import static modinjector.Natives.setField;
import static modinjector.Natives.watchField;
import static modinjector.Redefinitions.classBytes;
import static modinjector.ReflectionPatcher.expose;
import static modinjector.ReflectionPatcher.exposeOpenedFields;
import static modinjector.Environment.classLoader;
import static modinjector.Environment.trusted;

public final class FinalFields {

	/** Outer class -> (value -> its field) of constants inlined by javac. */
	private static final Map<String, Map<Object, Constant>> constants = new ConcurrentHashMap<>();
	/** Fields that are not final anymore, even if the mod fails to load: owner -> names. */
	private static final Map<String, Set<String>> openedFields = new ConcurrentHashMap<>();
	/** Fields of other classes that the mod writes to: {owner, name}. */
	private static final Set<List<String>> written = Rollback.set();

	record Constant(String owner, String name, String desc) {}

	/** Constants whose values may be found in the code of the class. */
	static Map<Object, Constant> constantsFor(String className) {
		return constants.getOrDefault(outerClass(className), Collections.emptyMap());
	}

	/** Outer classes with constants. */
	static Set<String> constantOwners() {
		return Collections.unmodifiableSet(constants.keySet());
	}

	/** Names of fields of the class that are not final anymore. */
	static Set<String> openedFields(String className) {
		return openedFields.getOrDefault(className, Collections.emptySet());
	}

	static void addWritten(String owner, String name) {
		written.add(List.of(owner, name));
	}

	private static String outerClass(String className) {
		return className.split("\\$")[0];
	}

	public static Field findField(Class<?> owner, String name) {
		for (Class<?> c : supertypes(owner, new LinkedHashSet<>())) for (Field f : c.getDeclaredFields()) if (f.getName().equals(name)) return f;
		return null;
	}

	/** A setter that can write to final fields too. */
	public static MethodHandle setter(MethodHandles.Lookup lookup, Class<?> owner, String name) throws ReflectiveOperationException {
		Field field = findField(owner, name);
		if (field == null) throw new NoSuchFieldException(owner.getName() + "." + name);
		field.setAccessible(true);
		MethodHandle setter = setter(lookup, owner, field);
		boolean canBeCleared = Modifier.isStatic(field.getModifiers()) && !field.getType().isPrimitive();
		if (!canBeCleared || !Redefinitions.isLoadingHere()) return setter;

		MethodType writeType = MethodType.methodType(void.class, Field.class, MethodHandle.class, Object.class);
		MethodHandle write = MethodHandles.lookup().findStatic(FinalFields.class, "writeStatic", writeType);
		return MethodHandles.insertArguments(write, 0, field, setter).asType(setter.type());
	}

	/** A mod that does not need the old value anymore writes null, but the old code of the game still reads the field. */
	private static void writeStatic(Field field, MethodHandle setter, Object value) throws Throwable {
		if (value == null && Redefinitions.isLoadingHere()) {
			Redefinitions.clearLater(field, setter);
		} else {
			Redefinitions.keep(field);
			setter.invoke(value);
		}
	}

	private static MethodHandle setter(MethodHandles.Lookup lookup, Class<?> owner, Field field) throws ReflectiveOperationException {
		if (!isConstant(field)) return lookup.unreflectSetter(field);

		Class.forName(field.getDeclaringClass().getName(), true, classLoader); // before it, the JVM can't open the field, and <clinit> would overwrite the value
		if (openFields(Collections.singletonList(field))) return trusted.unreflectSetter(freshField(field));
		// this JVM does not allow removing final: write through JNI and drop the code that remembers the old value after each write
		boolean isStatic = Modifier.isStatic(field.getModifiers());
		MethodType setterType = MethodType.methodType(void.class, Field.class, Object.class, Object.class);
		MethodHandle handle = MethodHandles.lookup().findStatic(FinalFields.class, "setFinal", setterType).bindTo(field);
		if (isStatic) handle = MethodHandles.insertArguments(handle, 0, (Object) null);
		MethodType type = MethodType.methodType(void.class, field.getType());
		return handle.asType(isStatic ? type : type.insertParameterTypes(0, owner));
	}

	/** The JIT treats these fields as constants, and neither reflection nor MethodHandle can write to them. */
	public static boolean isConstant(Field field) {
		return Modifier.isFinal(field.getModifiers()) && (Modifier.isStatic(field.getModifiers()) || field.getDeclaringClass().isRecord());
	}

	/** Prepares fields in advance, so that the pause for dropping code happens while the mod is loading and not on the first write. */
	public static void openWrittenFields() throws ClassNotFoundException {
		List<Field> fields = new ArrayList<>();
		for (List<String> entry : written) {
			Field field = ModClasses.contains(entry.get(0)) ? null : findField(findClass(entry.get(0)), entry.get(1));
			if (field != null && isConstant(field) && isInitialized(field.getDeclaringClass())) fields.add(field);
		}
		openFields(fields);
	}

	public static boolean openFields(List<Field> fields) {
		synchronized (Environment.class) {
			List<String> added = new ArrayList<>();
			boolean done = true;
			for (Field field : fields) {
				Class<?> clazz = field.getDeclaringClass();
				String owner = Type.getInternalName(clazz), name = field.getName(), desc = Type.getDescriptor(field.getType());
				if (openedFields(owner).contains(name)) continue;
				replaceInlined(field);
				if (openField(clazz, name, desc)) {
					openedFields.computeIfAbsent(owner, k -> ConcurrentHashMap.newKeySet()).add(name);
					watchField(name, desc);
					Collections.addAll(added, owner, name);
				} else {
					System.out.println("[Injector] Each write to " + owner + "." + name + " will pause the game, this JVM can't make it not final");
					done = false;
				}
			}
			if (!Redefinitions.isCollecting() && !constants.isEmpty()) watchChangedClasses();
			if (added.isEmpty()) return done;
			deoptimizeReaders(added.toArray(new String[0]));
			exposeOpenedFields();
			return done;
		}
	}

	/** Reflection remembers how the field looked before, but the JVM already returns it without final. */
	public static Field freshField(Field field) {
		try {
			MethodHandle getFields = trusted.findVirtual(Class.class, "getDeclaredFields0", MethodType.methodType(Field[].class, boolean.class));
			Field[] fields = (Field[]) getFields.invoke(field.getDeclaringClass(), false);
			for (Field f : fields) if (f.getName().equals(field.getName()) && f.getType() == field.getType()) return f;
			throw new NoSuchFieldException(field.toString());
		} catch (Throwable e) {
			throw ClassTools.<RuntimeException>sneaky(e);
		}
	}

	public static void setFinal(Field field, Object self, Object value) throws Exception {
		if (Objects.equals(field.get(self), value) && (field.getType().isPrimitive() || field.get(self) == value)) return;
		setField(field, self, value);
		deoptimizeReaders(new String[] {Type.getInternalName(field.getDeclaringClass()), field.getName()});
		for (Class<?> target : MixinConfigs.targets()) expose(target);
	}

	/** Numbers up to this one are in almost any code, so finding one says nothing about the field. The limit is a guess. */
	private static final int MAX_COMMON_NUMBER = 5;

	/**
	 * javac puts the values of such constants right into the code. There is no way to know where a number in another class came from,
	 * so only equal values inside the same outer class are replaced with reading the field.
	 */
	public static void replaceInlined(Field field) {
		String owner = Type.getInternalName(field.getDeclaringClass()), outer = outerClass(owner);
		Object value = null;
		boolean ambiguous = false;
		List<FieldNode> fields = readClass(classBytes(field.getDeclaringClass())).fields;
		for (FieldNode f : fields) if (f.name.equals(field.getName())) value = f.value;
		if (value == null) return;
		for (FieldNode f : fields) ambiguous |= value.equals(f.value) && !f.name.equals(field.getName());
		if (constantsFor(owner).containsKey(value)) return;

		ambiguous |= value instanceof Number number && Math.abs(number.doubleValue()) <= MAX_COMMON_NUMBER;
		String result = ambiguous ? "its value is too common to replace" : "only " + outer + " will see the new value";
		System.out.println("[Injector] " + owner + "." + field.getName() + " is inlined by javac, " + result
				+ ". Use @ModifyConstant for other places");
		if (ambiguous) return;
		Constant constant = new Constant(owner, field.getName(), Type.getDescriptor(field.getType()));
		constants.computeIfAbsent(outer, k -> new ConcurrentHashMap<>()).put(value, constant);
	}
}
