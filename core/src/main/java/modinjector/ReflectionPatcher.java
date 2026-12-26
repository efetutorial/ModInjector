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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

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
import static modinjector.State.accessors;
import static modinjector.State.classLoader;
import static modinjector.State.handlers;
import static modinjector.State.mixinsMap;
import static modinjector.State.proxied;
import static modinjector.State.trusted;

public final class ReflectionPatcher {

	/** targetClass -> added members for reflection: Field[], Method[], Class[]. */
	public static final Map<Class<?>, Object[]> members = new ConcurrentHashMap<>();
	public static final Map<Class<?>, Object> exposed = new ConcurrentHashMap<>();
	/** targetClass -> the class where new members are really declared: the JVM finds a Field or a Method by its number in their class. */
	public static final Map<String, Class<?>> memberHolders = new ConcurrentHashMap<>();
	/** Alternating: a class from {@link #memberHolders} (previous ones too), its targetClass. The last added ones come first. */
	public static final List<Class<?>> holderHistory = new CopyOnWriteArrayList<>();

	public static Object unreflectAdded(Object request, Object member) {
		try {
			if (!(member instanceof Field || member instanceof Method)) return null;
			Class<?> declaring = (Class<?>) trusted.findGetter(member.getClass(), "clazz", Class.class).invoke(member);
			if (holderHistory.indexOf(declaring) % 2 != 0) return null;
			if (request == null) return declaring;
			if (request instanceof String) return addedUpdater((String) request, (Field) member);
			MethodHandles.Lookup lookup = (MethodHandles.Lookup) ((Object[]) request)[0];
			if (lookup == null) return MethodHandles.constant(boolean.class, true);

			Class<?> owner = ((Member) member).getDeclaringClass();
			int modifiers = ((Member) member).getModifiers();
			boolean isOwn = lookup.lookupClass() == owner || lookup.lookupClass() == handlers.get(Type.getInternalName(owner));
			if (!isOwn && !Modifier.isPublic(modifiers) && !((AccessibleObject) member).isAccessible()) throw new IllegalAccessException("no access to " + member);
			String name = ((Member) member).getName();
			boolean isStatic = Modifier.isStatic(modifiers);
			if (member instanceof Method) {
				Method method = (Method) member;
				MethodType type = MethodType.methodType(method.getReturnType(), method.getParameterTypes());
				MethodHandle body = findStatic(handlers.get(Type.getInternalName(owner)), name, Type.getMethodDescriptor(method).substring(1), isStatic);
				return body.asType(isStatic ? type : type.insertParameterTypes(0, owner));
			}
			Class<?> value = ((Field) member).getType();
			String key = Type.getInternalName(owner) + "." + name;
			if (((Object[]) request)[1] == null) return addedVarHandle((Field) member, owner, key);
			boolean isSetter = (boolean) ((Object[]) request)[1];
			MethodType type = isSetter ? MethodType.methodType(void.class, value) : MethodType.methodType(value);
			int opcode = isSetter ? isStatic ? Opcodes.PUTSTATIC : Opcodes.PUTFIELD : isStatic ? Opcodes.GETSTATIC : Opcodes.GETFIELD;
			return linkAddedField(isStatic ? type : type.insertParameterTypes(0, owner), opcode, owner, key);
		} catch (Throwable e) {
			throw ClassTools.<RuntimeException>sneaky(e);
		}
	}

	// REFLECTION

	/** Adds new members to the reflection cache of targetClass, where getDeclaredField, getMethod, getInterfaces and so on take them from. */
	public static void expose(Class<?> target) {
		synchronized (State.class) {
			try {
				Class<?> dataClass = Class.forName("java.lang.Class$ReflectionData");
				Object data = (Object) trusted.findVirtual(Class.class, "reflectionData", MethodType.methodType(dataClass)).invoke(target);
				if (exposed.get(target) == data) return; // rebuilding a class clears the cache
				if (!members.containsKey(target)) members.put(target, new Object[] {newFields(target), newMethods(target), newInterfaces(target)});

				MethodHandle getFields = trusted.findVirtual(Class.class, "privateGetDeclaredFields", MethodType.methodType(Field[].class, boolean.class));
				MethodHandle getMethods = trusted.findVirtual(Class.class, "privateGetDeclaredMethods", MethodType.methodType(Method[].class, boolean.class));
				Field[] fields = (Field[]) members.get(target)[0];
				Method[] methods = (Method[]) members.get(target)[1];
				append(data, "declaredFields", (Field[]) getFields.invoke(target, false), fields);
				append(data, "declaredPublicFields", (Field[]) getFields.invoke(target, true), Arrays.stream(fields).filter(f -> Modifier.isPublic(f.getModifiers())).toArray(Field[]::new));
				append(data, "declaredMethods", (Method[]) getMethods.invoke(target, false), methods);
				Method[] publicMethods = Arrays.stream(methods).filter(m -> Modifier.isPublic(m.getModifiers())).toArray(Method[]::new);
				append(data, "declaredPublicMethods", (Method[]) getMethods.invoke(target, true), publicMethods);
				append(data, "interfaces", target.getInterfaces(), (Class<?>[]) members.get(target)[2]);
				trusted.findSetter(dataClass, "publicFields", Field[].class).invoke(data, (Field[]) null);
				trusted.findSetter(dataClass, "publicMethods", Method[].class).invoke(data, (Method[]) null);
				exposed.put(target, data); // the SoftReference is not cleared while there is a reference to the cache
			} catch (Throwable e) {
				System.out.println("[Injector] New members of " + target.getName() + " are hidden from reflection: " + e);
			}
		}
	}

	public static <T> void append(Object data, String name, T[] present, T[] added) throws Throwable {
		T[] all = Arrays.copyOf(present, present.length + added.length);
		System.arraycopy(added, 0, all, present.length, added.length);
		trusted.findSetter(data.getClass(), name, all.getClass()).invoke(data, (Object) all);
	}

	public static Class<?>[] newInterfaces(Class<?> target) throws ClassNotFoundException {
		List<Class<?>> result = new ArrayList<>();
		for (Map<String, List<String>> map : Arrays.asList(accessors, proxied)) {
			for (Map.Entry<String, List<String>> entry : map.entrySet()) {
				if (!mixinsMap.containsKey(entry.getKey()) && entry.getValue().contains(Type.getInternalName(target))) result.add(findClass(entry.getKey()));
			}
		}
		return result.toArray(new Class<?>[0]);
	}

	public static Field[] newFields(Class<?> target) throws Throwable {
		String owner = Type.getInternalName(target);
		if (!memberHolders.containsKey(owner)) return new Field[0];
		// the cache contains only the original Field objects, getDeclaredFields returns copies
		MethodHandle getFields = trusted.findVirtual(Class.class, "privateGetDeclaredFields", MethodType.methodType(Field[].class, boolean.class));
		Field[] fields = (Field[]) getFields.invoke(memberHolders.get(owner), false);
		Class<?> accessorClass = Class.forName("jdk.internal.reflect.FieldAccessor");
		for (Field field : fields) {
			boolean isStatic = Modifier.isStatic(field.getModifiers());
			MethodType getter = isStatic ? MethodType.methodType(field.getType()) : MethodType.methodType(field.getType(), Object.class);
			MethodType setter = (isStatic ? MethodType.methodType(void.class) : MethodType.methodType(void.class, Object.class)).appendParameterTypes(field.getType());
			MethodHandle get = linkAddedField(getter, isStatic ? Opcodes.GETSTATIC : Opcodes.GETFIELD, target, owner + "." + field.getName());
			MethodHandle set = linkAddedField(setter, isStatic ? Opcodes.PUTSTATIC : Opcodes.PUTFIELD, target, owner + "." + field.getName());

			InvocationHandler handler = (proxy, method, args) -> {
				if (!isStatic && !target.isInstance(Objects.requireNonNull(args[0]))) throw new IllegalArgumentException("Can't access " + field + " in " + args[0].getClass().getName());
				if (method.getName().startsWith("set")) return isStatic ? set.invokeWithArguments(args[1]) : set.invokeWithArguments(args[0], args[1]);
				Object value = isStatic ? get.invokeWithArguments() : get.invokeWithArguments(args[0]);
				return (Object) MethodHandles.identity(method.getReturnType()).asType(MethodType.genericMethodType(1)).invoke(value); // getLong for int
			};
			Object accessor = Proxy.newProxyInstance(classLoader, new Class<?>[] {accessorClass}, handler);
			trusted.findSetter(Field.class, "fieldAccessor", accessorClass).invoke(field, accessor);
			trusted.findSetter(Field.class, "overrideFieldAccessor", accessorClass).invoke(field, accessor);
		}
		return fields;
	}

	public static Method[] newMethods(Class<?> target) throws Throwable {
		String owner = Type.getInternalName(target);
		if (!memberHolders.containsKey(owner)) return new Method[0];
		Class<?> accessorClass = Class.forName("jdk.internal.reflect.MethodAccessor");
		MethodHandle getMethods = trusted.findVirtual(Class.class, "privateGetDeclaredMethods", MethodType.methodType(Method[].class, boolean.class));
		Method[] methods = (Method[]) getMethods.invoke(memberHolders.get(owner), false);
		List<Method> result = new ArrayList<>();
		for (Method method : methods) {
			boolean isStatic = Modifier.isStatic(method.getModifiers());
			MethodHandle body = findStatic(handlers.get(owner), method.getName(), Type.getMethodDescriptor(method).substring(1), isStatic);
			if (body == null) continue; // the descriptor contains an inaccessible type

			InvocationHandler handler = (proxy, invoke, args) -> {
				if (!isStatic && !target.isInstance(Objects.requireNonNull(args[0]))) throw new IllegalArgumentException("object is not an instance of " + target.getName());
				MethodHandle call = isStatic ? body : body.bindTo(args[0]);
				Object[] values = args[1] == null ? new Object[0] : (Object[]) args[1];
				if (values.length != call.type().parameterCount()) throw new IllegalArgumentException("wrong number of arguments: " + values.length);
				try {
					return call.invokeWithArguments(values);
				} catch (Throwable e) {
					throw new InvocationTargetException(e);
				}
			};
			trusted.findSetter(Method.class, "methodAccessor", accessorClass).invoke(method, Proxy.newProxyInstance(classLoader, new Class<?>[] {accessorClass}, handler));
			result.add(method);
		}
		return result.toArray(new Method[0]);
	}
}
