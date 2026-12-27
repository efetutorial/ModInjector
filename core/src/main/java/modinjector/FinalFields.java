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

import static modinjector.ClassTools.findClass;
import static modinjector.ClassTools.isInitialized;
import static modinjector.ClassTools.sneaky;
import static modinjector.ClassTools.supertypes;
import static modinjector.Natives.deoptimizeReaders;
import static modinjector.Natives.openField;
import static modinjector.Natives.setField;
import static modinjector.Natives.watchField;
import static modinjector.ReflectionPatcher.expose;
import static modinjector.ReflectionPatcher.exposeOpenedFields;
import static modinjector.Environment.classLoader;
import static modinjector.Environment.trusted;

public final class FinalFields {

	/** Fields that are not final anymore, even if the mod fails to load: owner -> names. */
	private static final Map<String, Set<String>> openedFields = new ConcurrentHashMap<>();
	/** Fields of other classes that the mod writes to: {owner, name}. */
	private static final Set<List<String>> written = Rollback.set();

	/** Names of fields of the class that are not final anymore. */
	static Set<String> openedFields(String className) {
		return openedFields.getOrDefault(className, Collections.emptySet());
	}

	static void addWritten(String owner, String name) {
		written.add(List.of(owner, name));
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
				if (openField(clazz, name, desc)) {
					openedFields.computeIfAbsent(owner, k -> ConcurrentHashMap.newKeySet()).add(name);
					watchField(name, desc);
					Collections.addAll(added, owner, name);
				} else {
					System.out.println("[Injector] Each write to " + owner + "." + name + " will pause the game, this JVM can't make it not final");
					done = false;
				}
			}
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
}
