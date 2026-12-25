package modinjector;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Field;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.function.BiFunction;

public final class Bridge {

	// BRIDGE

	/**
	 * The JDK does not see Knot classes, so everything below that starts with "bridge" is copied to a new class in java.lang.
	 * Only classes of java.base can be used here.
	 */
	public static Class<?>[] bridgeTargets = {};
	/** Alternating: an added interface, its targetClass. */
	public static Class<?>[] bridgeInterfaces = {};
	/** Alternating: a class from {@link ReflectionPatcher#memberHolders}, its targetClass. */
	public static Class<?>[] bridgeHolders = {};
	public static BiFunction<Object, Class<?>, Object> bridgeConvert;
	public static BiFunction<Object, Object, Object> bridgeUnreflect;

	public static boolean bridgeIsRelevant(Object object) {
		if (object instanceof Proxy) return true;
		for (Class<?> target : bridgeTargets) if (target.isInstance(object)) return true;
		return false;
	}

	public static boolean bridgeIsInstance(Object object, Class<?> type) {
		return type.isInstance(object) || bridgeIsRelevant(object) && bridgeConvert.apply(object, type) != null;
	}

	public static Object bridgeCast(Object object, Class<?> type) {
		if (object == null || type.isInstance(object) || !bridgeIsRelevant(object)) return object;
		Object result = bridgeConvert.apply(object, type);
		return result == null ? object : result;
	}

	public static boolean bridgeClassIsInstance(Class<?> type, Object object) {
		return bridgeIsInstance(object, type);
	}

	public static Object bridgeClassCast(Class<?> type, Object object) {
		return type.cast(bridgeCast(object, type));
	}

	public static Object bridgeReceiver(Method method, Object object) {
		return object == null ? null : bridgeCast(object, method.getDeclaringClass());
	}

	public static Object[] bridgeArguments(Method method, Object[] args) {
		if (args == null || args.length != method.getParameterCount()) return args;
		Object[] result = args;
		Class<?>[] types = null;
		for (int i = 0; i < args.length; i++) {
			if (!bridgeIsRelevant(args[i])) continue;
			if (types == null) types = method.getParameterTypes();
			Object converted = bridgeCast(args[i], types[i]);
			if (converted == args[i]) continue;
			if (result == args) result = args.clone();
			result[i] = converted;
		}
		return result;
	}

	public static boolean bridgeIsAssignable(Class<?> type, Class<?> from) {
		if (type.isAssignableFrom(from)) return true;
		Class<?>[] added = bridgeInterfaces;
		for (int i = 0; i < added.length; i += 2) if (added[i] == type && added[i + 1].isAssignableFrom(from)) return true;
		return false;
	}

	public static boolean bridgeSame(Object a, Object b) {
		return a == b || (a instanceof Proxy || b instanceof Proxy) && bridgeConvert.apply(a, null) == bridgeConvert.apply(b, null);
	}

	public static Object bridgeUnwrap(Object object) {
		return object instanceof Proxy ? bridgeConvert.apply(object, null) : object;
	}

	public static void bridgeStore(Object[] array, int index, Object value) {
		Object object = bridgeUnwrap(value);
		array[index] = object == value || !array.getClass().getComponentType().isInstance(object) ? value : object;
	}

	/** The reverse of {@link #bridgeOwner}: annotations have to be parsed with the constant pool of the real class. */
	public static Class<?> bridgeHolder(Class<?> declaring, Object member) {
		Class<?>[] holders = bridgeHolders;
		for (int i = 0; i < holders.length; i += 2) {
			if (holders[i + 1] != declaring) continue;
			Object holder = bridgeUnreflect.apply(null, member);
			return holder == null ? declaring : (Class<?>) holder;
		}
		return declaring;
	}

	public static Class<?> bridgeOwner(Class<?> declaring) {
		Class<?>[] holders = bridgeHolders;
		for (int i = 0; i < holders.length; i += 2) if (holders[i] == declaring) return holders[i + 1];
		return declaring;
	}

	/** null - an ordinary member, the JDK can handle it. */
	public static MethodHandle bridgeUnreflect(MethodHandles.Lookup lookup, Member member, boolean isSetter) {
		Class<?> owner = member.getDeclaringClass();
		Class<?>[] holders = bridgeHolders;
		for (int i = 0; i < holders.length; i += 2) {
			if (holders[i + 1] == owner) return (MethodHandle) bridgeUnreflect.apply(new Object[] {lookup, isSetter}, member);
		}
		return null;
	}

	public static VarHandle bridgeVarHandle(MethodHandles.Lookup lookup, Member member) {
		Class<?> owner = member.getDeclaringClass();
		Class<?>[] holders = bridgeHolders;
		for (int i = 0; i < holders.length; i += 2) {
			if (holders[i + 1] == owner) return (VarHandle) bridgeUnreflect.apply(new Object[] {lookup, null}, member);
		}
		return null;
	}

	public static VarHandle bridgeFindVarHandle(MethodHandles.Lookup lookup, Class<?> owner, String name) {
		Field field = bridgeFindField(owner, name);
		return field == null ? null : bridgeVarHandle(lookup, field);
	}

	public static Field bridgeFindField(Class<?> owner, String name) {
		Class<?>[] holders = bridgeHolders;
		for (int i = 0; i < holders.length; i += 2) {
			if (holders[i + 1] != owner) continue;
			for (Field field : owner.getDeclaredFields()) if (field.getName().equals(name)) return field;
		}
		return null;
	}

	/** AtomicIntegerFieldUpdater and similar classes. null - an ordinary field. */
	public static Object bridgeUpdater(Class<?> owner, String name, String kind) {
		Field field = bridgeFindField(owner, name);
		return field == null || bridgeUnreflect(null, field, false) == null ? null : bridgeUnreflect.apply(kind, field);
	}

	/** An added field has no address in the object. Without this check Unsafe would return the address of another field. */
	public static void bridgeRejectAdded(Member member) {
		if (bridgeUnreflect(null, member, false) != null) throw new UnsupportedOperationException("Added by a mixin, use VarHandle: " + member);
	}
}
