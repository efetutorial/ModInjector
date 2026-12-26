package modinjector;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.lang.ref.PhantomReference;
import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import static modinjector.ClassTools.loadClasses;
import static modinjector.ClassTools.sneaky;
import static modinjector.ClassTools.toByteArray;
import static modinjector.State.trusted;

public final class AddedFields {

	/** Fields added by mixins: owner.name -> default value. The values themselves are in {@link #records}. */
	public static final Map<String, Object> addedDefaults = new ConcurrentHashMap<>();
	/** targetClass -> initializers of new fields: {name, MethodHandle}. */
	public static final Map<String, List<Object[]>> initializers = new ConcurrentHashMap<>();
	/** Initial value of the cell of a new field, see {@link #getCell}. */
	public static final Map<String, Object> cells = new ConcurrentHashMap<>();
	public static final Set<String> volatileFields = ConcurrentHashMap.newKeySet();
	public static final Map<String, Class<?>> updaters = new ConcurrentHashMap<>();
	// ADDED FIELDS STORAGE

	/**
	 * Values of new fields: identityHashCode -> records {VALUES, PROBE, KEY, ALIVE, STATE}.
	 * A value may refer to its own object, and an ordinary weak map would never release such an object. So records that
	 * have not been used for a long time are held through a FinalReference for a while: the garbage collector tells when
	 * nobody else needs the values, and then the WeakReference shows whether the object is alive. This adds no pauses.
	 */
	public static final Map<Integer, Object[][]> records = new ConcurrentHashMap<>();
	public static final int VALUES = 0, PROBE = 1, KEY = 2, ALIVE = 3, STATE = 4; // STATE = {last access, interval, whether it was used}
	public static final ReferenceQueue<Object> queue = new ReferenceQueue<>();
	/** PROBE -> record, KEY -> identityHashCode. */
	public static final Map<Reference<?>, Object> references = new ConcurrentHashMap<>();
	public static final Map<Class<?>, long[]> referenceOffsets = new HashMap<>();
	/** Milliseconds between checks of unused records, each one advances the clock by one. */
	public static int checkInterval = 60_000;
	/** Milliseconds to wait for the garbage collector before looking at the time again. */
	private static final long QUEUE_TIMEOUT = 5_000;
	/** The longest interval of a record in ticks of the clock, it doubles every time the record turns out to be in use. */
	private static final int MAX_INTERVAL = 64;
	/** How much work, as counted by {@link #probe}, one check may do, so that it does not take long. */
	private static final int CHECK_BUDGET = 200_000;
	/** Limits of the search for an object among everything its values refer to: visited objects and objects waiting for a visit. */
	private static final int MAX_SEEN = 10_000, MAX_QUEUED = 100_000;
	public static volatile int clock;

	public static MethodHandle linkAddedField(MethodType type, int opcode, Class<?> owner, String key) throws ReflectiveOperationException {
		boolean isGet = opcode == Opcodes.GETFIELD || opcode == Opcodes.GETSTATIC, isVolatile = volatileFields.contains(key);
		Object template = template(key, isGet ? type.returnType() : type.lastParameterType());
		VarHandle.AccessMode mode = isGet ? isVolatile ? VarHandle.AccessMode.GET_VOLATILE : VarHandle.AccessMode.GET : isVolatile ? VarHandle.AccessMode.SET_VOLATILE : VarHandle.AccessMode.SET;
		MethodHandle handle = MethodHandles.insertArguments(MethodHandles.arrayElementVarHandle(template.getClass()).toMethodHandle(mode), 1, 0);
		handle = opcode == Opcodes.GETSTATIC || opcode == Opcodes.PUTSTATIC ? handle.bindTo(getCell(key, template, owner)) : MethodHandles.filterArguments(handle, 0, cellOf(owner, key, template));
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
			handle = adapt("filterCoordinates", handle, 0, new MethodHandle[] {cellOf(owner, key, template).asType(MethodType.methodType(template.getClass(), owner))});
		}
		if (field.getType().isPrimitive() || field.getType() == Object.class) return handle;
		MethodHandle identity = MethodHandles.identity(Object.class);
		return adapt("filterValue", handle, identity.asType(MethodType.methodType(Object.class, field.getType())), identity.asType(MethodType.methodType(field.getType(), Object.class)));
	}

	/** A subclass of Atomic{kind}FieldUpdater that works through the VarHandle of a new field. */
	public static Object addedUpdater(String kind, Field field) throws Exception {
		Class<?> owner = field.getDeclaringClass(), expected = kind.equals("Integer") ? int.class : kind.equals("Long") ? long.class : null;
		if (expected == null ? field.getType().isPrimitive() : field.getType() != expected) throw new IllegalArgumentException("Must be " + kind.toLowerCase() + " type");
		if (!Modifier.isVolatile(field.getModifiers()) || Modifier.isStatic(field.getModifiers())) throw new IllegalArgumentException("Must be volatile type");

		String parent = "java/util/concurrent/atomic/Atomic" + kind + "FieldUpdater", name = "modinjector/generated/" + kind + "Updater";
		Class<?> updater = updaters.get(kind);
		if (updater == null) {
			String value = expected == null ? "Ljava/lang/Object;" : Type.getDescriptor(expected), handle = "Ljava/lang/invoke/VarHandle;";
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

			String object = "(Ljava/lang/Object;";
			String[][] methods = {
					{"get", "getVolatile", object + ")" + value},
					{"set", "setVolatile", object + value + ")V"},
					{"lazySet", "setRelease", object + value + ")V"},
					{"compareAndSet", "compareAndSet", object + value + value + ")Z"},
					{"weakCompareAndSet", "weakCompareAndSetPlain", object + value + value + ")Z"},
			};
			for (String[] m : methods) {
				MethodNode body = new MethodNode(Opcodes.ACC_PUBLIC, m[0], m[2], null, null);
				body.visitVarInsn(Opcodes.ALOAD, 0);
				body.visitFieldInsn(Opcodes.GETFIELD, name, "handle", handle);
				int local = 1;
				for (Type argument : Type.getArgumentTypes(m[2])) {
					body.visitVarInsn(argument.getOpcode(Opcodes.ILOAD), local);
					local += argument.getSize();
				}
				body.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/invoke/VarHandle", m[1], m[2], false);
				body.visitInsn(Type.getReturnType(m[2]).getOpcode(Opcodes.IRETURN));
				node.methods.add(body);
			}
			loadClasses(new byte[][] {toByteArray(node, true)}, clazz -> updaters.put(kind, clazz));
			updater = updaters.get(kind);
		}
		return updater.getConstructor(VarHandle.class).newInstance(addedVarHandle(field, owner, Type.getInternalName(owner) + "." + field.getName()));
	}

	public static VarHandle adapt(String name, Object... args) throws ReflectiveOperationException {
		for (Method m : MethodHandles.class.getMethods()) if (m.getName().equals(name)) return (VarHandle) m.invoke(null, args);
		throw new UnsupportedOperationException("VarHandle of a field added by a mixin needs Java 22");
	}

	public static Object template(String key, Class<?> type) {
		return cells.computeIfAbsent(key, k -> {
			Object cell = Array.newInstance(type.isPrimitive() ? type : Object.class, 1), value = addedDefaults.get(k);
			if (value == null) return cell;
			MethodHandle setter = MethodHandles.arrayElementSetter(cell.getClass());
			try { // the class file stores boolean, byte, char and short as Integer
				MethodHandles.explicitCastArguments(setter, MethodType.methodType(void.class, cell.getClass(), int.class, Object.class)).invokeWithArguments(cell, 0, value);
			} catch (Throwable e) {
				throw ClassTools.<RuntimeException>sneaky(e);
			}
			return cell;
		});
	}

	/** (Object self) -> cell of the field. */
	public static MethodHandle cellOf(Class<?> owner, String key, Object template) throws ReflectiveOperationException {
		MethodHandle handle = MethodHandles.lookup().findStatic(AddedFields.class, "getCell", MethodType.methodType(Object.class, String.class, Object.class, Object.class));
		handle = MethodHandles.insertArguments(handle, 0, key, template);
		String name = Type.getInternalName(owner);
		if (initializers.containsKey(name)) {
			MethodHandle initialize = MethodHandles.lookup().findStatic(AddedFields.class, "initialize", MethodType.methodType(void.class, List.class, Object.class));
			handle = MethodHandles.foldArguments(handle, MethodHandles.insertArguments(initialize, 0, initializers.get(name)));
		}
		return handle.asType(MethodType.methodType(template.getClass(), Object.class));
	}

	/** Runs initializers of new fields on the first access to an object that was created before the injection. */
	public static void initialize(List<Object[]> initializers, Object self) {
		Map<String, Object> values = values(self);
		for (Object[] initializer : initializers) {
			String name = (String) initializer[0];
			if (values.get(name) == Boolean.TRUE) continue;
			synchronized (values) {
				if (values.putIfAbsent(name, Boolean.FALSE) != null) continue; // accessed by the initializer itself
				try {
					((MethodHandle) initializer[1]).invoke(self);
				} catch (Throwable e) {
					throw ClassTools.<RuntimeException>sneaky(e);
				}
				values.put(name, Boolean.TRUE);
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

	public static Object[] findRecord(Object[][] bucket, Object self) {
		//noinspection unchecked
		if (bucket != null) for (Object[] record : bucket) if (((Reference<Object>) record[KEY]).refersTo(self)) return record;
		return null;
	}

	public static Map<String, Object> values(Object self) {
		Integer hash = System.identityHashCode(self);
		Object[] record = findRecord(records.get(hash), self);
		if (record == null) {
			record = findRecord(records.compute(hash, (k, bucket) -> {
				if (findRecord(bucket, self) != null) return bucket;
				Object[][] result = bucket == null ? new Object[1][] : Arrays.copyOf(bucket, bucket.length + 1);
				Reference<?> key = new PhantomReference<>(self, queue);
				references.put(key, hash);
				result[result.length - 1] = new Object[] {new ConcurrentHashMap<String, Object>(), null, key, null, new int[] {clock, 2, 1}};
				return result;
			}), self);
		}
		synchronized (record) {
			((int[]) record[STATE])[0] = clock;
			((int[]) record[STATE])[2] = 1;
			return record[VALUES] == null ? restore(record) : cast(record[VALUES]);
		}
	}

	@SuppressWarnings("unchecked")
	public static Map<String, Object> cast(Object values) {
		return (Map<String, Object>) values;
	}

	/** Values of a record, even if it is being checked right now. ZGC may return null for a moment. */
	public static Map<String, Object> peek(Object[] record) {
		Object values = record[VALUES];
		while (values == null && (values = ((Reference<?>) record[PROBE]).get()) == null) Thread.onSpinWait();
		return cast(values);
	}

	public static Map<String, Object> restore(Object[] record) {
		record[VALUES] = peek(record);
		references.remove((Reference<?>) record[PROBE]);
		record[PROBE] = record[ALIVE] = null;
		return cast(record[VALUES]);
	}

	public static void cleanFields() {
		long last = System.currentTimeMillis();
		while (true) {
			try {
				Reference<?> reference = queue.remove(QUEUE_TIMEOUT);
				Object source = reference == null ? null : references.remove(reference);
				if (source instanceof Integer) { // the object is gone
					records.compute((Integer) source, (k, bucket) -> {
						Object[][] rest = Arrays.stream(bucket).filter(r -> r[KEY] != reference).toArray(Object[][]::new);
						return rest.length == 0 ? null : rest;
					});
				} else if (source != null) {
					Object[] record = (Object[]) source;
					synchronized (record) {
						if (record[PROBE] == reference && ((Reference<?>) record[ALIVE]).get() != null) {
							restore(record);
							int[] state = (int[]) record[STATE];
							state[1] = Math.min(state[1] * 2, MAX_INTERVAL);
						}
					}
				}
				if (System.currentTimeMillis() - last < checkInterval) continue;
				last = System.currentTimeMillis();
				clock++;
				int budget = CHECK_BUDGET;
				for (Object[][] bucket : records.values()) for (Object[] record : bucket) if (budget > 0) budget -= probe(record);
			} catch (Throwable e) {
				e.printStackTrace();
			}
		}
	}

	/** Releases values of a record that has not been used for a long time if they refer to their own object. */
	public static int probe(Object[] record) throws Throwable {
		int[] state = (int[]) record[STATE];
		Map<String, Object> values;
		synchronized (record) {
			if (record[VALUES] == null || clock - state[0] < state[1]) return 0;
			values = cast(record[VALUES]);
			state[0] = clock;
			state[2] = 0;
		}

		Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
		Object self = findSelf(record, values, seen);
		synchronized (record) {
			if (self == null) {
				state[1] = Math.min(state[1] * 2, MAX_INTERVAL);
			} else if (state[2] == 0 && record[VALUES] != null) {
				MethodType constructor = MethodType.methodType(void.class, Object.class, ReferenceQueue.class);
				Reference<?> probe = (Reference<?>) trusted.findConstructor(Class.forName("java.lang.ref.FinalReference"), constructor).invoke((Object) values, queue);
				references.put(probe, record);
				record[PROBE] = probe;
				record[ALIVE] = new WeakReference<>(self);
				record[VALUES] = null;
			}
		}
		return seen.size();
	}

	public static Object findSelf(Object[] record, Map<String, Object> values, Set<Object> seen) throws Throwable {
		Class<?> unsafeClass = Class.forName("jdk.internal.misc.Unsafe");
		Object unsafe = trusted.findStatic(unsafeClass, "getUnsafe", MethodType.methodType(unsafeClass)).invoke();
		MethodHandle getReference = trusted.findVirtual(unsafeClass, "getReference", MethodType.methodType(Object.class, Object.class, long.class)).bindTo(unsafe);
		MethodHandle getFields = trusted.findVirtual(Class.class, "getDeclaredFields0", MethodType.methodType(Field[].class, boolean.class));
		MethodHandle getOffset = trusted.findVirtual(unsafeClass, "objectFieldOffset", MethodType.methodType(long.class, Field.class)).bindTo(unsafe);

		Deque<Object> next = new ArrayDeque<>(values.values());
		while (!next.isEmpty() && seen.size() < MAX_SEEN && next.size() < MAX_QUEUED) {
			Object object = next.poll();
			if (object instanceof String || object instanceof Number || object instanceof Boolean || object instanceof Class || object instanceof Reference || !seen.add(object)) continue;
			//noinspection unchecked
			if (((Reference<Object>) record[KEY]).refersTo(object)) return object;

			Object[] other = findRecord(records.get(System.identityHashCode(object)), object);
			if (other != null) {
				synchronized (other) {
					next.addAll(peek(other).values());
				}
			}
			if (object instanceof Object[]) {
				for (Object element : (Object[]) object) if (element != null) next.add(element);
				continue;
			}
			long[] offsets = referenceOffsets.get(object.getClass());
			if (offsets == null) {
				List<Long> found = new ArrayList<>();
				for (Class<?> c = object.getClass(); c != null; c = c.getSuperclass()) {
					for (Field f : (Field[]) getFields.invoke(c, false)) {
						if (!Modifier.isStatic(f.getModifiers()) && !f.getType().isPrimitive()) found.add((long) getOffset.invoke(f));
					}
				}
				referenceOffsets.put(object.getClass(), offsets = found.stream().mapToLong(Long::longValue).toArray());
			}
			for (long offset : offsets) {
				Object value = (Object) getReference.invoke(object, offset);
				if (value != null) next.add(value);
			}
		}
		return null;
	}
}
