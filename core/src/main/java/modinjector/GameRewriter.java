package modinjector;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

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
import static modinjector.CodeRedirector.isConvertible;
import static modinjector.FinalFields.constants;
import static modinjector.FinalFields.openedFields;
import static modinjector.MethodOverrides.virtualOverrides;
import static modinjector.Natives.watchClasses;
import static modinjector.State.modClasses;
import static modinjector.State.proxied;

public final class GameRewriter {

	/** Tags of constant pool entries, JVMS 4.4. ASM has them only in a package-private class. */
	private static final int CONSTANT_CLASS = 7, CONSTANT_METHODREF = 10;
	/** The major version of a class file, the upper half of ClassNode.version is the minor one. */
	private static final int MAJOR_VERSION_MASK = 0xFFFF;

	private static final Map<String, String> CLASS_CHECKS = new HashMap<>();

	/**
	 * Called from native code when a class is loaded or rebuilt if it may contain changed things: added interfaces,
	 * final fields that the mod writes to and super calls of JDK methods. null - nothing to change.
	 */
	public static byte[] rewrite(byte[] bytes) {
		ClassReader reader = new ClassReader(bytes);
		if (reader.getClassName().startsWith("modinjector/")) return null;
		boolean isGuarded = !modClasses.containsKey(reader.getClassName()) && mentionsProxied(bytes);
		if (!isGuarded && !needsRewrite(reader)) return null;
		ClassNode node = new ClassNode();
		reader.accept(node, 0);
		if ((node.version & MAJOR_VERSION_MASK) < Opcodes.V1_7) return null;

		Map<Object, String[]> inlined = new HashMap<>(constants.getOrDefault(node.name.split("\\$")[0], Collections.emptyMap()));
		for (FieldNode f : node.fields) if (inlined.containsKey(f.value) && !inlined.get(f.value)[1].equals(f.name)) inlined.remove(f.value);

		boolean changed = isGuarded;
		for (FieldNode f : node.fields) {
			if (!openedFields.getOrDefault(node.name, Collections.emptySet()).contains(f.name)) continue;
			f.access &= ~Opcodes.ACC_FINAL;
			changed = true;
		}
		for (MethodNode method : node.methods) {
			boolean hasCasts = false;
			if (!proxied.isEmpty()) changed |= redirectTypeChecks(method, bridge, !node.name.startsWith("java/"));
			for (AbstractInsnNode insn : method.instructions.toArray()) {
				AbstractInsnNode replacement = null;
				String type = insn instanceof TypeInsnNode typeInsn ? typeInsn.desc : null;
				Object value = inlined.isEmpty() ? null : constant(insn);
				if ((insn.getOpcode() == Opcodes.INSTANCEOF || insn.getOpcode() == Opcodes.CHECKCAST) && isConvertible(type)) {
					boolean isCast = insn.getOpcode() == Opcodes.CHECKCAST;
					method.instructions.insertBefore(insn, new LdcInsnNode(Type.getObjectType(type)));
					MethodInsnNode call = isCast
							? new MethodInsnNode(Opcodes.INVOKESTATIC, bridge, "bridgeCast", "(Ljava/lang/Object;Ljava/lang/Class;)Ljava/lang/Object;", false)
							: new MethodInsnNode(Opcodes.INVOKESTATIC, bridge, "bridgeIsInstance", "(Ljava/lang/Object;Ljava/lang/Class;)Z", false);
					if (isCast) method.instructions.insertBefore(insn, call); // the check itself stays
					else replacement = call;
					hasCasts = changed = true;
				} else if (insn.getOpcode() == Opcodes.INVOKESPECIAL) {
					MethodInsnNode call = (MethodInsnNode) insn;
					if (call.owner.equals(node.superName) && virtualOverrides.containsKey(call.name + call.desc)) {
						replacement = dynamicCall("(L" + node.name + ";" + call.desc.substring(1), Opcodes.INVOKESPECIAL, call.owner, call.name, call.desc, node.name);
					}
				} else if (value != null && inlined.containsKey(value)) {
					String[] f = inlined.get(value);
					replacement = dynamicCall("()" + (value instanceof Integer ? "I" : f[2]), Opcodes.GETSTATIC, f[0], f[1], f[2], null);
				}
				if (replacement == null) continue;
				method.instructions.set(insn, replacement);
				changed = true;
			}
			if (hasCasts) method.maxStack++;
			if (hasCasts || isGuarded) unwrapObjects(method, bridge);
		}
		if (!changed) return null;
		ClassWriter cw = new ClassWriter(0);
		node.accept(cw);
		return cw.toByteArray();
	}

	/** The same as {@link #rewrite}, but for code of the mod: it is loaded before {@link BridgeInstaller#bridge} appears. */
	public static void guardWrappers(ClassNode node) {
		if (proxied.isEmpty()) return;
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
				method.instructions.set(insn, new MethodInsnNode(Opcodes.INVOKESTATIC, owner, "bridgeStore", "([Ljava/lang/Object;ILjava/lang/Object;)V", false));
			} else if (opcode == Opcodes.IF_ACMPEQ || opcode == Opcodes.IF_ACMPNE) {
				method.instructions.insertBefore(insn, new MethodInsnNode(Opcodes.INVOKESTATIC, owner, "bridgeSame", "(Ljava/lang/Object;Ljava/lang/Object;)Z", false));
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

	public static MethodInsnNode unwrapCall(String owner) {
		return new MethodInsnNode(Opcodes.INVOKESTATIC, owner, "bridgeUnwrap", "(Ljava/lang/Object;)Ljava/lang/Object;", false);
	}

	public static boolean isObject(Type type) {
		return type.getDescriptor().equals("Ljava/lang/Object;");
	}

	static {
		CLASS_CHECKS.put("isInstance(Ljava/lang/Object;)Z", "bridgeClassIsInstance");
		CLASS_CHECKS.put("cast(Ljava/lang/Object;)Ljava/lang/Object;", "bridgeClassCast");
		CLASS_CHECKS.put("isAssignableFrom(Ljava/lang/Class;)Z", "bridgeIsAssignable");
	}

	/** Class.isInstance and similar methods, references to them and switches over types: the JVM itself checks all of these. */
	public static boolean redirectTypeChecks(MethodNode method, String owner, boolean seesInjection) {
		boolean changed = false;
		for (AbstractInsnNode insn : method.instructions.toArray()) {
			if (insn instanceof MethodInsnNode) {
				MethodInsnNode call = (MethodInsnNode) insn;
				if (isReflectiveCall(call.owner, call.name)) {
					convertReflectiveCall(method, call, owner);
					changed = true;
					continue;
				}
				String check = call.owner.equals("java/lang/Class") ? CLASS_CHECKS.get(call.name + call.desc) : null;
				if (check == null) continue;
				method.instructions.set(insn, new MethodInsnNode(Opcodes.INVOKESTATIC, owner, check, "(Ljava/lang/Class;" + call.desc.substring(1), false));
				changed = true;
			} else if (insn instanceof InvokeDynamicInsnNode) {
				InvokeDynamicInsnNode indy = (InvokeDynamicInsnNode) insn;
				Object[] args = indy.bsmArgs.clone();
				boolean hasProxied = false;
				for (int i = 0; i < args.length; i++) {
					hasProxied |= args[i] instanceof Type type && type.getSort() == Type.OBJECT && proxied.containsKey(type.getInternalName());
					Handle handle = args[i] instanceof Handle ? (Handle) args[i] : null;
					String check = handle != null && handle.getOwner().equals("java/lang/Class") ? CLASS_CHECKS.get(handle.getName() + handle.getDesc()) : null;
					if (check == null) continue;
					args[i] = new Handle(Opcodes.H_INVOKESTATIC, owner, check, "(Ljava/lang/Class;" + handle.getDesc().substring(1), false);
					changed = true;
				}
				indy.bsmArgs = args;
				if (!hasProxied || !seesInjection || !indy.bsm.getOwner().equals("java/lang/runtime/SwitchBootstraps") || !indy.bsm.getName().equals("typeSwitch")) continue;
				indy.bsm = new Handle(Opcodes.H_INVOKESTATIC, Type.getInternalName(Linker.class), "typeSwitch", indy.bsm.getDesc(), false);
				changed = true;
			}
		}
		return changed;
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
		list.add(new MethodInsnNode(Opcodes.INVOKESTATIC, owner, "bridgeArguments", "(Ljava/lang/reflect/Method;[Ljava/lang/Object;)[Ljava/lang/Object;", false));
		list.add(new VarInsnNode(Opcodes.ASTORE, args));
		list.add(new VarInsnNode(Opcodes.ALOAD, self));
		list.add(new MethodInsnNode(Opcodes.INVOKESTATIC, owner, "bridgeReceiver", "(Ljava/lang/reflect/Method;Ljava/lang/Object;)Ljava/lang/Object;", false));
		list.add(new VarInsnNode(Opcodes.ALOAD, args));
		method.instructions.insertBefore(call, list);
		method.maxStack++;
	}

	public static boolean mentionsProxied(byte[] bytes) {
		if (proxied.isEmpty()) return false;
		String content = new String(bytes, StandardCharsets.ISO_8859_1);
		for (String itf : proxied.keySet()) if (content.contains("L" + itf + ";")) return true;
		return false;
	}

	/** A quick check of the constant pool that avoids parsing every loaded class. */
	public static boolean needsRewrite(ClassReader reader) {
		if (openedFields.containsKey(reader.getClassName()) || constants.containsKey(reader.getClassName().split("\\$")[0])) return true;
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
			if (virtualOverrides.containsKey(name + desc) && owner.equals(reader.getSuperName())) return true;
			if (proxied.isEmpty()) continue;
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
		Set<String> names = new LinkedHashSet<>(constants.keySet());
		proxied.forEach((itf, owners) -> {
			names.add(itf);
			names.addAll(owners);
		});
		Set<String> mentions = new LinkedHashSet<>(proxied.keySet());
		if (!proxied.isEmpty()) Collections.addAll(mentions, "isInstance", "isAssignableFrom", "typeSwitch", "cast", "java/lang/reflect/Method");
		watchClasses(names.toArray(new String[0]), new HashSet<>(virtualOverrides.values()).toArray(new String[0]), mentions.toArray(new String[0]));
	}
}
