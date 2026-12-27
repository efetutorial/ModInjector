package modinjector;

import java.lang.invoke.CallSite;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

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

import static modinjector.AccessWideners.inheritsHidden;
import static modinjector.AccessWideners.isWidened;
import static modinjector.AddedInterfaces.isConvertible;
import static modinjector.ClassTools.readClass;
import static modinjector.ClassTools.supportsDynamicCalls;
import static modinjector.ClassTools.toByteArray;
import static modinjector.FinalFields.addWritten;
import static modinjector.GameRewriter.guardWrappers;
import static modinjector.MixinApplier.loadArguments;
import static modinjector.TypeNames.isHidden;

public final class CodeRedirector {

	/** Descriptor of {@link Linker#link}. */
	private static final String LINK_DESC = MethodType.methodType(
			CallSite.class, MethodHandles.Lookup.class, String.class, MethodType.class, // passed by the JVM
			int.class, String.class, String.class, String.class, String.class // opcode, owner, name, desc, caller
	).toMethodDescriptorString();

	/** Redirects the code of a loaded mod class. The result writes its bytecode and may run in any thread. */
	static Supplier<byte[]> patchModClass(String name) {
		ClassNode node = ModClasses.get(name);
		Map<String, String> types = TypeNames.replacements();
		if (!TypeNames.isRenamed(node.superName)) types.remove(node.superName); // the subclass is in the same package
		redirect(node, null, Collections.emptySet(), types);
		guardWrappers(node);
		if (!supportsDynamicCalls(node) && hasDynamicCalls(node)) node = upgrade(node);
		node.innerClasses.removeIf(inner -> types.containsKey(inner.name));

		if (isHidden(node.name, types)) { // the interface stays itself, but objects of this type are Object in its code too
			node = hideSelf(node);
			types.put(node.name, name);
		}
		ClassNode patched = node;
		return () -> write(patched, types);
	}

	private static byte[] write(ClassNode node, Map<String, String> types) {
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
	 * A class of the game that mixins have changed.
	 *
	 * @param handlers - the generated class with its new methods
	 * @param moved    - name + desc of the methods moved to handlers
	 * @param added    - name + desc of the fields that the class does not really have
	 */
	record Target(String name, String handlers, Set<String> moved, Set<String> added) {

		boolean hasMoved(String owner, String member) {
			return owner.equals(name) && moved.contains(member);
		}

		boolean hasAdded(String owner, String member) {
			return owner.equals(name) && added.contains(member);
		}
	}

	private final ClassNode node;
	/** null for ordinary classes of the mod. */
	private final Target target;
	/** Classes whose members have to be called through link. */
	private final Set<String> hierarchy;
	/** Replacements of inaccessible types. */
	private final Map<String, String> types;
	private final SimpleRemapper remapper;
	/** An anonymous or nested class of a mixin. */
	private final boolean isInner;
	/** The code came from a mod. Code of others in a target is not touched. */
	private final boolean isOwnCode;
	private final String caller;

	private CodeRedirector(ClassNode node, Target target, Set<String> hierarchy, Map<String, String> types) {
		this.node = node;
		this.target = target;
		this.hierarchy = hierarchy;
		this.types = types;
		remapper = new SimpleRemapper(types);
		isInner = target != null && hierarchy.isEmpty() && !node.name.equals(target.name);
		isOwnCode = target == null || isInner || !hierarchy.isEmpty();
		caller = target == null || isInner ? TypeNames.current(node.name) : target.name;
	}

	/** Replaces accesses that the JVM would reject with an invokedynamic to {@link Linker#link}. The parameters are the same as the fields. */
	static void redirect(ClassNode node, Target target, Set<String> hierarchy, Map<String, String> types) {
		CodeRedirector redirector = new CodeRedirector(node, target, hierarchy, types);
		for (int i = 0; i < node.methods.size(); i++) redirector.redirect(node.methods.get(i)); // the list grows because of bridges
	}

	private void redirect(MethodNode method) {
		Deque<TypeInsnNode> allocations = new ArrayDeque<>(); // NEW without its constructor yet
		for (AbstractInsnNode insn : method.instructions.toArray()) {
			AbstractInsnNode replacement = null;
			if (insn instanceof FieldInsnNode field) {
				replacement = redirectField(field);
			} else if (insn instanceof MethodInsnNode call && call.name.equals("<init>")) {
				TypeInsnNode allocation = allocations.poll(); // null - a call of super() or this()
				if (allocation == null || !isOwnCode || !isRestricted(call.owner, call.name, call.desc)) continue;
				removeAllocation(method, allocation);
				replacement = dynamicCall(factoryDesc(call.owner, call.desc), Opcodes.NEW, call.owner, call.name, call.desc, caller);
			} else if (insn instanceof MethodInsnNode call) {
				replacement = redirectCall(call);
			} else if (insn instanceof InvokeDynamicInsnNode indy) {
				redirectHandles(indy);
			} else if (insn.getOpcode() == Opcodes.NEW) {
				allocations.push((TypeInsnNode) insn);
			} else if (isOwnCode && insn instanceof TypeInsnNode type) {
				replacement = redirectType(type);
			} else if (isOwnCode && insn instanceof LdcInsnNode ldc && ldc.cst instanceof Type type && type.getSort() == Type.OBJECT) {
				String name = type.getInternalName();
				if (isHidden(name, types)) replacement = dynamicCall("()Ljava/lang/Class;", Opcodes.LDC, name, "", "", caller);
			}
			if (replacement != null) method.instructions.set(insn, replacement);
		}
	}

	/** The class stays whole, unlike a target, so it can use its own members directly. */
	private boolean isOwnMember(String owner, String name, String desc) {
		return (target == null || isInner) && owner.equals(node.name) && !inheritsHidden(owner, name, desc);
	}

	/** Like the methods below, returns null when the instruction may stay. */
	private AbstractInsnNode redirectField(FieldInsnNode field) {
		if (isOwnMember(field.owner, field.name, field.desc)) return null;
		boolean isAdded = target != null && target.hasAdded(field.owner, field.name + field.desc);
		if (!isAdded && !(isOwnCode && isRestricted(field.owner, field.name, field.desc))) return null;

		int opcode = field.getOpcode();
		boolean isStatic = opcode == Opcodes.GETSTATIC || opcode == Opcodes.PUTSTATIC;
		boolean isGet = opcode == Opcodes.GETFIELD || opcode == Opcodes.GETSTATIC;
		String self = isStatic ? "" : "L" + field.owner + ";";
		String type = isGet ? "(" + self + ")" + field.desc : "(" + self + field.desc + ")V";
		return dynamicCall(type, isAdded ? -opcode : opcode, field.owner, field.name, field.desc, caller);
	}

	private AbstractInsnNode redirectCall(MethodInsnNode call) {
		int opcode = call.getOpcode();
		if (opcode == Opcodes.INVOKESTATIC && isOwnMember(call.owner, call.name, call.desc)) return null;
		if (target != null && target.hasMoved(call.owner, call.name + call.desc)) {
			String desc = remapper.mapMethodDesc(staticDesc(opcode, call));
			return new MethodInsnNode(Opcodes.INVOKESTATIC, target.handlers, call.name, desc, false);
		}
		if (!isOwnCode) return null;
		boolean isSuperCall = opcode == Opcodes.INVOKESPECIAL && !isInner && (target != null || isSuperCallOfGame(node, call));
		if (!isSuperCall && !isRestricted(call.owner, call.name, call.desc)) return null;
		return dynamicCall(staticDesc(opcode, call), opcode, call.owner, call.name, call.desc, caller);
	}

	private void redirectHandles(InvokeDynamicInsnNode indy) {
		Object[] args = indy.bsmArgs = indy.bsmArgs.clone(); // the array is shared with copies of the method
		for (int i = 0; i < args.length; i++) if (args[i] instanceof Handle handle) args[i] = redirectHandle(handle);
	}

	private AbstractInsnNode redirectType(TypeInsnNode insn) {
		String type = insn.desc;
		String desc = switch (insn.getOpcode()) {
			case Opcodes.CHECKCAST -> isConvertible(type) ? "(Ljava/lang/Object;)L" + type + ";" : null;
			case Opcodes.INSTANCEOF -> isConvertible(type) || isHidden(type, types) ? "(Ljava/lang/Object;)Z" : null;
			case Opcodes.ANEWARRAY -> !AddedInterfaces.isAccessor(type) && isHidden(type, types) ? "(I)[L" + type + ";" : null;
			default -> null;
		};
		return desc == null ? null : dynamicCall(desc, insn.getOpcode(), type, "", "", caller);
	}

	/** A super call from a class of the mod to a method that may have an override known only to {@link MethodOverrides#linkSuper}. */
	private static boolean isSuperCallOfGame(ClassNode node, MethodInsnNode call) {
		return call.owner.equals(node.superName) && (!ModClasses.contains(call.owner) || MethodOverrides.hasForced());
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

	/** The JVM would not find the member or would not allow the access. */
	private boolean isRestricted(String owner, String name, String desc) {
		if (TypeNames.isRenamed(owner)) return false;
		if (types.containsKey(owner) || hierarchy.contains(owner)) return true;
		if (!hierarchy.isEmpty() && desc.startsWith("(")) { // this of a mixin is passed as an added interface without a cast
			for (Type argument : Type.getArgumentTypes(desc)) {
				if (argument.getSort() == Type.OBJECT && AddedInterfaces.isWrapped(argument.getInternalName())) return true;
			}
		}
		if (owner.startsWith("[")) return false;
		if (ModClasses.contains(owner)) return inheritsHidden(owner, name, desc);
		return isWidened(owner, name, desc)
				|| !desc.equals(desc.startsWith("(") ? remapper.mapMethodDesc(desc) : remapper.mapDesc(desc));
	}

	public static String staticDesc(int opcode, MethodInsnNode call) {
		return opcode == Opcodes.INVOKESTATIC ? call.desc : "(L" + call.owner + ";" + call.desc.substring(1);
	}

	/** Descriptor of a constructor as of a method that returns the object. */
	public static String factoryDesc(String owner, String desc) {
		return Type.getMethodDescriptor(Type.getObjectType(owner), Type.getArgumentTypes(desc));
	}

	/** Method references and lambdas: an inaccessible method is wrapped in a static method of the same class. */
	private Handle redirectHandle(Handle handle) {
		int tag = handle.getTag();
		boolean isField = tag < Opcodes.H_INVOKEVIRTUAL;
		if (isField || tag == Opcodes.H_INVOKESTATIC && isOwnMember(handle.getOwner(), handle.getName(), handle.getDesc())) return handle;

		String self = tag == Opcodes.H_INVOKESTATIC || tag == Opcodes.H_NEWINVOKESPECIAL ? "" : "L" + handle.getOwner() + ";";
		String desc = "(" + self + handle.getDesc().substring(1);
		if (target != null && target.hasMoved(handle.getOwner(), handle.getName() + handle.getDesc())) {
			return new Handle(Opcodes.H_INVOKESTATIC, target.handlers, handle.getName(), remapper.mapMethodDesc(desc), false);
		}
		if (!isOwnCode || !isRestricted(handle.getOwner(), handle.getName(), handle.getDesc())) return handle;

		MethodNode bridge = bridgeTo(handle, tag == Opcodes.H_NEWINVOKESPECIAL ? factoryDesc(handle.getOwner(), desc) : desc);
		node.methods.add(bridge);
		return new Handle(Opcodes.H_INVOKESTATIC, node.name, bridge.name, bridge.desc, (node.access & Opcodes.ACC_INTERFACE) != 0);
	}

	/** A static method that only calls handle, {@link #redirect} will get to that call later. */
	private MethodNode bridgeTo(Handle handle, String desc) {
		int access = Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC;
		MethodNode bridge = new MethodNode(access, "bridge$" + node.methods.size(), desc, null, null);
		if (handle.getTag() == Opcodes.H_NEWINVOKESPECIAL) {
			bridge.visitTypeInsn(Opcodes.NEW, handle.getOwner());
			bridge.visitInsn(Opcodes.DUP);
		}
		loadArguments(bridge, desc);
		int opcode = switch (handle.getTag()) {
			case Opcodes.H_INVOKESTATIC -> Opcodes.INVOKESTATIC;
			case Opcodes.H_INVOKEVIRTUAL -> Opcodes.INVOKEVIRTUAL;
			case Opcodes.H_INVOKEINTERFACE -> Opcodes.INVOKEINTERFACE;
			default -> Opcodes.INVOKESPECIAL;
		};
		bridge.visitMethodInsn(opcode, handle.getOwner(), handle.getName(), handle.getDesc(), handle.isInterface());
		bridge.visitInsn(Type.getReturnType(desc).getOpcode(Opcodes.IRETURN));
		bridge.visitMaxs(0, 0);
		return bridge;
	}

	public static InvokeDynamicInsnNode dynamicCall(String type, int opcode, String owner, String name, String desc, String caller) {
		if (opcode == Opcodes.PUTFIELD || opcode == Opcodes.PUTSTATIC) addWritten(owner, name);
		Handle bootstrap = new Handle(Opcodes.H_INVOKESTATIC, Type.getInternalName(Linker.class), "link",
				LINK_DESC, false);
		return new InvokeDynamicInsnNode("link", type, bootstrap, opcode, owner, name, desc, caller == null ? owner : caller);
	}
}
