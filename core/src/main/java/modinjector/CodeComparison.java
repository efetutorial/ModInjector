package modinjector;

import java.lang.reflect.Method;
import java.util.Iterator;
import java.util.Objects;

import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

public final class CodeComparison {

	/** Mixin changes owners and names of lambdas, so only opcodes and field names are compared. */
	public static boolean isSameKind(AbstractInsnNode a, AbstractInsnNode b) {
		return a.getOpcode() == b.getOpcode() && (!(a instanceof FieldInsnNode) || ((FieldInsnNode) a).name.equals(((FieldInsnNode) b).name));
	}

	public static MethodNode cloneMethod(MethodNode node) {
		MethodNode copy = new MethodNode(node.access, node.name, node.desc, node.signature, node.exceptions.toArray(new String[0]));
		node.accept(copy);
		return copy;
	}

	// Method insn compare

	public static void normalize(MethodNode m) {
		// remove debug information and frames
		for (Iterator<AbstractInsnNode> it = m.instructions.iterator(); it.hasNext(); ) {
			AbstractInsnNode insn = it.next();
			if (insn instanceof LineNumberNode
					|| insn instanceof FrameNode) {
				it.remove();
			}
		}

		m.localVariables = null;
		m.tryCatchBlocks = null;
	}

	public static boolean compareMethods(MethodNode m1, MethodNode m2) {
		InsnList i1 = m1.instructions;
		InsnList i2 = m2.instructions;

		boolean annotations1 = m1.visibleAnnotations != null;
		boolean annotations2 = m2.visibleAnnotations != null;

		if (annotations1 != annotations2) {
			return false;
		}

		if (annotations1) {
			String classMixinFirst = null;
			String classMixinSecond = null;

			for (AnnotationNode annotation : m1.visibleAnnotations) {
				if (!annotation.desc.equals("Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;")) {
					continue;
				}

				classMixinFirst = (String) annotation.values.get(1);
				break;
			}

			for (AnnotationNode annotation : m2.visibleAnnotations) {
				if (!annotation.desc.equals("Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;")) {
					continue;
				}

				classMixinSecond = (String) annotation.values.get(1);
				break;
			}

			if (classMixinFirst != null && !classMixinFirst.equalsIgnoreCase(classMixinSecond)) {
				return false;
			}
		}

		if (i1.size() != i2.size()) {
			return false;
		}

		for (int i = 0; i < i1.size(); i++) {
			AbstractInsnNode a = i1.get(i);
			AbstractInsnNode b = i2.get(i);

			if (!compareInsn(a, b)) {
				return false;
			}
		}
		return true;
	}

	public static boolean compareInsn(AbstractInsnNode a, AbstractInsnNode b) {
		if (a.getType() != b.getType()) return false;
		if (a.getOpcode() != b.getOpcode()) return false;

		switch (a.getType()) {
			case AbstractInsnNode.VAR_INSN:
				return ((VarInsnNode) a).var == ((VarInsnNode) b).var;

			case AbstractInsnNode.INT_INSN:
				return ((IntInsnNode) a).operand == ((IntInsnNode) b).operand;

			case AbstractInsnNode.TYPE_INSN:
				return ((TypeInsnNode) a).desc.equals(((TypeInsnNode) b).desc);

			case AbstractInsnNode.FIELD_INSN:
				FieldInsnNode f1 = (FieldInsnNode) a;
				FieldInsnNode f2 = (FieldInsnNode) b;
				return f1.owner.equals(f2.owner)
						&& f1.name.equals(f2.name)
						&& f1.desc.equals(f2.desc);

			case AbstractInsnNode.METHOD_INSN:
				MethodInsnNode m1 = (MethodInsnNode) a;
				MethodInsnNode m2 = (MethodInsnNode) b;
				return m1.owner.equals(m2.owner)
						&& m1.name.equals(m2.name)
						&& m1.desc.equals(m2.desc);

			case AbstractInsnNode.LDC_INSN:
				return Objects.equals(
						((LdcInsnNode) a).cst,
						((LdcInsnNode) b).cst
				);

			case AbstractInsnNode.IINC_INSN:
				IincInsnNode i1 = (IincInsnNode) a;
				IincInsnNode i2 = (IincInsnNode) b;
				return i1.var == i2.var && i1.incr == i2.incr;

			case AbstractInsnNode.JUMP_INSN:
				// labels are ignored
				return true;

			case AbstractInsnNode.LOOKUPSWITCH_INSN:
			case AbstractInsnNode.TABLESWITCH_INSN:
				// simplified: considered equal
				return true;

			default:
				return true;
		}
	}
}
