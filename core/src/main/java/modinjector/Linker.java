package modinjector;

import java.lang.invoke.CallSite;
import java.lang.invoke.ConstantCallSite;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import com.google.common.collect.MapMaker;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.SimpleRemapper;

import static modinjector.AddedFields.linkAddedField;
import static modinjector.ClassTools.findClass;
import static modinjector.ClassTools.supertypes;
import static modinjector.FinalFields.setter;
import static modinjector.Injector.start;
import static modinjector.MethodOverrides.linkSuper;
import static modinjector.ModReader.isMixin;
import static modinjector.State.accessors;
import static modinjector.State.classLoader;
import static modinjector.State.erased;
import static modinjector.State.handlers;
import static modinjector.State.mixinsMap;
import static modinjector.State.modIds;
import static modinjector.State.proxied;
import static modinjector.State.renamed;

public final class Linker {

	public static final Map<String, Map<Object, Object>> proxies = new HashMap<>();
	public static final Map<Object, Object> proxyOwners = new MapMaker().weakKeys().makeMap();
	/** targetClass -> methods called through a wrapper, in the form (Object self, Object[] args)Object. */
	public static final Map<String, Map<Method, MethodHandle>> addedMethods = new ConcurrentHashMap<>();
	public static final Object[] NO_ARGUMENTS = {};

	/** Bootstrap of a switch that contains an added interface. */
	public static CallSite typeSwitch(MethodHandles.Lookup lookup, String name, MethodType type, Object... labels) throws Throwable {
		MethodType bootstrap = MethodType.methodType(CallSite.class, MethodHandles.Lookup.class, String.class, MethodType.class, Object[].class);
		CallSite original = (CallSite) MethodHandles.lookup().findStatic(Class.forName("java.lang.runtime.SwitchBootstraps"), "typeSwitch", bootstrap).invoke(lookup, name, type, labels);
		MethodType search = MethodType.methodType(int.class, Object[].class, int.class, Object.class, int.class);
		MethodHandle earlier = MethodHandles.lookup().findStatic(Linker.class, "findEarlierLabel", search).bindTo(labels);
		MethodHandle result = MethodHandles.foldArguments(earlier, original.dynamicInvoker().asType(MethodType.methodType(int.class, Object.class, int.class)));
		return new ConstantCallSite(result.asType(type));
	}

	public static int findEarlierLabel(Object[] labels, int found, Object value, int start) {
		if (value == null) return found;
		for (int i = start; i < found && i < labels.length; i++) {
			if (labels[i] instanceof Class<?> type && proxied.containsKey(Type.getInternalName(type)) && findConverted(type, value) != null) return i;
		}
		return found;
	}

	/**
	 * Bootstrap for {@link CodeRedirector#redirect}. All Knot classes are in one module, so privateLookupIn gives full access.
	 *
	 * @param opcode - the replaced instruction (negative - access to an added field)
	 * @param caller - the class that makes the super call
	 */
	public static CallSite link(MethodHandles.Lookup ignored, String indyName, MethodType type, int opcode, String owner, String name, String desc, String caller) throws Throwable {
		if (accessors.containsKey(owner) && desc.startsWith("(")) return new ConstantCallSite(linkAccessor(type, opcode, owner, name, desc));

		Class<?> clazz = findClass(owner);
		if (opcode < 0) return new ConstantCallSite(linkAddedField(type, -opcode, clazz, owner + "." + name));

		Class<?> accessClass = opcode == Opcodes.INVOKESPECIAL ? findClass(caller) : clazz;
		MethodHandles.Lookup lookup = accessClass.getClassLoader() == classLoader ? MethodHandles.privateLookupIn(accessClass, MethodHandles.lookup()) : MethodHandles.lookup();
		MethodType method = desc.startsWith("(") ? MethodType.fromMethodDescriptorString(desc, classLoader) : null;
		Class<?> field = null;
		if (method == null && !desc.isEmpty()) {
			String fieldDesc = accessors.containsKey(owner) ? patchedDesc(desc) : desc;
			field = MethodType.fromMethodDescriptorString("()" + fieldDesc, classLoader).returnType();
		}
		MethodHandle handle;

		switch (opcode) {
			case Opcodes.GETFIELD: handle = lookup.findGetter(clazz, name, field); break;
			case Opcodes.GETSTATIC: handle = lookup.findStaticGetter(clazz, name, field); break;
			case Opcodes.PUTFIELD:
			case Opcodes.PUTSTATIC: handle = setter(lookup, clazz, name); break;
			case Opcodes.INVOKESTATIC: handle = lookup.findStatic(clazz, name, method); break;
			case Opcodes.INVOKESPECIAL:
				handle = linkSuper(lookup, clazz, name, desc, method);
				if (handle == null) handle = lookup.findSpecial(clazz, name, method, lookup.lookupClass());
				break;
			case Opcodes.CHECKCAST: handle = convert(clazz); break;
			case Opcodes.NEW: handle = lookup.findConstructor(clazz, method); break;
			case Opcodes.ANEWARRAY: handle = MethodHandles.arrayConstructor(clazz.arrayType()); break;
			case Opcodes.LDC: handle = MethodHandles.constant(Class.class, clazz); break;
			case Opcodes.INSTANCEOF:
				handle = isInstance(implementors(owner));
				if (proxied.isEmpty()) break;
				MethodHandle unwrap = MethodHandles.lookup().findStatic(Linker.class, "unwrap", MethodType.methodType(Object.class, Object.class));
				handle = MethodHandles.filterArguments(handle, 0, unwrap);
				break;
			default: handle = lookup.findVirtual(clazz, name, method);
		}

		for (int i = 0; i < handle.type().parameterCount() && !proxied.isEmpty(); i++) {
			Class<?> argument = handle.type().parameterType(i);
			if (!argument.isInterface() || !proxied.containsKey(Type.getInternalName(argument))) continue;
			handle = MethodHandles.filterArguments(handle, i, convert(argument).asType(MethodType.methodType(argument, Object.class)));
		}
		return new ConstantCallSite(handle.asType(type));
	}

	/** What counts as an instance of a type: the type itself and the targetClasses it was added to. */
	public static List<String> implementors(String name) {
		List<String> result = new ArrayList<>(accessors.getOrDefault(name, Collections.emptyList()));
		result.addAll(proxied.getOrDefault(name, Collections.emptyList()));
		if (!mixinsMap.containsKey(name)) result.add(name);
		return result;
	}

	public static MethodHandle convert(Class<?> type) throws ReflectiveOperationException {
		return MethodHandles.lookup().findStatic(Linker.class, "convert", MethodType.methodType(Object.class, Class.class, Object.class)).bindTo(type);
	}

	public static Object unwrap(Object object) {
		return object instanceof Proxy ? proxyOwners.getOrDefault(object, object) : object;
	}

	/** A cast that wraps targetClass in an added interface of another mod or library, and unwraps it back. */
	public static Object convert(Class<?> type, Object object) {
		Object result = object == null || type.isInstance(object) ? object : findConverted(type, object);
		return result == null ? type.cast(object) : result;
	}

	public static Object findConverted(Class<?> type, Object object) {
		Object owner = proxyOwners.get(object);
		if (type.isInstance(owner)) return owner;

		Object self = owner == null ? object : owner;
		for (String target : proxied.getOrDefault(Type.getInternalName(type), Collections.emptyList())) {
			try {
				if (!findClass(target).isInstance(self)) continue;
			} catch (ClassNotFoundException e) {
				throw new IllegalStateException(e);
			}
			// the wrapper holds the object, so the wrapper is kept by a weak reference
			Map<Object, Object> cache;
			synchronized (proxies) {
				cache = proxies.computeIfAbsent(Type.getInternalName(type), k -> new MapMaker().weakKeys().weakValues().makeMap());
			}
			return cache.computeIfAbsent(self, k -> {
				Map<Method, MethodHandle> methods = addedMethods.computeIfAbsent(target, t -> new ConcurrentHashMap<>());
				InvocationHandler handler = (proxy, method, args) -> invokeAdded(self, target, methods, proxy, method, args);
				Object proxy = Proxy.newProxyInstance(classLoader, new Class<?>[] {type}, handler);
				proxyOwners.put(proxy, self);
				return proxy;
			});
		}
		return null;
	}

	public static Object invokeAdded(Object self, String target, Map<Method, MethodHandle> methods, Object proxy, Method method, Object[] args) throws Throwable {
		MethodHandle handle = methods.get(method);
		if (handle == null) {
			if (method.getName().equals("equals") && method.getDeclaringClass() == Object.class) return self.equals(proxyOwners.getOrDefault(args[0], args[0]));

			String desc = Type.getMethodDescriptor(method);
			handle = findStatic(handlers.get(target), method.getName(), desc.substring(1), false);
			if (handle == null) {
				try {
					MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(findClass(target), MethodHandles.lookup());
					handle = lookup.findVirtual(findClass(target), method.getName(), MethodType.fromMethodDescriptorString(desc, classLoader));
				} catch (NoSuchMethodException e) {
					if (!method.isDefault()) throw new AbstractMethodError(target + "." + method.getName() + desc);
					return InvocationHandler.invokeDefault(proxy, method, args);
				}
			}
			handle = handle.asFixedArity().asType(handle.type().generic()).asSpreader(Object[].class, method.getParameterCount());
			methods.put(method, handle);
		}
		Object[] arguments = args == null ? NO_ARGUMENTS : args;
		return (Object) handle.invokeExact(self, arguments);
	}

	/** Mixin renames static methods to name$modid_$md$... or modid$name_$md$... */
	public static boolean isRenamed(String actual, String name) {
		int end = actual.indexOf("_$md$");
		if (end < 0) return false;
		String base = actual.substring(0, end);
		if (base.equals(name)) return true;
		for (String id : modIds) {
			String rest = name.startsWith(id) && name.length() > id.length() + 1 ? name.substring(id.length() + 1) : name;
			if (base.equals(id + "$" + rest) || base.equals(rest + "$" + id)) return true;
		}
		return false;
	}

	public static MethodHandle findStatic(Class<?> owner, String name, String args, boolean isStatic) throws IllegalAccessException {
		if (owner == null) return null;
		for (Method m : owner.getMethods()) {
			boolean sameName = m.getName().equals(name) || isStatic && isRenamed(m.getName(), name);
			if (!sameName || m.getDeclaringClass() != owner) continue;
			String desc = Type.getMethodDescriptor(m).substring(1);
			if (!isStatic) desc = desc.substring(Type.getType(m.getParameterTypes()[0]).getDescriptor().length());
			if (desc.equals(args)) return MethodHandles.lookup().unreflect(m);
		}
		return null;
	}

	public static MethodHandle isInstance(List<String> classes) throws ReflectiveOperationException {
		MethodHandle result = MethodHandles.dropArguments(MethodHandles.constant(boolean.class, false), 0, Object.class);
		for (String name : classes) {
			MethodHandle test = MethodHandles.lookup().findVirtual(Class.class, "isInstance", MethodType.methodType(boolean.class, Object.class)).bindTo(findClass(name));
			result = MethodHandles.guardWithTest(test, MethodHandles.dropArguments(MethodHandles.constant(boolean.class, true), 0, Object.class), result);
		}
		return result;
	}

	/** How a descriptor looks in the loaded classes of mods, see {@link CodeRedirector#patchModClass}. */
	public static String patchedDesc(String desc) {
		Map<String, String> types = new HashMap<>(erased);
		types.putAll(renamed);
		SimpleRemapper remapper = new SimpleRemapper(types);
		return desc.startsWith("(") ? remapper.mapMethodDesc(desc) : remapper.mapDesc(desc);
	}

	public static MethodHandle linkAccessor(MethodType type, int opcode, String owner, String name, String desc) throws ReflectiveOperationException {
		boolean isStatic = opcode == Opcodes.INVOKESTATIC;
		boolean isMixin = mixinsMap.containsKey(owner);
		MethodType method = MethodType.fromMethodDescriptorString(desc, classLoader);
		String args = (isStatic ? type : type.dropParameterTypes(0, 1)).toMethodDescriptorString().substring(1);
		MethodHandle result = null;

		if (!isMixin) {
			Class<?> itf = findClass(owner);
			MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(itf, MethodHandles.lookup());
			MethodType patched = MethodType.fromMethodDescriptorString(patchedDesc(desc), classLoader);
			result = (isStatic ? lookup.findStatic(itf, name, patched) : lookup.findVirtual(itf, name, patched)).asType(type);
			if (isStatic) return result;
		}

		Set<Class<?>> implementors = new LinkedHashSet<>();
		for (String target : accessors.get(owner)) implementors.add(findClass(target));
		List<Class<?>> ordered = new ArrayList<>(implementors); // parents before children: the last one is checked first
		ordered.sort(Comparator.comparingInt(c -> supertypes(c, new HashSet<>()).size()));
		for (Class<?> implementor : ordered) {
			String target = Type.getInternalName(implementor);
			MethodHandle handle = null;
			for (Class<?> c = implementor; c != null && handle == null && (c == implementor || !isStatic); c = c.getSuperclass()) {
				handle = findStatic(handlers.get(Type.getInternalName(c)), name, args, isStatic);
			}
			if (handle == null && !isMixin) handle = MethodHandles.privateLookupIn(findClass(target), MethodHandles.lookup()).findVirtual(findClass(target), name, method);
			if (handle == null) continue;
			result = result == null || isStatic ? handle.asType(type) : MethodHandles.guardWithTest(
					isInstance(Collections.singletonList(target)).asType(MethodType.methodType(boolean.class, type.parameterType(0))), handle.asType(type), result);
		}
		if (result == null) throw new NoSuchMethodException(owner + "." + name + desc);
		return result;
	}
}
