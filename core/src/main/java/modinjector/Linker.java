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
import static modinjector.AccessWideners.hiddenOwner;
import static modinjector.ClassTools.findClass;
import static modinjector.ClassTools.supertypes;
import static modinjector.MixinApplier.handlersOf;
import static modinjector.FinalFields.setter;
import static modinjector.MethodOverrides.linkSuper;
import static modinjector.ModReader.isMixin;
import static modinjector.Environment.classLoader;

public final class Linker {

	private static final Map<String, Map<Object, Object>> proxies = new HashMap<>();
	private static final Map<Object, Object> proxyOwners = new MapMaker().weakKeys().makeMap();
	/** targetClass -> methods called through a wrapper, in the form (Object self, Object[] args)Object. */
	private static final Map<String, Map<Method, MethodHandle>> addedMethods = new ConcurrentHashMap<>();
	private static final Object[] NO_ARGUMENTS = {};

	/** Called when methods of targetClasses have changed. */
	static void forgetAddedMethods() {
		addedMethods.values().forEach(Map::clear);
	}

	/** Bootstrap of a switch that contains an added interface. */
	public static CallSite typeSwitch(MethodHandles.Lookup lookup, String name, MethodType type, Object... labels) throws Throwable {
		MethodType bootstrap = MethodType.methodType(CallSite.class, MethodHandles.Lookup.class, String.class, MethodType.class, Object[].class);
		Class<?> switches = Class.forName("java.lang.runtime.SwitchBootstraps");
		CallSite original = (CallSite) MethodHandles.lookup().findStatic(switches, "typeSwitch", bootstrap).invoke(lookup, name, type, labels);
		MethodType search = MethodType.methodType(int.class, Object[].class, int.class, Object.class, int.class);
		MethodHandle earlier = MethodHandles.lookup().findStatic(Linker.class, "findEarlierLabel", search).bindTo(labels);
		MethodHandle result = MethodHandles.foldArguments(earlier,
				original.dynamicInvoker().asType(MethodType.methodType(int.class, Object.class, int.class)));
		return new ConstantCallSite(result.asType(type));
	}

	public static int findEarlierLabel(Object[] labels, int found, Object value, int start) {
		if (value == null) return found;
		for (int i = start; i < found && i < labels.length; i++) {
			if (!(labels[i] instanceof Class<?> type) || !AddedInterfaces.isWrapped(Type.getInternalName(type))) continue;
			if (findConverted(type, value) != null) return i;
		}
		return found;
	}

	/**
	 * Bootstrap for {@link CodeRedirector#redirect}. All Knot classes are in one module, so privateLookupIn gives full access.
	 *
	 * @param opcode - the replaced instruction (negative - access to an added field)
	 * @param caller - the class that makes the super call
	 */
	public static CallSite link(MethodHandles.Lookup ignored, String indyName, MethodType type,
			int opcode, String owner, String name, String desc, String caller) throws Throwable {
		if (AddedInterfaces.isAccessor(owner) && desc.startsWith("(")) return new ConstantCallSite(linkAccessor(type, opcode, owner, name, desc));

		Class<?> clazz = findClass(owner);
		if (opcode < 0) return new ConstantCallSite(linkAddedField(type, -opcode, clazz, owner + "." + name));

		Class<?> hiddenOwner = hiddenOwner(clazz, name, desc);
		if (hiddenOwner != null) clazz = hiddenOwner;
		MethodHandle handle = switch (opcode) {
			case Opcodes.GETFIELD, Opcodes.GETSTATIC, Opcodes.PUTFIELD, Opcodes.PUTSTATIC -> linkField(opcode, clazz, name, desc);
			case Opcodes.CHECKCAST, Opcodes.INSTANCEOF, Opcodes.ANEWARRAY, Opcodes.LDC -> linkType(opcode, clazz);
			default -> linkMethod(opcode, clazz, name, desc, caller);
		};
		return new ConstantCallSite(convertArguments(handle).asType(type));
	}

	/** Full access to classes of the game and mods, for the JDK only to what is public. */
	private static MethodHandles.Lookup lookupIn(Class<?> clazz) throws IllegalAccessException {
		MethodHandles.Lookup lookup = MethodHandles.lookup();
		return clazz.getClassLoader() == classLoader ? MethodHandles.privateLookupIn(clazz, lookup) : lookup;
	}

	private static MethodHandle linkField(int opcode, Class<?> owner, String name, String desc) throws ReflectiveOperationException {
		MethodHandles.Lookup lookup = lookupIn(owner);
		String fieldDesc = AddedInterfaces.isAccessor(Type.getInternalName(owner)) ? patchedDesc(desc) : desc;
		Class<?> type = MethodType.fromMethodDescriptorString("()" + fieldDesc, classLoader).returnType();
		return switch (opcode) {
			case Opcodes.GETFIELD -> lookup.findGetter(owner, name, type);
			case Opcodes.GETSTATIC -> lookup.findStaticGetter(owner, name, type);
			default -> setter(lookup, owner, name);
		};
	}

	/** @param caller - the class that makes the super call */
	private static MethodHandle linkMethod(int opcode, Class<?> owner, String name, String desc, String caller) throws Throwable {
		MethodType type = MethodType.fromMethodDescriptorString(desc, classLoader);
		MethodHandles.Lookup lookup = lookupIn(opcode == Opcodes.INVOKESPECIAL ? findClass(caller) : owner);
		return switch (opcode) {
			case Opcodes.INVOKESTATIC -> lookup.findStatic(owner, name, type);
			case Opcodes.NEW -> lookup.findConstructor(owner, type);
			case Opcodes.INVOKESPECIAL -> {
				MethodHandle handle = linkSuper(lookup, owner, name, desc, type);
				yield handle == null ? lookup.findSpecial(owner, name, type, lookup.lookupClass()) : handle;
			}
			default -> lookup.findVirtual(owner, name, type);
		};
	}

	private static MethodHandle linkType(int opcode, Class<?> type) throws ReflectiveOperationException {
		return switch (opcode) {
			case Opcodes.CHECKCAST -> convert(type);
			case Opcodes.ANEWARRAY -> MethodHandles.arrayConstructor(type.arrayType());
			case Opcodes.LDC -> MethodHandles.constant(Class.class, type);
			default -> { // INSTANCEOF
				MethodHandle test = isInstance(AddedInterfaces.implementors(Type.getInternalName(type)));
				if (!AddedInterfaces.hasWrapped()) yield test;
				MethodType unwrapType = MethodType.methodType(Object.class, Object.class);
				yield MethodHandles.filterArguments(test, 0, MethodHandles.lookup().findStatic(Linker.class, "unwrap", unwrapType));
			}
		};
	}

	/** Wraps the arguments that are passed as an added interface. */
	private static MethodHandle convertArguments(MethodHandle handle) throws ReflectiveOperationException {
		if (!AddedInterfaces.hasWrapped()) return handle;
		MethodHandle result = handle;
		for (int i = 0; i < handle.type().parameterCount(); i++) {
			Class<?> argument = handle.type().parameterType(i);
			if (!argument.isInterface() || !AddedInterfaces.isWrapped(Type.getInternalName(argument))) continue;
			result = MethodHandles.filterArguments(result, i, convert(argument).asType(MethodType.methodType(argument, Object.class)));
		}
		return result;
	}

	public static MethodHandle convert(Class<?> type) throws ReflectiveOperationException {
		MethodType convertType = MethodType.methodType(Object.class, Class.class, Object.class);
		return MethodHandles.lookup().findStatic(Linker.class, "convert", convertType).bindTo(type);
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
		for (String target : AddedInterfaces.wrappedTargets(Type.getInternalName(type))) {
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

	public static Object invokeAdded(Object self, String target, Map<Method, MethodHandle> methods,
			Object proxy, Method method, Object[] args) throws Throwable {
		MethodHandle handle = methods.get(method);
		if (handle == null) {
			if (method.getName().equals("equals") && method.getDeclaringClass() == Object.class) {
				return self.equals(proxyOwners.getOrDefault(args[0], args[0]));
			}

			String desc = Type.getMethodDescriptor(method);
			handle = findStatic(handlersOf(target), method.getName(), desc.substring(1), false);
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
		for (String id : MixinConfigs.modIds()) {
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
		MethodType testType = MethodType.methodType(boolean.class, Object.class);
		MethodHandle isInstance = MethodHandles.lookup().findVirtual(Class.class, "isInstance", testType);
		MethodHandle yes = MethodHandles.dropArguments(MethodHandles.constant(boolean.class, true), 0, Object.class);
		MethodHandle result = MethodHandles.dropArguments(MethodHandles.constant(boolean.class, false), 0, Object.class);
		for (String name : classes) {
			result = MethodHandles.guardWithTest(isInstance.bindTo(findClass(name)), yes, result);
		}
		return result;
	}

	/** How a descriptor looks in the loaded classes of mods, see {@link CodeRedirector#patchModClass}. */
	public static String patchedDesc(String desc) {
		Map<String, String> types = TypeNames.replacements();
		SimpleRemapper remapper = new SimpleRemapper(types);
		return desc.startsWith("(") ? remapper.mapMethodDesc(desc) : remapper.mapDesc(desc);
	}

	/** The method of targetClass itself. If there is none, only calls with such an object fail, as they do in the JVM. */
	private static MethodHandle findOwn(Class<?> target, String name, MethodType type) throws ReflectiveOperationException {
		try {
			return lookupIn(target).findVirtual(target, name, type);
		} catch (NoSuchMethodException e) {
			String message = target.getName() + " does not implement " + name + type;
			MethodType failType = MethodType.methodType(void.class, String.class);
			MethodHandle fail = MethodHandles.lookup().findStatic(Linker.class, "failAbstract", failType).bindTo(message);
			return MethodHandles.foldArguments(MethodHandles.empty(type.insertParameterTypes(0, target)), fail);
		}
	}

	private static void failAbstract(String message) {
		throw new AbstractMethodError(message);
	}

	public static MethodHandle linkAccessor(MethodType type, int opcode, String owner, String name, String desc) throws ReflectiveOperationException {
		boolean isStatic = opcode == Opcodes.INVOKESTATIC;
		boolean isMixin = ModClasses.isMixin(owner);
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
		for (String target : AddedInterfaces.accessorTargets(owner)) implementors.add(findClass(target));
		List<Class<?>> ordered = new ArrayList<>(implementors); // parents before children: the last one is checked first
		ordered.sort(Comparator.comparingInt(c -> supertypes(c, new HashSet<>()).size()));
		for (Class<?> implementor : ordered) {
			MethodHandle handle = null;
			for (Class<?> c = implementor; c != null && handle == null && (c == implementor || !isStatic); c = c.getSuperclass()) {
				handle = findStatic(handlersOf(Type.getInternalName(c)), name, args, isStatic);
			}
			if (handle == null && !isMixin) handle = findOwn(implementor, name, method);
			if (handle == null) continue;
			handle = handle.asType(type);
			if (result != null && !isStatic) {
				MethodType testType = MethodType.methodType(boolean.class, type.parameterType(0));
				MethodHandle test = isInstance(Collections.singletonList(Type.getInternalName(implementor))).asType(testType);
				handle = MethodHandles.guardWithTest(test, handle, result);
			}
			result = handle;
		}
		if (result == null) throw new NoSuchMethodException(owner + "." + name + desc);
		return result;
	}
}
