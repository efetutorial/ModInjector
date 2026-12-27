package modinjector;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import modinjector.FinalFields.Constant;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

import static modinjector.Assets.call;
import static modinjector.BridgeInstaller.bridge;
import static modinjector.CodeRedirector.dynamicCall;
import static modinjector.AddedInterfaces.isConvertible;
import static modinjector.ClassTools.supportsDynamicCalls;
import static modinjector.FinalFields.constantOwners;
import static modinjector.FinalFields.constantsFor;
import static modinjector.FinalFields.openedFields;
import static modinjector.MethodOverrides.overriddenJdkNames;
import static modinjector.MethodOverrides.overridesJdk;
import static modinjector.Natives.watchClasses;

public final class GameRewriter {

	/** Tags of constant pool entries, JVMS 4.4. ASM has them only in a package-private class. */
	private static final int CONSTANT_CLASS = 7, CONSTANT_METHODREF = 10;

	/** Methods of Class -> methods of the bridge that know about added interfaces. */
	private static final Map<String, String> CLASS_CHECKS = Map.of(
			"isInstance(Ljava/lang/Object;)Z", "bridgeClassIsInstance",
			"cast(Ljava/lang/Object;)Ljava/lang/Object;", "bridgeClassCast",
			"isAssignableFrom(Ljava/lang/Class;)Z", "bridgeIsAssignable"
	);

	/**
	 * Called from native code when a class is loaded or rebuilt if it may contain changed things: added interfaces,
	 * final fields that the mod writes to and super calls of JDK methods. null - nothing to change.
	 */
	public static byte[] rewrite(byte[] bytes) {
		ClassReader reader = new ClassReader(bytes);
		if (reader.getClassName().startsWith("modinjector/")) return null;
		boolean isGuarded = !ModClasses.contains(reader.getClassName()) && mentionsProxied(bytes);
		if (!isGuarded && !needsRewrite(reader)) return null;
		ClassNode node = new ClassNode();
		reader.accept(node, 0);
		if (!supportsDynamicCalls(node)) return null;

		Map<Object, Constant> inlined = new HashMap<>(constantsFor(node.name));
		for (FieldNode f : node.fields) { // the value may belong to another constant of this class
			if (inlined.containsKey(f.value) && !inlined.get(f.value).name().equals(f.name)) inlined.remove(f.value);
		}

		boolean seesInjection = ClassLoader.getPlatformClassLoader().getResource(node.name + ".class") == null; // classes of the JDK don't
		boolean isChanged = isGuarded | removeFinal(node);
		for (MethodNode method : node.methods) {
			if (AddedInterfaces.hasWrapped()) isChanged |= redirectTypeChecks(method, bridge(), seesInjection);
			boolean hasCasts = convertCasts(method);
			isChanged |= hasCasts | (seesInjection && redirectAccesses(node, method, inlined));
			if (hasCasts || isGuarded) unwrapObjects(method, bridge());
		}
		if (!isChanged) return null;
		ClassWriter cw = new ClassWriter(0);
		node.accept(cw);
		return cw.toByteArray();
	}

	/** The JVM already treats these fields as not final, a new version of the class has to agree with it. */
	private static boolean removeFinal(ClassNode node) {
		boolean isChanged = false;
		for (FieldNode f : node.fields) {
			if (!openedFields(node.name).contains(f.name)) continue;
			f.access &= ~Opcodes.ACC_FINAL;
			isChanged = true;
		}
		return isChanged;
	}

	/** Makes casts and instanceof work with wrappers. */
	private static boolean convertCasts(MethodNode method) {
		boolean isChanged = false;
		for (AbstractInsnNode insn : method.instructions.toArray()) {
			boolean isCast = insn.getOpcode() == Opcodes.CHECKCAST;
			if (!isCast && insn.getOpcode() != Opcodes.INSTANCEOF || !isConvertible(((TypeInsnNode) insn).desc)) continue;
			method.instructions.insertBefore(insn, new LdcInsnNode(Type.getObjectType(((TypeInsnNode) insn).desc)));
			String name = isCast ? "bridgeCast" : "bridgeIsInstance", result = isCast ? "Ljava/lang/Object;" : "Z";
			MethodInsnNode call = bridgeCall(bridge(), name, "(Ljava/lang/Object;Ljava/lang/Class;)" + result);
			if (isCast) method.instructions.insertBefore(insn, call); // the check itself stays
			else method.instructions.set(insn, call);
			isChanged = true;
		}
		if (isChanged) method.maxStack++; // for the class
		return isChanged;
	}

	/** Redirects super calls of overridden JDK methods and reads the constants that javac has inlined. */
	private static boolean redirectAccesses(ClassNode node, MethodNode method, Map<Object, Constant> inlined) {
		boolean isChanged = false;
		for (AbstractInsnNode insn : method.instructions.toArray()) {
			Object value = inlined.isEmpty() ? null : constant(insn);
			AbstractInsnNode replacement;
			if (insn.getOpcode() == Opcodes.INVOKESPECIAL) {
				MethodInsnNode call = (MethodInsnNode) insn;
				if (!call.owner.equals(node.superName) || !overridesJdk(call.name, call.desc)) continue;
				String type = "(L" + node.name + ";" + call.desc.substring(1);
				replacement = dynamicCall(type, Opcodes.INVOKESPECIAL, call.owner, call.name, call.desc, node.name);
			} else if (value != null && inlined.containsKey(value)) {
				Constant field = inlined.get(value);
				String type = "()" + (value instanceof Integer ? "I" : field.desc());
				replacement = dynamicCall(type, Opcodes.GETSTATIC, field.owner(), field.name(), field.desc(), null);
			} else {
				continue;
			}
			method.instructions.set(insn, replacement);
			isChanged = true;
		}
		return isChanged;
	}

	/** The same as {@link #rewrite}, but for code of the mod: it is loaded before {@link BridgeInstaller#bridge} appears. */
	public static void guardWrappers(ClassNode node) {
		if (!AddedInterfaces.hasWrapped()) return;
		for (MethodNode method : node.methods) {
			redirectTypeChecks(method, Type.getInternalName(Bridge.class), true);
			unwrapObjects(method, Type.getInternalName(Bridge.class));
		}
	}

	/** A wrapper and its object are equal, but a wrapper must not be stored or passed as Object. */
	public static void unwrapObjects(MethodNode method, String owner) {
		int firstLocal = method.maxLocals;
		for (AbstractInsnNode insn : method.instructions.toArray()) {
			int opcode = insn.getOpcode();
			if (opcode == Opcodes.AASTORE) {
				method.instructions.set(insn, bridgeCall(owner, "bridgeStore", "([Ljava/lang/Object;ILjava/lang/Object;)V"));
			} else if (opcode == Opcodes.IF_ACMPEQ || opcode == Opcodes.IF_ACMPNE) {
				method.instructions.insertBefore(insn, bridgeCall(owner, "bridgeSame", "(Ljava/lang/Object;Ljava/lang/Object;)Z"));
				((JumpInsnNode) insn).setOpcode(opcode == Opcodes.IF_ACMPEQ ? Opcodes.IFNE : Opcodes.IFEQ);
			} else if (opcode == Opcodes.ARETURN && method.desc.endsWith(")Ljava/lang/Object;")
					|| (opcode == Opcodes.PUTFIELD || opcode == Opcodes.PUTSTATIC) && isObject(Type.getType(((FieldInsnNode) insn).desc))) {
				method.instructions.insertBefore(insn, unwrapCall(owner));
			} else if (insn instanceof MethodInsnNode call && !call.name.startsWith("bridge") && !isReflectiveCall(call.owner, call.name)) {
				method.maxLocals = Math.max(method.maxLocals, unwrapArguments(method, insn, Type.getArgumentTypes(call.desc), firstLocal, owner));
			}
		}
	}

	public static int unwrapArguments(MethodNode method, AbstractInsnNode call, Type[] args, int firstLocal, String owner) {
		int first = 0;
		while (first < args.length && !isObject(args[first])) first++;
		if (first == args.length) return 0;

		InsnList list = new InsnList();
		int local = firstLocal;
		for (int i = args.length - 1; i > first; i--) {
			list.add(new VarInsnNode(args[i].getOpcode(Opcodes.ISTORE), local));
			local += args[i].getSize();
		}
		int end = local;
		list.add(unwrapCall(owner));
		for (int i = first + 1; i < args.length; i++) {
			local -= args[i].getSize();
			list.add(new VarInsnNode(args[i].getOpcode(Opcodes.ILOAD), local));
			if (isObject(args[i])) list.add(unwrapCall(owner));
		}
		method.instructions.insertBefore(call, list);
		return end;
	}

	/** @param owner - the bridge, or {@link Bridge} itself for code of mods */
	private static MethodInsnNode bridgeCall(String owner, String name, String desc) {
		return new MethodInsnNode(Opcodes.INVOKESTATIC, owner, name, desc, false);
	}

	private static MethodInsnNode unwrapCall(String owner) {
		return bridgeCall(owner, "bridgeUnwrap", "(Ljava/lang/Object;)Ljava/lang/Object;");
	}

	public static boolean isObject(Type type) {
		return type.getDescriptor().equals("Ljava/lang/Object;");
	}

	/** Class.isInstance and similar methods, references to them and switches over types: the JVM itself checks all of these. */
	public static boolean redirectTypeChecks(MethodNode method, String owner, boolean seesInjection) {
		boolean isChanged = false;
		for (AbstractInsnNode insn : method.instructions.toArray()) {
			if (insn instanceof MethodInsnNode call) isChanged |= redirectTypeCheck(method, call, owner);
			else if (insn instanceof InvokeDynamicInsnNode indy) isChanged |= redirectTypeChecks(indy, owner, seesInjection);
		}
		return isChanged;
	}

	private static boolean redirectTypeCheck(MethodNode method, MethodInsnNode call, String owner) {
		if (isReflectiveCall(call.owner, call.name)) {
			convertReflectiveCall(method, call, owner);
			return true;
		}
		String check = classCheck(call.owner, call.name, call.desc);
		if (check == null) return false;
		method.instructions.set(call, bridgeCall(owner, check, "(Ljava/lang/Class;" + call.desc.substring(1)));
		return true;
	}

	/** @param seesInjection - whether the class can call {@link Linker} */
	private static boolean redirectTypeChecks(InvokeDynamicInsnNode indy, String owner, boolean seesInjection) {
		boolean isChanged = false, mentionsWrapped = false;
		Object[] args = indy.bsmArgs = indy.bsmArgs.clone(); // the array is shared with copies of the method
		for (int i = 0; i < args.length; i++) {
			if (args[i] instanceof Type type && type.getSort() == Type.OBJECT) mentionsWrapped |= AddedInterfaces.isWrapped(type.getInternalName());
			if (!(args[i] instanceof Handle handle)) continue;
			String check = classCheck(handle.getOwner(), handle.getName(), handle.getDesc());
			if (check == null) continue;
			args[i] = new Handle(Opcodes.H_INVOKESTATIC, owner, check, "(Ljava/lang/Class;" + handle.getDesc().substring(1), false);
			isChanged = true;
		}
		boolean isSwitch = indy.bsm.getOwner().equals("java/lang/runtime/SwitchBootstraps") && indy.bsm.getName().equals("typeSwitch");
		if (!isSwitch || !mentionsWrapped || !seesInjection) return isChanged;
		indy.bsm = new Handle(Opcodes.H_INVOKESTATIC, Type.getInternalName(Linker.class), "typeSwitch", indy.bsm.getDesc(), false);
		return true;
	}

	/** Name of the method in the bridge that replaces a method of Class, null - no need to replace it. */
	private static String classCheck(String owner, String name, String desc) {
		return owner.equals("java/lang/Class") ? CLASS_CHECKS.get(name + desc) : null;
	}

	public static boolean isReflectiveCall(String owner, String name) {
		return owner.equals("java/lang/reflect/Method") && name.equals("invoke");
	}

	/** The call itself stays in place, because Method.invoke checks access of the calling class. */
	public static void convertReflectiveCall(MethodNode method, AbstractInsnNode call, String owner) {
		int args = method.maxLocals, self = args + 1;
		method.maxLocals += 2;
		InsnList list = new InsnList();
		list.add(new VarInsnNode(Opcodes.ASTORE, args));
		list.add(new VarInsnNode(Opcodes.ASTORE, self));
		list.add(new InsnNode(Opcodes.DUP));
		list.add(new InsnNode(Opcodes.DUP));
		list.add(new VarInsnNode(Opcodes.ALOAD, args));
		list.add(bridgeCall(owner, "bridgeArguments", "(Ljava/lang/reflect/Method;[Ljava/lang/Object;)[Ljava/lang/Object;"));
		list.add(new VarInsnNode(Opcodes.ASTORE, args));
		list.add(new VarInsnNode(Opcodes.ALOAD, self));
		list.add(bridgeCall(owner, "bridgeReceiver", "(Ljava/lang/reflect/Method;Ljava/lang/Object;)Ljava/lang/Object;"));
		list.add(new VarInsnNode(Opcodes.ALOAD, args));
		method.instructions.insertBefore(call, list);
		method.maxStack++;
	}

	public static boolean mentionsProxied(byte[] bytes) {
		if (!AddedInterfaces.hasWrapped()) return false;
		String content = new String(bytes, StandardCharsets.ISO_8859_1);
		for (String itf : AddedInterfaces.wrapped().keySet()) if (content.contains("L" + itf + ";")) return true;
		return false;
	}

	/** A quick check of the constant pool that avoids parsing every loaded class. */
	public static boolean needsRewrite(ClassReader reader) {
		if (!openedFields(reader.getClassName()).isEmpty() || !constantsFor(reader.getClassName()).isEmpty()) return true;
		char[] buffer = new char[reader.getMaxStringLength()];
		for (int i = 1; i < reader.getItemCount(); i++) {
			int item = reader.getItem(i);
			if (item == 0) continue;
			int tag = reader.readByte(item - 1);
			if (tag == CONSTANT_CLASS && isConvertible(reader.readUTF8(item, buffer))) return true;
			if (tag != CONSTANT_METHODREF) continue;
			int nameAndType = reader.getItem(reader.readUnsignedShort(item + 2));
			String name = reader.readUTF8(nameAndType, buffer), desc = reader.readUTF8(nameAndType + 2, buffer);
			String owner = reader.readClass(item, buffer);
			if (overridesJdk(name, desc) && owner.equals(reader.getSuperName())) return true;
			if (!AddedInterfaces.hasWrapped()) continue;
			if (isReflectiveCall(owner, name)) return true;
			if (owner.equals("java/lang/Class") && CLASS_CHECKS.containsKey(name + desc)) return true;
			if (owner.equals("java/lang/runtime/SwitchBootstraps") && name.equals("typeSwitch")) return true;
		}
		return false;
	}

	public static Object constant(AbstractInsnNode insn) {
		if (insn instanceof LdcInsnNode ldc) return ldc.cst;
		boolean isNumber = insn.getOpcode() == Opcodes.BIPUSH || insn.getOpcode() == Opcodes.SIPUSH;
		return isNumber && insn instanceof IntInsnNode number ? number.operand : null;
	}

	/** Classes that have to go through {@link #rewrite}. */
	public static void watchChangedClasses() {
		Set<String> names = new LinkedHashSet<>(constantOwners());
		AddedInterfaces.wrapped().forEach((itf, owners) -> {
			names.add(itf);
			names.addAll(owners);
		});
		Set<String> mentions = new LinkedHashSet<>(AddedInterfaces.wrapped().keySet());
		if (AddedInterfaces.hasWrapped()) {
			Collections.addAll(mentions, "isInstance", "isAssignableFrom", "typeSwitch", "cast", "java/lang/reflect/Method");
		}
		watchClasses(names.toArray(new String[0]), overriddenJdkNames().toArray(new String[0]), mentions.toArray(new String[0]));
	}
}
