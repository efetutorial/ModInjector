package modinjector;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;

import static modinjector.ClassTools.loadClasses;
import static modinjector.ClassTools.sneaky;
import static modinjector.ClassTools.toByteArray;
import static modinjector.FieldStorage.values;

public final class AddedFields {

	/** A method that sets initial values of new fields: (Object self)void. */
	private record Initializer(String name, MethodHandle handle) {}

	/** Fields added by mixins: owner.name -> default value. The values themselves are in {@link FieldStorage}. */
	private static final Map<String, Object> addedDefaults = Rollback.map();
	/** targetClass -> initializers of new fields. */
	private static final Map<String, List<Initializer>> initializers = Rollback.map();
	/** Arrays with the initial value of a new field, {@link #getCell} copies them. */
	private static final Map<String, Object> templates = Rollback.map();
	private static final Set<String> volatileFields = Rollback.set();
	/** Integer, Long or Reference -> the generated class for {@link #addedUpdater}. */
	private static final Map<String, Class<?>> updaters = new ConcurrentHashMap<>();

	static void add(String owner, FieldNode field) {
		String key = owner + "." + field.name;
		if (field.value != null) addedDefaults.put(key, field.value);
		if ((field.access & Opcodes.ACC_VOLATILE) != 0) volatileFields.add(key);
	}

	/** Remembers how to set initial values of new fields in the objects that already exist. */
	static void addInitializer(String owner, Method method) throws IllegalAccessException {
		List<Initializer> known = initializers.computeIfAbsent(owner, k -> new CopyOnWriteArrayList<>());
		if (known.stream().anyMatch(initializer -> initializer.name().equals(method.getName()))) return;
		MethodHandle handle = MethodHandles.lookup().unreflect(method).asType(MethodType.methodType(void.class, Object.class));
		known.add(new Initializer(method.getName(), handle));
	}

	public static MethodHandle linkAddedField(MethodType type, int opcode, Class<?> owner, String key) throws ReflectiveOperationException {
		boolean isGet = opcode == Opcodes.GETFIELD || opcode == Opcodes.GETSTATIC, isVolatile = volatileFields.contains(key);
		Object template = template(key, isGet ? type.returnType() : type.lastParameterType());
		VarHandle.AccessMode get = isVolatile ? VarHandle.AccessMode.GET_VOLATILE : VarHandle.AccessMode.GET;
		VarHandle.AccessMode set = isVolatile ? VarHandle.AccessMode.SET_VOLATILE : VarHandle.AccessMode.SET;
		MethodHandle element = MethodHandles.arrayElementVarHandle(template.getClass()).toMethodHandle(isGet ? get : set);
		MethodHandle handle = MethodHandles.insertArguments(element, 1, 0);
		boolean isStatic = opcode == Opcodes.GETSTATIC || opcode == Opcodes.PUTSTATIC;
		handle = isStatic ? handle.bindTo(getCell(key, template, owner)) : MethodHandles.filterArguments(handle, 0, cellOf(owner, key, template));
		return MethodHandles.explicitCastArguments(handle, type);
	}

	/** VarHandle of a new field. The JDK has the methods needed for this since version 22. */
	public static VarHandle addedVarHandle(Field field, Class<?> owner, String key) throws ReflectiveOperationException {
		Object template = template(key, field.getType());
		VarHandle handle = MethodHandles.arrayElementVarHandle(template.getClass());
		if (Modifier.isStatic(field.getModifiers())) {
			handle = adapt("insertCoordinates", handle, 0, new Object[] {getCell(key, template, owner), 0});
		} else {
			handle = adapt("insertCoordinates", handle, 1, new Object[] {0});
			MethodHandle cell = cellOf(owner, key, template).asType(MethodType.methodType(template.getClass(), owner));
			handle = adapt("filterCoordinates", handle, 0, new MethodHandle[] {cell});
		}
		if (field.getType().isPrimitive() || field.getType() == Object.class) return handle;
		MethodHandle identity = MethodHandles.identity(Object.class);
		return adapt("filterValue", handle,
				identity.asType(MethodType.methodType(Object.class, field.getType())),
				identity.asType(MethodType.methodType(field.getType(), Object.class)));
	}

	/** A subclass of Atomic{kind}FieldUpdater that works through the VarHandle of a new field. */
	public static Object addedUpdater(String kind, Field field) throws Exception {
		Class<?> owner = field.getDeclaringClass(), expected = kind.equals("Integer") ? int.class : kind.equals("Long") ? long.class : null;
		if (expected == null ? field.getType().isPrimitive() : field.getType() != expected) {
			throw new IllegalArgumentException("Must be " + kind.toLowerCase() + " type");
		}
		if (!Modifier.isVolatile(field.getModifiers()) || Modifier.isStatic(field.getModifiers())) {
			throw new IllegalArgumentException("Must be volatile type");
		}

		if (!updaters.containsKey(kind)) {
			ClassNode node = generateUpdater(kind, expected == null ? "Ljava/lang/Object;" : Type.getDescriptor(expected));
			loadClasses(new byte[][] {toByteArray(node, true)}, clazz -> updaters.put(kind, clazz));
		}
		VarHandle handle = addedVarHandle(field, owner, Type.getInternalName(owner) + "." + field.getName());
		return updaters.get(kind).getConstructor(VarHandle.class).newInstance(handle);
	}

	private static ClassNode generateUpdater(String kind, String value) {
		String parent = "java/util/concurrent/atomic/Atomic" + kind + "FieldUpdater", name = "modinjector/generated/" + kind + "Updater";
		String handle = "Ljava/lang/invoke/VarHandle;", object = "(Ljava/lang/Object;";
		ClassNode node = new ClassNode();
		node.visit(Opcodes.V11, Opcodes.ACC_PUBLIC, name, null, parent, null);
		node.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, "handle", handle, null, null);
		MethodVisitor init = node.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(" + handle + ")V", null, null);
		init.visitVarInsn(Opcodes.ALOAD, 0);
		init.visitMethodInsn(Opcodes.INVOKESPECIAL, parent, "<init>", "()V", false);
		init.visitVarInsn(Opcodes.ALOAD, 0);
		init.visitVarInsn(Opcodes.ALOAD, 1);
		init.visitFieldInsn(Opcodes.PUTFIELD, name, "handle", handle);
		init.visitInsn(Opcodes.RETURN);

		addUpdaterMethod(node, "get", "getVolatile", object + ")" + value);
		addUpdaterMethod(node, "set", "setVolatile", object + value + ")V");
		addUpdaterMethod(node, "lazySet", "setRelease", object + value + ")V");
		addUpdaterMethod(node, "compareAndSet", "compareAndSet", object + value + value + ")Z");
		addUpdaterMethod(node, "weakCompareAndSet", "weakCompareAndSetPlain", object + value + value + ")Z");
		return node;
	}

	/** name(args) { return handle.target(args); } */
	private static void addUpdaterMethod(ClassNode node, String name, String target, String desc) {
		MethodNode body = new MethodNode(Opcodes.ACC_PUBLIC, name, desc, null, null);
		body.visitVarInsn(Opcodes.ALOAD, 0);
		body.visitFieldInsn(Opcodes.GETFIELD, node.name, "handle", "Ljava/lang/invoke/VarHandle;");
		int local = 1;
		for (Type argument : Type.getArgumentTypes(desc)) {
			body.visitVarInsn(argument.getOpcode(Opcodes.ILOAD), local);
			local += argument.getSize();
		}
		body.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/invoke/VarHandle", target, desc, false);
		body.visitInsn(Type.getReturnType(desc).getOpcode(Opcodes.IRETURN));
		node.methods.add(body);
	}

	public static VarHandle adapt(String name, Object... args) throws ReflectiveOperationException {
		for (Method m : MethodHandles.class.getMethods()) if (m.getName().equals(name)) return (VarHandle) m.invoke(null, args);
		throw new UnsupportedOperationException("VarHandle of a field added by a mixin needs Java 22");
	}

	public static Object template(String key, Class<?> type) {
		return templates.computeIfAbsent(key, k -> {
			Object cell = Array.newInstance(type.isPrimitive() ? type : Object.class, 1), value = addedDefaults.get(k);
			if (value == null) return cell;
			MethodHandle setter = MethodHandles.arrayElementSetter(cell.getClass());
			try { // the class file stores boolean, byte, char and short as Integer
				MethodHandles.explicitCastArguments(setter, MethodType.methodType(void.class, cell.getClass(), int.class, Object.class))
						.invokeWithArguments(cell, 0, value);
			} catch (Throwable e) {
				throw ClassTools.<RuntimeException>sneaky(e);
			}
			return cell;
		});
	}

	/** (Object self) -> cell of the field. */
	public static MethodHandle cellOf(Class<?> owner, String key, Object template) throws ReflectiveOperationException {
		MethodHandle handle = MethodHandles.lookup().findStatic(AddedFields.class, "getCell",
				MethodType.methodType(Object.class, String.class, Object.class, Object.class));
		handle = MethodHandles.insertArguments(handle, 0, key, template);
		String name = Type.getInternalName(owner);
		if (initializers.containsKey(name)) {
			MethodHandle initialize = MethodHandles.lookup().findStatic(AddedFields.class, "initialize",
					MethodType.methodType(void.class, List.class, Object.class));
			handle = MethodHandles.foldArguments(handle, MethodHandles.insertArguments(initialize, 0, initializers.get(name)));
		}
		return handle.asType(MethodType.methodType(template.getClass(), Object.class));
	}

	/** Runs initializers of new fields on the first access to an object that was created before the injection. */
	static void initialize(List<Initializer> initializers, Object self) {
		Map<String, Object> values = values(self);
		for (Initializer initializer : initializers) {
			if (values.get(initializer.name) == Boolean.TRUE) continue;
			synchronized (values) {
				if (values.putIfAbsent(initializer.name, Boolean.FALSE) != null) continue; // accessed by the initializer itself
				try {
					initializer.handle.invoke(self);
				} catch (Throwable e) {
					throw ClassTools.<RuntimeException>sneaky(e);
				}
				values.put(initializer.name, Boolean.TRUE);
			}
		}
	}

	/** Called by constructors of targetClass before field initializers. */
	public static void constructed(Object self, String initializer) {
		values(self).put(initializer, Boolean.TRUE);
	}

	/** A cell is an array of one element: primitives are not boxed, and a VarHandle has something to work with. */
	public static Object getCell(String key, Object template, Object self) {
		Map<String, Object> values = values(self);
		Object cell = values.get(key);
		if (cell != null) return cell;

		Object added = Array.newInstance(template.getClass().getComponentType(), 1);
		System.arraycopy(template, 0, added, 0, 1);
		cell = values.putIfAbsent(key, added);
		return cell == null ? added : cell;
	}
}
