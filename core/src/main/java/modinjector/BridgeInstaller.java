package modinjector;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.ref.Reference;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Consumer;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.SimpleRemapper;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

import static modinjector.ClassTools.findClass;
import static modinjector.ClassTools.readClass;
import static modinjector.Linker.convert;
import static modinjector.Linker.findConverted;
import static modinjector.Linker.unwrap;
import static modinjector.Redefinitions.classBytes;
import static modinjector.Redefinitions.redefineClass;
import static modinjector.ReflectionPatcher.unreflectAdded;
import static modinjector.Environment.trusted;

public final class BridgeInstaller {

	/** A class in java.lang through which the changed code of the JDK and Minecraft gets here, see {@link #createBridge}. */
	private static String bridge;
	/** Whether the JVM already has the patched classes of the JDK. A mod that failed only prepares them. */
	private static boolean isJdkPatched;

	/** Internal name of the bridge, null before the first mod. */
	static String bridge() {
		return bridge;
	}

	public static void defineBridge() throws Throwable {
		String name = "java/lang/RuntimeFabricMod_" + System.currentTimeMillis();
		String injection = Type.getInternalName(Bridge.class);
		ClassNode source = readClass(classBytes(Bridge.class)), node = new ClassNode();
		node.visit(source.version, Opcodes.ACC_PUBLIC, injection, null, "java/lang/Object", null);
		for (FieldNode f : source.fields) if (f.name.startsWith("bridge") && !f.name.equals("bridge")) node.fields.add(f);
		for (MethodNode m : source.methods) if (m.name.startsWith("bridge")) node.methods.add(m);
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		node.accept(new ClassRemapper(cw, new SimpleRemapper(injection, name)));
		trusted.in(Object.class).defineClass(cw.toByteArray());
		bridge = name;
	}

	public static void createBridge() throws Throwable {
		if (bridge == null) defineBridge();
		Class<?> clazz = Class.forName(bridge.replace('/', '.'));

		Set<Class<?>> targets = new LinkedHashSet<>();
		List<Class<?>> interfaces = new ArrayList<>(); // pairs: an interface and a class that has it
		for (List<String> names : AddedInterfaces.wrapped().values()) for (String name : names) targets.add(findClass(name));
		for (Map.Entry<String, List<String>> entry : AddedInterfaces.wrapped().entrySet()) {
			for (String target : entry.getValue()) Collections.addAll(interfaces, findClass(entry.getKey()), findClass(target));
		}
		BiFunction<Object, Class<?>, Object> convert = (object, type) -> {
			if (type == null) return unwrap(object);
			Object result = findConverted(type, object);
			return result == null && type.isInstance(object) ? object : result;
		};
		Bridge.bridgeTargets = targets.toArray(new Class<?>[0]);
		Bridge.bridgeInterfaces = interfaces.toArray(new Class<?>[0]);
		Bridge.bridgeConvert = convert;
		clazz.getField("bridgeTargets").set(null, Bridge.bridgeTargets);
		clazz.getField("bridgeConvert").set(null, convert);
		clazz.getField("bridgeInterfaces").set(null, Bridge.bridgeInterfaces);
		if (!ReflectionPatcher.hasHolders()) return;

		BiFunction<Object, Object, Object> unreflect = ReflectionPatcher::unreflectAdded;
		clazz.getField("bridgeUnreflect").set(null, unreflect);
		clazz.getField("bridgeHolders").set(null, ReflectionPatcher.holders());
		if (isJdkPatched) return;

		Consumer<MethodNode> patchMember = BridgeInstaller::patchConstantPool;
		patchJdk(Field.class, patchMember.andThen(BridgeInstaller::patchDeclaringClass));
		patchJdk(Method.class, patchMember.andThen(BridgeInstaller::patchDeclaringClass));
		patchJdk(Executable.class, patchMember);
		patchJdk(MethodHandles.Lookup.class, BridgeInstaller::patchLookup);
		for (String type : new String[] {"Integer", "Long", "Reference"}) {
			patchJdk(Class.forName("java.util.concurrent.atomic.Atomic" + type + "FieldUpdater"), m -> patchUpdater(m, type));
		}
		patchJdk(Class.forName("sun.misc.Unsafe"), BridgeInstaller::patchUnsafe);
	}

	/** Called when everything that {@link #createBridge} prepared is applied. */
	static void patchesApplied() {
		isJdkPatched = ReflectionPatcher.hasHolders();
	}

	/** Annotations are read from the constant pool of the class that really has the member. */
	private static void patchConstantPool(MethodNode m) {
		for (AbstractInsnNode insn : m.instructions.toArray()) {
			if (!(insn instanceof MethodInsnNode call) || !call.name.equals("getConstantPool")) continue;
			m.instructions.insertBefore(insn, new VarInsnNode(Opcodes.ALOAD, 0));
			m.instructions.insertBefore(insn, bridgeCall("bridgeHolder", "(Ljava/lang/Class;Ljava/lang/Object;)Ljava/lang/Class;"));
		}
	}

	private static void patchDeclaringClass(MethodNode m) {
		if (!m.name.equals("getDeclaringClass") || !m.desc.equals("()Ljava/lang/Class;")) return;
		for (AbstractInsnNode insn : m.instructions.toArray()) {
			if (insn.getOpcode() == Opcodes.ARETURN) {
				m.instructions.insertBefore(insn, bridgeCall("bridgeOwner", "(Ljava/lang/Class;)Ljava/lang/Class;"));
			}
		}
	}

	private static void patchLookup(MethodNode m) {
		InsnList start = new InsnList();
		if (Arrays.asList("unreflect", "unreflectGetter", "unreflectSetter").contains(m.name) && Modifier.isPublic(m.access)) {
			InsnNode isSetter = new InsnNode(m.name.equals("unreflectSetter") ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
			returnAdded(start, "bridgeUnreflect", isSetter, "Ljava/lang/reflect/Member;Z", "java/lang/invoke/MethodHandle");
		} else if (m.name.equals("unreflectVarHandle")) {
			returnAdded(start, "bridgeVarHandle", new InsnNode(Opcodes.NOP), "Ljava/lang/reflect/Member;", "java/lang/invoke/VarHandle");
		} else if (m.name.equals("findVarHandle") || m.name.equals("findStaticVarHandle")) {
			returnAdded(start, "bridgeFindVarHandle", new VarInsnNode(Opcodes.ALOAD, 2),
					"Ljava/lang/Class;Ljava/lang/String;", "java/lang/invoke/VarHandle");
		} else if (m.name.equals("unreflectSpecial")) {
			rejectAdded(start);
		}
		m.instructions.insert(start);
	}

	private static void patchUpdater(MethodNode m, String type) {
		if (!m.name.equals("newUpdater")) return;
		InsnList start = new InsnList();
		start.add(new VarInsnNode(Opcodes.ALOAD, 0));
		start.add(new VarInsnNode(Opcodes.ALOAD, Type.getArgumentTypes(m.desc).length - 1));
		start.add(new LdcInsnNode(type));
		start.add(bridgeCall("bridgeUpdater", "(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/String;)Ljava/lang/Object;"));
		LabelNode skip = new LabelNode();
		start.add(new InsnNode(Opcodes.DUP));
		start.add(new JumpInsnNode(Opcodes.IFNULL, skip));
		start.add(new TypeInsnNode(Opcodes.CHECKCAST, Type.getReturnType(m.desc).getInternalName()));
		start.add(new InsnNode(Opcodes.ARETURN));
		start.add(skip);
		start.add(new FrameNode(Opcodes.F_SAME1, 0, null, 1, new Object[] {"java/lang/Object"}));
		start.add(new InsnNode(Opcodes.POP));
		m.instructions.insert(start);
	}

	private static void patchUnsafe(MethodNode m) {
		boolean needsAddress = Arrays.asList("objectFieldOffset", "staticFieldOffset", "staticFieldBase").contains(m.name);
		if (!needsAddress || !m.desc.startsWith("(Ljava/lang/reflect/Field;)")) return;
		InsnList start = new InsnList();
		rejectAdded(start);
		m.instructions.insert(start);
	}

	private static MethodInsnNode bridgeCall(String name, String desc) {
		return new MethodInsnNode(Opcodes.INVOKESTATIC, bridge, name, desc, false);
	}

	/** result = bridge.method(this, first argument, last); if (result != null) return result; */
	public static void returnAdded(InsnList list, String method, AbstractInsnNode last, String args, String result) {
		LabelNode skip = new LabelNode();
		list.add(new VarInsnNode(Opcodes.ALOAD, 0));
		list.add(new VarInsnNode(Opcodes.ALOAD, 1));
		list.add(last);
		list.add(bridgeCall(method, "(Ljava/lang/invoke/MethodHandles$Lookup;" + args + ")L" + result + ";"));
		list.add(new InsnNode(Opcodes.DUP));
		list.add(new JumpInsnNode(Opcodes.IFNULL, skip));
		list.add(new InsnNode(Opcodes.ARETURN));
		list.add(skip);
		list.add(new FrameNode(Opcodes.F_SAME1, 0, null, 1, new Object[] {result}));
		list.add(new InsnNode(Opcodes.POP));
	}

	public static void rejectAdded(InsnList list) {
		list.add(new VarInsnNode(Opcodes.ALOAD, 1));
		list.add(bridgeCall("bridgeRejectAdded", "(Ljava/lang/reflect/Member;)V"));
	}

	public static void patchJdk(Class<?> clazz, Consumer<MethodNode> patch) {
		ClassNode node = new ClassNode();
		new ClassReader(classBytes(clazz)).accept(node, 0);
		for (MethodNode m : node.methods) {
			patch.accept(m);
			m.maxStack += 3; // returnAdded and newUpdater push three arguments, more than any other patch
		}
		ClassWriter cw = new ClassWriter(0);
		node.accept(cw);
		redefineClass(clazz, cw.toByteArray());
	}
}
