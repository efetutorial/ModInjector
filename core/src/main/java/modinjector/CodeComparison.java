package modinjector;

import java.util.List;
import java.util.Objects;

import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

public final class CodeComparison {

	private static final String MIXIN_MERGED = "Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;";

	/** Mixin changes owners and names of lambdas, so only opcodes and field names are compared. */
	public static boolean isSameKind(AbstractInsnNode a, AbstractInsnNode b) {
		if (a.getOpcode() != b.getOpcode()) return false;
		return !(a instanceof FieldInsnNode first && b instanceof FieldInsnNode second) || first.name.equals(second.name);
	}

	public static MethodNode cloneMethod(MethodNode node) {
		MethodNode copy = new MethodNode(node.access, node.name, node.desc, node.signature, node.exceptions.toArray(new String[0]));
		node.accept(copy);
		return copy;
	}

	/** Removes everything that does not affect what the method does: debug information and frames. */
	public static void normalize(MethodNode method) {
		for (AbstractInsnNode insn : method.instructions.toArray()) {
			if (insn instanceof LineNumberNode || insn instanceof FrameNode) method.instructions.remove(insn);
		}
		method.localVariables = null;
		method.tryCatchBlocks = null;
	}

	/** Do two normalized methods have the same code and come from the same mixin. */
	public static boolean compareMethods(MethodNode a, MethodNode b) {
		if ((a.visibleAnnotations == null) != (b.visibleAnnotations == null)) return false;
		String mixin = mixinOf(a);
		if (mixin != null && !mixin.equalsIgnoreCase(mixinOf(b))) return false;

		if (a.instructions.size() != b.instructions.size()) return false;
		for (int i = 0; i < a.instructions.size(); i++) {
			if (!compareInsn(a.instructions.get(i), b.instructions.get(i))) return false;
		}
		return true;
	}

	/** The mixin that added the method, null if there is none. */
	private static String mixinOf(MethodNode method) {
		List<AnnotationNode> annotations = method.visibleAnnotations == null ? List.of() : method.visibleAnnotations;
		for (AnnotationNode annotation : annotations) {
			if (annotation.desc.equals(MIXIN_MERGED)) return (String) annotation.values.get(1); // {"mixin", its name, ...}
		}
		return null;
	}

	/** Jumps and switches are considered equal wherever they lead. */
	public static boolean compareInsn(AbstractInsnNode a, AbstractInsnNode b) {
		if (a.getType() != b.getType() || a.getOpcode() != b.getOpcode()) return false;

		if (a instanceof VarInsnNode x && b instanceof VarInsnNode y) return x.var == y.var;
		if (a instanceof IntInsnNode x && b instanceof IntInsnNode y) return x.operand == y.operand;
		if (a instanceof TypeInsnNode x && b instanceof TypeInsnNode y) return x.desc.equals(y.desc);
		if (a instanceof LdcInsnNode x && b instanceof LdcInsnNode y) return Objects.equals(x.cst, y.cst);
		if (a instanceof IincInsnNode x && b instanceof IincInsnNode y) return x.var == y.var && x.incr == y.incr;
		if (a instanceof FieldInsnNode x && b instanceof FieldInsnNode y) {
			return x.owner.equals(y.owner) && x.name.equals(y.name) && x.desc.equals(y.desc);
		}
		if (a instanceof MethodInsnNode x && b instanceof MethodInsnNode y) {
			return x.owner.equals(y.owner) && x.name.equals(y.name) && x.desc.equals(y.desc);
		}
		return true;
	}
}
