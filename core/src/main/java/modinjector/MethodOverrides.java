package modinjector;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import modinjector.CodeRedirector.Target;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

import static modinjector.Assets.call;
import static modinjector.ClassTools.declaredMethods;
import static modinjector.ClassTools.findClass;
import static modinjector.ClassTools.loadClasses;
import static modinjector.ClassTools.readClass;
import static modinjector.ClassTools.supertypes;
import static modinjector.ClassTools.toByteArray;
import static modinjector.CodeRedirector.dynamicCall;
import static modinjector.Linker.findStatic;
import static modinjector.MixinApplier.defineStatics;
import static modinjector.MixinApplier.handlersOf;
import static modinjector.MixinApplier.loadArguments;
import static modinjector.MixinApplier.toStatic;
import static modinjector.Natives.patchVirtual;
import static modinjector.Redefinitions.classBytes;
import static modinjector.Redefinitions.redefineClass;
import static modinjector.Environment.classLoader;

public final class MethodOverrides {

	/** name + desc of JDK methods overridden by mixins -> name. */
	private static final Map<String, String> virtualOverrides = Rollback.map();
	/** owner.name + desc -> the class with the original body of a method that has got a jump to an override. */
	private static final Map<String, Class<?>> originals = Rollback.map();
	/** targetClass.name + desc of inherited methods overridden by mixins. */
	private static final Set<String> overrides = Rollback.set();
	/** Overrides of methods that can't be overridden normally. */
	private static final List<ForcedOverride> forcedOverrides = Rollback.list();
	private static final String OVERRIDE = "$override";

	/** A class of the mod (child) overrides a method of a game class (owner). */
	private static final class ForcedOverride {

		final String owner, name, desc, child;
		boolean isApplied;

		ForcedOverride(String owner, String name, String desc, String child) {
			this.owner = owner;
			this.name = name;
			this.desc = desc;
			this.child = child;
		}
	}

	/** The JVM checks super calls of such methods without knowing about the override. */
	static boolean overridesJdk(String name, String desc) {
		return virtualOverrides.containsKey(name + desc);
	}

	static Set<String> overriddenJdkNames() {
		return new HashSet<>(virtualOverrides.values());
	}

	static boolean hasForced() {
		return !forcedOverrides.isEmpty();
	}

	/** Called before target is rebuilt: its methods lose the jumps. */
	static void forgetOriginals(Class<?> target) {
		String prefix = Type.getInternalName(target) + ".";
		originals.keySet().removeIf(method -> method.startsWith(prefix));
	}

	/** A new method of a loaded class does not get into the vtable, so the jump to it is placed in the method of the parent. */
	public static void overrideInherited(Class<?> target) throws Exception {
		Class<?> handler = handlersOf(Type.getInternalName(target));
		if (handler == null) return;

		String owner = Type.getInternalName(target);
		for (Method m : handler.getMethods()) {
			if (m.getDeclaringClass() != handler || m.getParameterCount() == 0 || !m.getParameterTypes()[0].isAssignableFrom(target)) continue;
			if (findDeclared(target, m) != null) continue; // @Overwrite
			String desc = Type.getMethodDescriptor(m);
			for (Class<?> parent : supertypes(target, new LinkedHashSet<>())) {
				Method inherited = parent == target ? null : findDeclared(parent, m);
				if (inherited == null) continue;

				String original = Type.getMethodDescriptor(inherited);
				overrides.add(owner + "." + m.getName() + original);
				String type = "(L" + Type.getInternalName(parent) + ";" + original.substring(1);
				override(parent, m.getName(), original, owner,
						dynamicCall(type, Opcodes.INVOKESTATIC, Type.getInternalName(handler), m.getName(), desc, owner));
				break;
			}
		}
	}

	public static Method findDeclared(Class<?> parent, Method handler) {
		Class<?>[] args = Arrays.copyOfRange(handler.getParameterTypes(), 1, handler.getParameterCount());
		for (Method m : declaredMethods(parent)) {
			if (m.getName().equals(handler.getName()) && Arrays.equals(m.getParameterTypes(), args) && m.getReturnType() == handler.getReturnType()
					&& !Modifier.isStatic(m.getModifiers()) && !Modifier.isPrivate(m.getModifiers())) return m;
		}
		return null;
	}

	/** Adds to the beginning of parent.name: if (this instanceof child) return call(this, args). */
	public static void override(Class<?> parent, String name, String desc, String child, InvokeDynamicInsnNode call) throws Exception {
		String owner = Type.getInternalName(parent);
		if (parent.getClassLoader() != classLoader) {
			overrideVirtual(parent, name, desc, child, call);
			return;
		}

		ClassNode node = readClass(classBytes(parent));
		for (MethodNode m : node.methods) {
			if (!m.name.equals(name) || !m.desc.equals(desc) || m.instructions.size() == 0) continue;

			String key = owner + "." + name + desc;
			if (!originals.containsKey(key)) originals.put(key, copyOriginal(node, m));

			MethodNode prologue = new MethodNode();
			LabelNode skip = new LabelNode();
			prologue.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
			prologue.instructions.add(dynamicCall("(Ljava/lang/Object;)Z", Opcodes.INSTANCEOF, child, "", "", child));
			prologue.instructions.add(new JumpInsnNode(Opcodes.IFEQ, skip));
			loadArguments(prologue, call.desc);
			prologue.instructions.add(call);
			prologue.instructions.add(new InsnNode(Type.getReturnType(desc).getOpcode(Opcodes.IRETURN)));
			prologue.instructions.add(skip);
			m.instructions.insert(prologue.instructions);

			redefineClass(parent, toByteArray(node, true));
			System.out.println("[Injector] Override " + owner + "." + name + desc + " in " + child);
		}
	}

	/** Loads a class where the method is static, to call it when owner itself has got a jump instead. */
	private static Class<?> copyOriginal(ClassNode owner, MethodNode method) throws Exception {
		ClassNode external = new ClassNode();
		String name = "modinjector/generated/Original_" + System.currentTimeMillis() + "_" + originals.size();
		external.visit(owner.version, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
		external.methods.add(toStatic(owner.name, method));
		Target target = new Target(owner.name, name, Collections.emptySet(), Collections.emptySet());
		return defineStatics(external, target, new HashMap<>());
	}

	/**
	 * JDK methods must not be changed: the whole JVM calls them, and hashCode is also native. Instead, a default method of a
	 * generated interface is placed in the method tables of targetClass and its subclasses, as the JVM does with default methods.
	 */
	public static void overrideVirtual(Class<?> parent, String name, String desc, String child, InvokeDynamicInsnNode call) throws Exception {
		ClassNode node = new ClassNode();
		String holderName = "modinjector/generated/Virtual_" + System.currentTimeMillis() + "_" + overrides.size();
		node.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT, holderName, null, "java/lang/Object", null);
		MethodNode body = new MethodNode(Opcodes.ACC_PUBLIC, name, desc, null, null);
		call.desc = "(Ljava/lang/Object;" + desc.substring(1);
		loadArguments(body, call.desc);
		body.instructions.add(call);
		body.visitInsn(Type.getReturnType(desc).getOpcode(Opcodes.IRETURN));
		node.methods.add(body);
		Class<?>[] holder = new Class<?>[1];
		loadClasses(new byte[][] {toByteArray(node, true)}, clazz -> holder[0] = clazz);
		Class.forName(holder[0].getName(), true, classLoader);

		Method original = null;
		for (Method m : parent.getDeclaredMethods()) if (m.getName().equals(name) && Type.getMethodDescriptor(m).equals(desc)) original = m;
		boolean done = patchVirtual(findClass(child), parent, original, holder[0], holder[0].getDeclaredMethods()[0]);
		if (done) virtualOverrides.put(name + desc, name);
		if (done) redefineClass(parent, classBytes(parent)); // drops the code where the JIT has already inlined the old method
		System.out.println("[Injector] " + (done ? "Override " : "This JVM can't override ") + parent.getName() + "." + name + desc + " in " + child);
	}

	/** A super call that knows about methods the classes do not really have. null - call it the usual way. */
	public static MethodHandle linkSuper(MethodHandles.Lookup lookup, Class<?> owner, String name, String desc, MethodType method) throws Throwable {
		Class<?> caller = lookup.lookupClass();
		if (owner == caller) return null; // private

		for (Class<?> c : owner.isInterface() ? Collections.<Class<?>>singleton(owner) : supertypes(caller.getSuperclass(), new LinkedHashSet<>())) {
			String type = Type.getInternalName(c);
			if (overrides.contains(type + "." + name + desc)) return findStatic(handlersOf(type), name, desc.substring(1), false);
			if (declares(c, name + OVERRIDE, method)) return lookup.findSpecial(c, name + OVERRIDE, method, caller);
			Class<?> copied = originals.get(type + "." + name + desc);
			if (copied != null) return findStatic(copied, name, desc.substring(1), false);
			if (declares(c, name, method)) return null;
		}
		return null;
	}

	public static boolean declares(Class<?> clazz, String name, MethodType type) {
		for (Method m : declaredMethods(clazz)) {
			if (m.getName().equals(name) && m.getReturnType() == type.returnType()
					&& Arrays.equals(m.getParameterTypes(), type.parameterArray())) return true;
		}
		return false;
	}

	/** A method that normally can't be overridden (final, private): it gets another name in mod classes, {@link #override} adds the jump. */
	public static void forceOverrides(String owner, String name, String desc) throws ClassNotFoundException {
		Class<?> ownerClass = findClass(owner);
		for (ClassNode node : ModClasses.all()) {
			ClassNode parent = node;
			while (ModClasses.contains(parent.superName)) parent = ModClasses.get(parent.superName);
			if (!extendsClass(parent.superName, ownerClass)) continue;

			for (MethodNode m : node.methods) {
				if (!m.name.equals(name) || !m.desc.equals(desc)) continue;
				m.name += OVERRIDE;
				if (parent == node) forcedOverrides.add(new ForcedOverride(owner, name, desc, node.name));
			}
		}
	}

	/** Adds jumps to the overrides that do not have them: new ones and those whose owner has just been rebuilt. */
	public static void applyForcedOverrides(Set<Class<?>> changed) throws Exception {
		for (ForcedOverride forced : forcedOverrides) {
			Class<?> owner = findClass(forced.owner);
			if (forced.isApplied && !changed.contains(owner)) continue;
			forced.isApplied = true;
			String child = TypeNames.current(forced.child), type = "(L" + forced.owner + ";" + forced.desc.substring(1);
			override(owner, forced.name, forced.desc, child,
					dynamicCall(type, Opcodes.INVOKEVIRTUAL, child, forced.name + OVERRIDE, forced.desc, child));
		}
	}

	private static boolean extendsClass(String name, Class<?> parent) {
		try {
			return parent.isAssignableFrom(findClass(name));
		} catch (ClassNotFoundException e) {
			return false; // support of a mod that is not installed
		}
	}
}
