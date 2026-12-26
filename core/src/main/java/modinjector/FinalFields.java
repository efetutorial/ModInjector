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
import static modinjector.ClassTools.readClass;
import static modinjector.ClassTools.sneaky;
import static modinjector.ClassTools.supertypes;
import static modinjector.GameRewriter.watchChangedClasses;
import static modinjector.Natives.deoptimizeReaders;
import static modinjector.Natives.openField;
import static modinjector.Natives.setField;
import static modinjector.Natives.watchField;
import static modinjector.Redefinitions.classBytes;
import static modinjector.Redefinitions.pending;
import static modinjector.ReflectionPatcher.expose;
import static modinjector.ReflectionPatcher.exposed;
import static modinjector.State.classLoader;
import static modinjector.State.modClasses;
import static modinjector.State.targets;
import static modinjector.State.trusted;

public final class FinalFields {

	/** Outer class -> (value -> {owner, name, desc}) of constants inlined by javac. */
	public static final Map<String, Map<Object, String[]>> constants = new ConcurrentHashMap<>();
	/** Fields that are not final anymore: owner -> names. */
	public static final Map<String, Set<String>> openedFields = new ConcurrentHashMap<>();
	/** Fields of other classes that the mod writes to: {owner, name}. */
	public static final Set<List<String>> written = ConcurrentHashMap.newKeySet();

	public static Field findField(Class<?> owner, String name) {
		for (Class<?> c : supertypes(owner, new LinkedHashSet<>())) for (Field f : c.getDeclaredFields()) if (f.getName().equals(name)) return f;
		return null;
	}

	/** A setter that can write to final fields too. */
	public static MethodHandle setter(MethodHandles.Lookup lookup, Class<?> owner, String name) throws ReflectiveOperationException {
		Field field = findField(owner, name);
		if (field == null) throw new NoSuchFieldException(owner.getName() + "." + name);
		field.setAccessible(true);
		if (!isConstant(field)) return lookup.unreflectSetter(field);

		if (openFields(Collections.singletonList(field))) return trusted.unreflectSetter(freshField(field));
		// this JVM does not allow removing final: write through JNI and drop the code that remembers the old value after each write
		boolean isStatic = Modifier.isStatic(field.getModifiers());
		Class.forName(field.getDeclaringClass().getName(), true, classLoader); // otherwise <clinit> will overwrite the value
		MethodHandle handle = MethodHandles.lookup().findStatic(FinalFields.class, "setFinal", MethodType.methodType(void.class, Field.class, Object.class, Object.class)).bindTo(field);
		if (isStatic) handle = MethodHandles.insertArguments(handle, 0, (Object) null);
		return handle.asType(isStatic ? MethodType.methodType(void.class, field.getType()) : MethodType.methodType(void.class, owner, field.getType()));
	}

	/** The JIT treats these fields as constants, and neither reflection nor MethodHandle can write to them. */
	public static boolean isConstant(Field field) {
		return Modifier.isFinal(field.getModifiers()) && (Modifier.isStatic(field.getModifiers()) || field.getDeclaringClass().isRecord());
	}

	/** Prepares fields in advance, so that the pause for dropping code happens while the mod is loading and not on the first write. */
	public static void openWrittenFields() throws ClassNotFoundException {
		List<Field> fields = new ArrayList<>();
		for (List<String> entry : written) {
			Field field = modClasses.containsKey(entry.get(0)) ? null : findField(findClass(entry.get(0)), entry.get(1));
			if (field != null && isConstant(field)) fields.add(field);
		}
		openFields(fields);
	}

	public static boolean openFields(List<Field> fields) {
		synchronized (State.class) {
			List<String> added = new ArrayList<>();
			boolean done = true;
			for (Field field : fields) {
				Class<?> clazz = field.getDeclaringClass();
				String owner = Type.getInternalName(clazz), name = field.getName(), desc = Type.getDescriptor(field.getType());
				if (openedFields.getOrDefault(owner, Collections.emptySet()).contains(name)) continue;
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
			if (pending == null && !constants.isEmpty()) watchChangedClasses();
			if (added.isEmpty()) return done;
			deoptimizeReaders(added.toArray(new String[0]));
			for (Class<?> target : targets) if (exposed.containsKey(target)) expose(target);
			return done;
		}
	}

	/** Reflection remembers how the field looked before, but the JVM already returns it without final. */
	public static Field freshField(Field field) {
		try {
			Field[] fields = (Field[]) trusted.findVirtual(Class.class, "getDeclaredFields0", MethodType.methodType(Field[].class, boolean.class)).invoke(field.getDeclaringClass(), false);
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
		for (Class<?> target : targets) expose(target);
	}

	/** Numbers up to this one are in almost any code, so finding one says nothing about the field. The limit is a guess. */
	private static final int MAX_COMMON_NUMBER = 5;

	/**
	 * javac puts the values of such constants right into the code. There is no way to know where a number in another class came from,
	 * so only equal values inside the same outer class are replaced with reading the field.
	 */
	public static void replaceInlined(Field field) {
		String owner = Type.getInternalName(field.getDeclaringClass()), outer = owner.split("\\$")[0];
		Object value = null;
		boolean ambiguous = false;
		List<FieldNode> fields = readClass(classBytes(field.getDeclaringClass())).fields;
		for (FieldNode f : fields) if (f.name.equals(field.getName())) value = f.value;
		if (value == null) return;
		for (FieldNode f : fields) ambiguous |= value.equals(f.value) && !f.name.equals(field.getName());
		if (constants.containsKey(outer) && constants.get(outer).containsKey(value)) return;

		ambiguous |= value instanceof Number number && Math.abs(number.doubleValue()) <= MAX_COMMON_NUMBER;
		String result = ambiguous ? "its value is too common to replace" : "only " + outer + " will see the new value";
		System.out.println("[Injector] " + owner + "." + field.getName() + " is inlined by javac, " + result + ". Use @ModifyConstant for other places");
		if (ambiguous) return;
		constants.computeIfAbsent(outer, k -> new ConcurrentHashMap<>()).put(value, new String[] {owner, field.getName(), Type.getDescriptor(field.getType())});
	}
}
