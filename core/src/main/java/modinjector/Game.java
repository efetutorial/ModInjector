package modinjector;

import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.LinkedHashSet;

import net.fabricmc.api.EnvType;
import net.fabricmc.loader.impl.FabricLoaderImpl;

import static modinjector.ClassTools.findClass;
import static modinjector.ClassTools.supertypes;

/** Access to the game by name: the injector is compiled without Minecraft. */
public final class Game {

	public static Object client() throws ReflectiveOperationException {
		if (FabricLoaderImpl.INSTANCE.getEnvironmentType() != EnvType.CLIENT) return null;
		return invoke(findClass("net/minecraft/client/Minecraft"), "getInstance");
	}

	/** The running server, or null: also while it is still starting. */
	public static Object server() throws ReflectiveOperationException {
		Object client = client(), server = client == null ? FabricLoaderImpl.INSTANCE.getGameInstance() : invoke(client, "getSingleplayerServer");
		return server != null && (boolean) invoke(server, "isReady") ? server : null;
	}

	public static Field field(Class<?> owner, String name) throws NoSuchFieldException {
		for (Class<?> c = owner; c != null; c = c.getSuperclass()) {
			for (Field field : c.getDeclaredFields()) {
				if (!field.getName().equals(name)) continue;
				field.setAccessible(true);
				return field;
			}
		}
		throw new NoSuchFieldException(owner.getName() + "." + name);
	}

	/** @param self - an object, or a class for a static field */
	public static Object get(Object self, String name) throws ReflectiveOperationException {
		return self instanceof Class ? field((Class<?>) self, name).get(null) : field(self.getClass(), name).get(self);
	}

	/** @param self - an object, or a class for a static method */
	public static Object invoke(Object self, String name, Object... arguments) throws ReflectiveOperationException {
		boolean isStatic = self instanceof Class;
		for (Class<?> c : supertypes(isStatic ? (Class<?>) self : self.getClass(), new LinkedHashSet<>())) {
			for (Method method : c.getDeclaredMethods()) {
				if (!method.getName().equals(name) || method.isBridge()) continue;
				if (Modifier.isStatic(method.getModifiers()) != isStatic || !accepts(method.getParameterTypes(), arguments)) continue;
				method.setAccessible(true);
				try {
					return method.invoke(isStatic ? null : self, arguments);
				} catch (InvocationTargetException e) {
					throw ClassTools.<RuntimeException>sneaky(e.getCause());
				}
			}
		}
		throw new NoSuchMethodException((isStatic ? self : self.getClass()) + "." + name);
	}

	public static Object create(Class<?> clazz, Object... arguments) throws ReflectiveOperationException {
		for (Constructor<?> constructor : clazz.getDeclaredConstructors()) {
			if (!accepts(constructor.getParameterTypes(), arguments)) continue;
			constructor.setAccessible(true);
			return constructor.newInstance(arguments);
		}
		throw new NoSuchMethodException(clazz.getName() + ".<init>");
	}

	private static boolean accepts(Class<?>[] parameters, Object[] arguments) {
		if (parameters.length != arguments.length) return false;
		for (int i = 0; i < parameters.length; i++) {
			Class<?> type = parameters[i].isPrimitive() ? Array.get(Array.newInstance(parameters[i], 1), 0).getClass() : parameters[i];
			if (arguments[i] == null ? parameters[i].isPrimitive() : !type.isInstance(arguments[i])) return false;
		}
		return true;
	}
}
