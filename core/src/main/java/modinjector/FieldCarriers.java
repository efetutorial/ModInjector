package modinjector;

import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;

import static modinjector.ClassTools.loadClass;
import static modinjector.ClassTools.readClass;
import static modinjector.ClassTools.toByteArray;
import static modinjector.Environment.classLoader;
import static modinjector.Environment.trusted;
import static modinjector.MixinApplier.loadArguments;
import static modinjector.Redefinitions.classBytes;

/**
 * Subclasses of game classes with a place for new fields: the game creates their objects instead.
 * Records of {@link FieldStorage} are too heavy for objects that live only for a frame, garbage collections would stop the game for long.
 */
public final class FieldCarriers {

	/** The game creates these objects for everything that it draws, again in every frame. Names of their classes start like this. */
	private static final List<String> SHORT_LIVED = List.of(
			"net/minecraft/client/renderer/entity/state/",
			"net/minecraft/client/renderer/blockentity/state/",
			"net/minecraft/client/renderer/item/ItemStackRenderState"
	);
	private static final String SUFFIX = "$WithNewFields", VALUES = "injector$values", OBJECT = "Ljava/lang/Object;";

	/** Short-lived classes with new fields. */
	private static final Set<String> owners = Rollback.set();
	/** Class of the game -> its subclass. They stay loaded even if a mod is not. */
	private static final Map<String, String> carriers = new ConcurrentHashMap<>();

	private FieldCarriers() {}

	static void addOwner(String owner) {
		if (SHORT_LIVED.stream().anyMatch(owner::startsWith)) owners.add(owner);
	}

	public static Set<String> replaced() {
		return carriers.keySet();
	}

	/** Prepares subclasses. Classes that are not loaded yet or can't be extended go on with {@link FieldStorage}. */
	public static void create() throws Exception {
		if (owners.isEmpty()) return;
		List<Class<?>> parents = owners.stream().<Class<?>>map(ClassTools::findTarget).toList();
		for (Class<?> clazz : loadedClasses()) {
			String name = Type.getInternalName(clazz);
			boolean isExtendable = !Modifier.isFinal(clazz.getModifiers()) && !Modifier.isAbstract(clazz.getModifiers()) && !FieldCarrier.class.isAssignableFrom(clazz);
			if (!isExtendable || carriers.containsKey(name) || parents.stream().noneMatch(parent -> parent.isAssignableFrom(clazz))) continue;
			ClassNode node = generate(readClass(classBytes(clazz)));
			if (node != null && loadClass(toByteArray(node, true)) != null) carriers.put(name, node.name);
		}
	}

	private static List<Class<?>> loadedClasses() throws ReflectiveOperationException {
		@SuppressWarnings("unchecked")
		List<Class<?>> classes = (List<Class<?>>) trusted.findVarHandle(ClassLoader.class, "classes", ArrayList.class).get(classLoader);
		synchronized (classes) { // other threads load classes meanwhile
			return List.copyOf(classes);
		}
	}

	/** null - only the class itself can call one of its constructors. */
	private static ClassNode generate(ClassNode parent) {
		ClassNode node = new ClassNode();
		node.visit(parent.version, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, parent.name + SUFFIX, null, parent.name, new String[] {Type.getInternalName(FieldCarrier.class)});
		node.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_VOLATILE | Opcodes.ACC_TRANSIENT, VALUES, OBJECT, null, null);
		for (MethodNode constructor : parent.methods) {
			if (!constructor.name.equals("<init>")) continue;
			if ((constructor.access & Opcodes.ACC_PRIVATE) != 0) return null;
			MethodNode init = new MethodNode(constructor.access, "<init>", constructor.desc, null, null);
			init.visitVarInsn(Opcodes.ALOAD, 0);
			loadArguments(init, constructor.desc, 1);
			init.visitMethodInsn(Opcodes.INVOKESPECIAL, parent.name, "<init>", constructor.desc, false);
			init.visitInsn(Opcodes.RETURN);
			node.methods.add(init);
		}

		MethodVisitor get = node.visitMethod(Opcodes.ACC_PUBLIC, "injector$getValues", "()" + OBJECT, null, null);
		get.visitVarInsn(Opcodes.ALOAD, 0);
		get.visitFieldInsn(Opcodes.GETFIELD, node.name, VALUES, OBJECT);
		get.visitInsn(Opcodes.ARETURN);

		MethodVisitor set = node.visitMethod(Opcodes.ACC_PUBLIC, "injector$setValues", "(" + OBJECT + ")V", null, null);
		set.visitVarInsn(Opcodes.ALOAD, 0);
		set.visitVarInsn(Opcodes.ALOAD, 1);
		set.visitFieldInsn(Opcodes.PUTFIELD, node.name, VALUES, OBJECT);
		set.visitInsn(Opcodes.RETURN);
		return node;
	}

	/** Makes the code create objects of the subclasses. */
	public static boolean redirect(ClassNode node, MethodNode method) {
		if (method.name.equals("<init>") && (carriers.containsKey(node.name) || carriers.containsKey(node.superName))) return false; // calls this() or super()
		boolean isChanged = false;
		for (AbstractInsnNode insn : method.instructions) {
			if (insn instanceof TypeInsnNode type && type.getOpcode() == Opcodes.NEW && carriers.containsKey(type.desc)) {
				type.desc = carriers.get(type.desc);
				isChanged = true;
			} else if (insn instanceof MethodInsnNode call && call.name.equals("<init>") && carriers.containsKey(call.owner)) {
				call.owner = carriers.get(call.owner);
			} else if (insn instanceof InvokeDynamicInsnNode indy) {
				isChanged |= redirectReferences(indy);
			}
		}
		return isChanged;
	}

	/** References to constructors, like CowRenderState::new. */
	private static boolean redirectReferences(InvokeDynamicInsnNode indy) {
		boolean isChanged = false;
		Object[] args = indy.bsmArgs = indy.bsmArgs.clone();
		for (int i = 0; i < args.length; i++) {
			if (!(args[i] instanceof Handle handle) || handle.getTag() != Opcodes.H_NEWINVOKESPECIAL || !carriers.containsKey(handle.getOwner())) continue;
			args[i] = new Handle(handle.getTag(), carriers.get(handle.getOwner()), handle.getName(), handle.getDesc(), false);
			isChanged = true;
		}
		return isChanged;
	}
}
