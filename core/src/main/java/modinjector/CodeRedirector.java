package modinjector;

import java.lang.invoke.CallSite;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.SimpleRemapper;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;

import static modinjector.AccessWideners.widened;
import static modinjector.ClassTools.readClass;
import static modinjector.ClassTools.supportsDynamicCalls;
import static modinjector.ClassTools.toByteArray;
import static modinjector.FinalFields.written;
import static modinjector.GameRewriter.guardWrappers;
import static modinjector.MethodOverrides.forcedOverrides;
import static modinjector.MixinApplier.loadArguments;
import static modinjector.State.accessors;
import static modinjector.State.erased;
import static modinjector.State.modClasses;
import static modinjector.State.proxied;
import static modinjector.State.renamed;

public final class CodeRedirector {

	/** Descriptor of {@link Linker#link}. */
	private static final String LINK_DESC = MethodType.methodType(
			CallSite.class, MethodHandles.Lookup.class, String.class, MethodType.class, // passed by the JVM
			int.class, String.class, String.class, String.class, String.class // opcode, owner, name, desc, caller
	).toMethodDescriptorString();

	public static byte[] patchModClass(ClassNode source) {
		ClassNode node = modClasses.get(source.name);
		Map<String, String> types = new HashMap<>(erased);
		types.putAll(renamed);
		if (!renamed.containsKey(node.superName)) types.remove(node.superName); // the subclass is in the same package
		redirect(node, null, null, Collections.emptySet(), Collections.emptySet(), Collections.emptySet(), types);
		guardWrappers(node);
		if (!supportsDynamicCalls(node) && hasDynamicCalls(node)) node = upgrade(node);
		node.innerClasses.removeIf(inner -> types.containsKey(inner.name));

		if (isHidden(node.name, types)) { // the interface stays itself, but objects of this type are Object in its code too
			node = hideSelf(node);
			types.put(node.name, source.name);
		}
		ClassNode result = new ClassNode();
		node.accept(new ClassRemapper(result, new SimpleRemapper(types)));
		result.interfaces = node.interfaces;
		Set<String> signatures = new HashSet<>(); // Object replaces the hidden type, so a method may match its own bridge
		for (MethodNode m : result.methods) if ((m.access & Opcodes.ACC_BRIDGE) == 0) signatures.add(m.name + m.desc);
		result.methods.removeIf(m -> (m.access & Opcodes.ACC_BRIDGE) != 0 && !signatures.add(m.name + m.desc));
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		result.accept(cw);
		return cw.toByteArray();
	}

	private static boolean hasDynamicCalls(ClassNode node) {
		for (MethodNode method : node.methods) {
			for (AbstractInsnNode insn : method.instructions) if (insn instanceof InvokeDynamicInsnNode) return true;
		}
		return false;
	}

	/**
	 * Turns a class of Java 6 or older into a class of Java 7, the first version with invokedynamic.
	 * That version also requires stack frames, which old compilers did not write.
	 */
	private static ClassNode upgrade(ClassNode node) {
		node.version = Opcodes.V1_7;
		return hasFrames(node) ? node : readClass(toByteArray(node, true));
	}

	/** Compilers write frames either for the whole class or not at all. */
	private static boolean hasFrames(ClassNode node) {
		for (MethodNode method : node.methods) {
			for (AbstractInsnNode insn : method.instructions) if (insn instanceof FrameNode) return true;
		}
		return false;
	}

	/** A copy where the name of the interface is replaced with a temporary one wherever it means the class and not the type of an object. */
	public static ClassNode hideSelf(ClassNode source) {
		ClassNode node = new ClassNode();
		source.accept(node);
		String self = source.name;
		node.name = self + "$self";
		for (MethodNode method : node.methods) {
			for (AbstractInsnNode insn : method.instructions.toArray()) {
				if (insn instanceof MethodInsnNode call && call.owner.equals(self)) {
					call.owner = node.name;
				} else if (insn instanceof FieldInsnNode field && field.owner.equals(self)) {
					field.owner = node.name;
				} else if (insn instanceof InvokeDynamicInsnNode indy) {
					Object[] args = indy.bsmArgs = indy.bsmArgs.clone();
					for (int i = 0; i < args.length; i++) {
						if (!(args[i] instanceof Handle handle) || !handle.getOwner().equals(self)) continue;
						args[i] = new Handle(handle.getTag(), node.name, handle.getName(), handle.getDesc(), handle.isInterface());
					}
				}
			}
		}
		return node;
	}

	/**
	 * Replaces accesses that the JVM would reject with an invokedynamic to {@link Linker#link}.
	 *
	 * @param target    - targetClass of the mixin (null for ordinary classes of the mod)
	 * @param moved     - methods of target moved to handlersName
	 * @param added     - fields that target does not really have
	 * @param hierarchy - classes whose members have to be called through link
	 * @param types     - inaccessible types
	 */
	public static void redirect(ClassNode node, String target, String handlersName, Set<String> moved, Set<String> added, Set<String> hierarchy, Map<String, String> types) {
		boolean ownCode = target == null || !hierarchy.isEmpty(); // code of others in targetClass is not touched
		SimpleRemapper remapper = new SimpleRemapper(types);
		String caller = target != null ? target : renamed.getOrDefault(node.name, node.name);

		for (int i = 0; i < node.methods.size(); i++) { // the list grows because of bridges
			MethodNode method = node.methods.get(i);
			Deque<TypeInsnNode> allocations = new ArrayDeque<>();

			for (AbstractInsnNode insn : method.instructions.toArray()) {
				int opcode = insn.getOpcode();

				if (insn instanceof FieldInsnNode f) {
					if (target == null && f.owner.equals(node.name)) continue;
					boolean isAdded = f.owner.equals(target) && added.contains(f.name + f.desc);
					if (!isAdded && !(ownCode && isRestricted(f.owner, f.name, f.desc, hierarchy, remapper))) continue;

					String self = opcode == Opcodes.GETFIELD || opcode == Opcodes.PUTFIELD ? "L" + f.owner + ";" : "";
					boolean isGet = opcode == Opcodes.GETFIELD || opcode == Opcodes.GETSTATIC;
					String type = isGet ? "(" + self + ")" + f.desc : "(" + self + f.desc + ")V";
					method.instructions.set(insn, dynamicCall(type, isAdded ? -opcode : opcode, f.owner, f.name, f.desc, caller));
				} else if (insn instanceof MethodInsnNode call) {
					if (target == null && opcode == Opcodes.INVOKESTATIC && call.owner.equals(node.name)) continue;

					if (call.name.equals("<init>")) {
						TypeInsnNode allocation = allocations.poll();
						if (allocation == null || !ownCode || !isRestricted(call.owner, call.name, call.desc, hierarchy, remapper)) continue;

						removeAllocation(method, allocation);
						method.instructions.set(insn, dynamicCall(factoryDesc(call.owner, call.desc), Opcodes.NEW, call.owner, call.name, call.desc, caller));
					} else if (call.owner.equals(target) && moved.contains(call.name + call.desc)) {
						method.instructions.set(insn, new MethodInsnNode(Opcodes.INVOKESTATIC, handlersName, call.name, remapper.mapMethodDesc(staticDesc(opcode, call)), false));
					} else if (ownCode) {
						boolean isSuperCall = opcode == Opcodes.INVOKESPECIAL && (target != null || isSuperCallOfGame(node, call));
						if (!isSuperCall && !isRestricted(call.owner, call.name, call.desc, hierarchy, remapper)) continue;
						method.instructions.set(insn, dynamicCall(staticDesc(opcode, call), opcode, call.owner, call.name, call.desc, caller));
					}
				} else if (insn instanceof InvokeDynamicInsnNode indy) {
					Object[] args = indy.bsmArgs = indy.bsmArgs.clone(); // the array is shared with copies of the method
					for (int j = 0; j < args.length; j++) {
						if (args[j] instanceof Handle handle) args[j] = redirectHandle(handle, node, target, handlersName, moved, ownCode, hierarchy, remapper);
					}
				} else if (opcode == Opcodes.NEW) {
					allocations.push((TypeInsnNode) insn);
				} else if (ownCode && insn instanceof TypeInsnNode typeInsn) {
					String type = typeInsn.desc, desc = switch (opcode) {
						case Opcodes.CHECKCAST -> isConvertible(type) ? "(Ljava/lang/Object;)L" + type + ";" : null;
						case Opcodes.INSTANCEOF -> isConvertible(type) || isHidden(type, types) ? "(Ljava/lang/Object;)Z" : null;
						case Opcodes.ANEWARRAY -> !accessors.containsKey(type) && isHidden(type, types) ? "(I)[L" + type + ";" : null;
						default -> null;
					};
					if (desc != null) method.instructions.set(insn, dynamicCall(desc, opcode, type, "", "", caller));
				} else if (ownCode && insn instanceof LdcInsnNode ldc && ldc.cst instanceof Type type) {
					if (type.getSort() == Type.OBJECT && isHidden(type.getInternalName(), types)) {
						method.instructions.set(insn, dynamicCall("()Ljava/lang/Class;", Opcodes.LDC, type.getInternalName(), "", "", caller));
					}
				}
			}
		}
	}

	/** A super call from a class of the mod to a method that may have an override known only to {@link MethodOverrides#linkSuper}. */
	private static boolean isSuperCallOfGame(ClassNode node, MethodInsnNode call) {
		return call.owner.equals(node.superName) && (!modClasses.containsKey(call.owner) || !forcedOverrides.isEmpty());
	}

	/** Removes NEW and DUP of an object that is now created by a single call. */
	private static void removeAllocation(MethodNode method, TypeInsnNode allocation) {
		Set<Object> labels = new HashSet<>(); // frames use them to refer to an object that is not created yet
		for (AbstractInsnNode p = allocation.getPrevious(); p != null && p.getOpcode() < 0; p = p.getPrevious()) labels.add(p);
		for (AbstractInsnNode insn : method.instructions) {
			if (insn instanceof FrameNode frame && frame.stack != null) frame.stack.removeAll(labels);
		}
		AbstractInsnNode dup = allocation;
		while (dup.getOpcode() != Opcodes.DUP) dup = dup.getNext();
		method.instructions.remove(dup);
		method.instructions.remove(allocation);
	}

	public static boolean isRestricted(String owner, String name, String desc, Set<String> hierarchy, SimpleRemapper remapper) {
		if (renamed.containsKey(owner)) return false;
		if (remapper.map(owner) != null || hierarchy.contains(owner)) return true;
		if (!hierarchy.isEmpty() && desc.startsWith("(")) { // this of a mixin is passed as an added interface without a cast
			for (Type argument : Type.getArgumentTypes(desc)) if (argument.getSort() == Type.OBJECT && proxied.containsKey(argument.getInternalName())) return true;
		}
		if (modClasses.containsKey(owner) || owner.startsWith("[")) return false;
		return widened.contains((name.equals("<init>") ? owner : "") + name + desc)
				|| !desc.equals(desc.startsWith("(") ? remapper.mapMethodDesc(desc) : remapper.mapDesc(desc));
	}

	public static boolean isHidden(String name, Map<String, String> types) {
		return types.containsKey(name) && !renamed.containsKey(name);
	}

	/** Casts and checks that may get a wrapper: of an added interface or its targetClass. */
	public static boolean isConvertible(String name) {
		return proxied.containsKey(name) || proxied.values().stream().anyMatch(names -> names.contains(name));
	}

	public static String staticDesc(int opcode, MethodInsnNode call) {
		return opcode == Opcodes.INVOKESTATIC ? call.desc : "(L" + call.owner + ";" + call.desc.substring(1);
	}

	/** Descriptor of a constructor as of a method that returns the object. */
	public static String factoryDesc(String owner, String desc) {
		return Type.getMethodDescriptor(Type.getObjectType(owner), Type.getArgumentTypes(desc));
	}

	/** Method references and lambdas: an inaccessible method is wrapped in a static method of the same class. */
	public static Handle redirectHandle(Handle handle, ClassNode node, String target, String handlersName, Set<String> moved, boolean ownCode, Set<String> hierarchy, SimpleRemapper remapper) {
		int tag = handle.getTag();
		if (tag < Opcodes.H_INVOKEVIRTUAL || target == null && tag == Opcodes.H_INVOKESTATIC && handle.getOwner().equals(node.name)) return handle;

		String self = tag == Opcodes.H_INVOKESTATIC || tag == Opcodes.H_NEWINVOKESPECIAL ? "" : "L" + handle.getOwner() + ";";
		String desc = "(" + self + handle.getDesc().substring(1);
		if (handle.getOwner().equals(target) && moved.contains(handle.getName() + handle.getDesc())) {
			return new Handle(Opcodes.H_INVOKESTATIC, handlersName, handle.getName(), remapper.mapMethodDesc(desc), false);
		}
		if (!ownCode || !isRestricted(handle.getOwner(), handle.getName(), handle.getDesc(), hierarchy, remapper)) return handle;

		if (tag == Opcodes.H_NEWINVOKESPECIAL) desc = factoryDesc(handle.getOwner(), desc);
		MethodNode bridge = new MethodNode(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC, "bridge$" + node.methods.size(), desc, null, null);
		if (tag == Opcodes.H_NEWINVOKESPECIAL) {
			bridge.visitTypeInsn(Opcodes.NEW, handle.getOwner());
			bridge.visitInsn(Opcodes.DUP);
		}
		loadArguments(bridge, desc);
		int opcode = tag == Opcodes.H_INVOKESTATIC ? Opcodes.INVOKESTATIC : tag == Opcodes.H_INVOKEVIRTUAL ? Opcodes.INVOKEVIRTUAL
				: tag == Opcodes.H_INVOKEINTERFACE ? Opcodes.INVOKEINTERFACE : Opcodes.INVOKESPECIAL;
		bridge.visitMethodInsn(opcode, handle.getOwner(), handle.getName(), handle.getDesc(), handle.isInterface());
		bridge.visitInsn(Type.getReturnType(desc).getOpcode(Opcodes.IRETURN));
		bridge.visitMaxs(0, 0);
		node.methods.add(bridge);
		return new Handle(Opcodes.H_INVOKESTATIC, node.name, bridge.name, desc, (node.access & Opcodes.ACC_INTERFACE) != 0);
	}

	public static InvokeDynamicInsnNode dynamicCall(String type, int opcode, String owner, String name, String desc, String caller) {
		if (opcode == Opcodes.PUTFIELD || opcode == Opcodes.PUTSTATIC) written.add(Arrays.asList(owner, name));
		Handle bootstrap = new Handle(Opcodes.H_INVOKESTATIC, Type.getInternalName(Linker.class), "link",
				LINK_DESC, false);
		return new InvokeDynamicInsnNode("link", type, bootstrap, opcode, owner, name, desc, caller == null ? owner : caller);
	}
}
