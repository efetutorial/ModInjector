package modinjector;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.ref.SoftReference;
import java.lang.reflect.AccessibleObject;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import static modinjector.AddedFields.addedUpdater;
import static modinjector.AddedFields.addedVarHandle;
import static modinjector.AddedFields.linkAddedField;
import static modinjector.FieldStorage.values;
import static modinjector.Assets.call;
import static modinjector.ClassTools.findClass;
import static modinjector.ClassTools.sneaky;
import static modinjector.FinalFields.setter;
import static modinjector.Linker.findStatic;
import static modinjector.MixinApplier.handlersOf;
import static modinjector.Environment.classLoader;
import static modinjector.Environment.trusted;

public final class ReflectionPatcher {

	/** targetClass -> added members for reflection: Field[], Method[], Class[]. */
	private static final Map<Class<?>, Members> members = Rollback.map();
	/** targetClass -> its reflection cache that already contains the added members. */
	private static final Map<Class<?>, Object> exposed = Rollback.map();
	/** targetClass -> the class where new members are really declared: the JVM finds a Field or a Method by its number in their class. */
	private static final Map<String, Class<?>> memberHolders = Rollback.map();
	/** Alternating: a class from {@link #memberHolders} (previous ones too), its targetClass. The last added ones come first. */
	private static final List<Class<?>> holderHistory = Rollback.list();

	private record Members(Field[] fields, Method[] methods, Class<?>[] interfaces) {}

	static void addHolder(Class<?> target, Class<?> holder) {
		memberHolders.put(Type.getInternalName(target), holder);
		holderHistory.addAll(0, Arrays.asList(holder, target));
	}

	static boolean hasHolders() {
		return !memberHolders.isEmpty();
	}

	/** Alternating: a class where new members are declared, its targetClass. */
	static Class<?>[] holders() {
		return holderHistory.toArray(new Class<?>[0]);
	}

	/**
	 * Called by the bridge for members that MethodHandles.Lookup and similar classes of the JDK work with.
	 *
	 * @param request - null for the class where the member is really declared, a kind of an atomic updater,
	 *                or {lookup, isSetter}: isSetter = null for a VarHandle, lookup = null for a check that the member is new
	 * @return null for an ordinary member
	 */
	public static Object unreflectAdded(Object request, Object member) {
		try {
			if (!(member instanceof Field || member instanceof Method)) return null;
			Class<?> declaring = (Class<?>) trusted.findGetter(member.getClass(), "clazz", Class.class).invoke(member);
			if (holderHistory.indexOf(declaring) % 2 != 0) return null;
			if (request == null) return declaring;
			if (request instanceof String kind) return addedUpdater(kind, (Field) member);

			Object lookup = ((Object[]) request)[0], isSetter = ((Object[]) request)[1];
			if (lookup == null) return MethodHandles.constant(boolean.class, true);
			checkAccess((MethodHandles.Lookup) lookup, (Member) member);
			if (member instanceof Method method) return unreflectMethod(method);
			Field field = (Field) member;
			Class<?> owner = field.getDeclaringClass();
			return isSetter == null ? addedVarHandle(field, owner, key(owner, field)) : unreflectField(owner, field, (boolean) isSetter);
		} catch (Throwable e) {
			throw ClassTools.<RuntimeException>sneaky(e);
		}
	}

	private static void checkAccess(MethodHandles.Lookup lookup, Member member) throws IllegalAccessException {
		Class<?> owner = member.getDeclaringClass(), caller = lookup.lookupClass();
		if (caller == owner || caller == handlersOf(Type.getInternalName(owner)) || Modifier.isPublic(member.getModifiers())) return;
		if (!((AccessibleObject) member).isAccessible()) throw new IllegalAccessException("no access to " + member);
	}

	private static MethodHandle unreflectMethod(Method method) throws ReflectiveOperationException {
		MethodType type = MethodType.methodType(method.getReturnType(), method.getParameterTypes());
		if (!Modifier.isStatic(method.getModifiers())) type = type.insertParameterTypes(0, method.getDeclaringClass());
		return findBody(method.getDeclaringClass(), method).asType(type);
	}

	private static MethodHandle unreflectField(Class<?> owner, Field field, boolean isSetter) throws ReflectiveOperationException {
		boolean isStatic = Modifier.isStatic(field.getModifiers());
		MethodType type = isSetter ? MethodType.methodType(void.class, field.getType()) : MethodType.methodType(field.getType());
		if (!isStatic) type = type.insertParameterTypes(0, owner);
		return isSetter ? linkSetter(owner, field, type) : linkGetter(owner, field, type);
	}

	private static MethodHandle linkGetter(Class<?> owner, Field field, MethodType type) throws ReflectiveOperationException {
		int opcode = Modifier.isStatic(field.getModifiers()) ? Opcodes.GETSTATIC : Opcodes.GETFIELD;
		return linkAddedField(type, opcode, owner, key(owner, field));
	}

	private static MethodHandle linkSetter(Class<?> owner, Field field, MethodType type) throws ReflectiveOperationException {
		int opcode = Modifier.isStatic(field.getModifiers()) ? Opcodes.PUTSTATIC : Opcodes.PUTFIELD;
		return linkAddedField(type, opcode, owner, key(owner, field));
	}

	/**
	 * The name of an added field in {@link AddedFields}.
	 *
	 * @param owner - targetClass. Before the JDK is patched, getDeclaringClass returns the generated class instead of it
	 */
	private static String key(Class<?> owner, Field field) {
		return Type.getInternalName(owner) + "." + field.getName();
	}

	/** The static method with the code of a new method, null if its descriptor contains an inaccessible type. */
	private static MethodHandle findBody(Class<?> owner, Method method) throws ReflectiveOperationException {
		Class<?> handlers = handlersOf(Type.getInternalName(owner));
		return findStatic(handlers, method.getName(), Type.getMethodDescriptor(method).substring(1), Modifier.isStatic(method.getModifiers()));
	}

	// REFLECTION

	/** Repeats {@link #expose} for a class with other members than before. */
	static void exposeAgain(Class<?> target) throws Throwable {
		members.remove(target);
		exposed.remove(target);
		trusted.findSetter(Class.class, "reflectionData", SoftReference.class).invoke(target, (SoftReference<?>) null);
		expose(target);
	}

	/** Shows fields that are not final anymore. */
	static void exposeOpenedFields() {
		for (Class<?> target : MixinConfigs.targets()) if (exposed.containsKey(target)) expose(target);
	}

	/** Adds new members to the reflection cache of targetClass, where getDeclaredField, getMethod, getInterfaces and so on take them from. */
	public static void expose(Class<?> target) {
		synchronized (Environment.class) {
			try {
				Class<?> dataClass = Class.forName("java.lang.Class$ReflectionData");
				Object data = (Object) trusted.findVirtual(Class.class, "reflectionData", MethodType.methodType(dataClass)).invoke(target);
				if (exposed.get(target) == data) return; // rebuilding a class clears the cache
				if (!members.containsKey(target)) members.put(target, new Members(newFields(target), newMethods(target), newInterfaces(target)));

				Members added = members.get(target);
				Field[] publicFields = Arrays.stream(added.fields).filter(f -> Modifier.isPublic(f.getModifiers())).toArray(Field[]::new);
				Method[] publicMethods = Arrays.stream(added.methods).filter(m -> Modifier.isPublic(m.getModifiers())).toArray(Method[]::new);
				append(data, "declaredFields", cachedFields(target, false), added.fields);
				append(data, "declaredPublicFields", cachedFields(target, true), publicFields);
				append(data, "declaredMethods", cachedMethods(target, false), added.methods);
				append(data, "declaredPublicMethods", cachedMethods(target, true), publicMethods);
				append(data, "interfaces", target.getInterfaces(), added.interfaces);
				trusted.findSetter(dataClass, "publicFields", Field[].class).invoke(data, (Field[]) null);
				trusted.findSetter(dataClass, "publicMethods", Method[].class).invoke(data, (Method[]) null);
				exposed.put(target, data); // the SoftReference is not cleared while there is a reference to the cache
			} catch (Throwable e) {
				System.out.println("[Injector] New members of " + target.getName() + " are hidden from reflection: " + e);
			}
		}
	}

	/** The cache itself contains the original Field objects, getDeclaredFields returns copies. */
	private static Field[] cachedFields(Class<?> owner, boolean publicOnly) throws Throwable {
		MethodType type = MethodType.methodType(Field[].class, boolean.class);
		return (Field[]) trusted.findVirtual(Class.class, "privateGetDeclaredFields", type).invoke(owner, publicOnly);
	}

	private static Method[] cachedMethods(Class<?> owner, boolean publicOnly) throws Throwable {
		MethodType type = MethodType.methodType(Method[].class, boolean.class);
		return (Method[]) trusted.findVirtual(Class.class, "privateGetDeclaredMethods", type).invoke(owner, publicOnly);
	}

	private static <T> void append(Object data, String name, T[] present, T[] added) throws Throwable {
		T[] all = Arrays.copyOf(present, present.length + added.length);
		System.arraycopy(added, 0, all, present.length, added.length);
		trusted.findSetter(data.getClass(), name, all.getClass()).invoke(data, (Object) all);
	}

	public static Class<?>[] newInterfaces(Class<?> target) throws ClassNotFoundException {
		List<Class<?>> result = new ArrayList<>();
		for (String itf : AddedInterfaces.of(Type.getInternalName(target))) result.add(findClass(itf));
		return result.toArray(new Class<?>[0]);
	}

	private static Field[] newFields(Class<?> target) throws Throwable {
		Class<?> holder = memberHolders.get(Type.getInternalName(target));
		if (holder == null) return new Field[0];
		Field[] fields = cachedFields(holder, false);
		Class<?> accessorClass = Class.forName("jdk.internal.reflect.FieldAccessor");
		for (Field field : fields) {
			Object accessor = Proxy.newProxyInstance(classLoader, new Class<?>[] {accessorClass}, fieldAccessor(target, field));
			trusted.findSetter(Field.class, "fieldAccessor", accessorClass).invoke(field, accessor);
			trusted.findSetter(Field.class, "overrideFieldAccessor", accessorClass).invoke(field, accessor);
		}
		return fields;
	}

	/** Implements jdk.internal.reflect.FieldAccessor: get(Object self), setInt(Object self, int value) and so on. */
	private static InvocationHandler fieldAccessor(Class<?> target, Field field) throws ReflectiveOperationException {
		boolean isStatic = Modifier.isStatic(field.getModifiers());
		MethodType getter = MethodType.methodType(field.getType()), setter = MethodType.methodType(void.class, field.getType());
		MethodHandle get = linkGetter(target, field, isStatic ? getter : getter.insertParameterTypes(0, Object.class));
		MethodHandle set = linkSetter(target, field, isStatic ? setter : setter.insertParameterTypes(0, Object.class));
		return (proxy, method, args) -> {
			if (!isStatic && !target.isInstance(Objects.requireNonNull(args[0]))) {
				throw new IllegalArgumentException("Can't access " + field + " in " + args[0].getClass().getName());
			}
			if (method.getName().startsWith("set")) return isStatic ? set.invokeWithArguments(args[1]) : set.invokeWithArguments(args[0], args[1]);
			Object value = isStatic ? get.invokeWithArguments() : get.invokeWithArguments(args[0]);
			return (Object) MethodHandles.identity(method.getReturnType()).asType(MethodType.genericMethodType(1)).invoke(value); // getLong for int
		};
	}

	private static Method[] newMethods(Class<?> target) throws Throwable {
		Class<?> holder = memberHolders.get(Type.getInternalName(target));
		if (holder == null) return new Method[0];
		Class<?> accessorClass = Class.forName("jdk.internal.reflect.MethodAccessor");
		List<Method> result = new ArrayList<>();
		for (Method method : cachedMethods(holder, false)) {
			MethodHandle body = findBody(target, method);
			if (body == null) continue;
			InvocationHandler handler = methodAccessor(target, body, Modifier.isStatic(method.getModifiers()));
			Object accessor = Proxy.newProxyInstance(classLoader, new Class<?>[] {accessorClass}, handler);
			trusted.findSetter(Method.class, "methodAccessor", accessorClass).invoke(method, accessor);
			result.add(method);
		}
		return result.toArray(new Method[0]);
	}

	/** Implements jdk.internal.reflect.MethodAccessor: invoke(Object self, Object[] arguments). */
	private static InvocationHandler methodAccessor(Class<?> target, MethodHandle body, boolean isStatic) {
		return (proxy, invoke, args) -> {
			if (!isStatic && !target.isInstance(Objects.requireNonNull(args[0]))) {
				throw new IllegalArgumentException("object is not an instance of " + target.getName());
			}
			MethodHandle call = isStatic ? body : body.bindTo(args[0]);
			Object[] values = args[1] == null ? new Object[0] : (Object[]) args[1];
			if (values.length != call.type().parameterCount()) throw new IllegalArgumentException("wrong number of arguments: " + values.length);
			try {
				return call.invokeWithArguments(values);
			} catch (Throwable e) {
				throw new InvocationTargetException(e);
			}
		};
	}
}
