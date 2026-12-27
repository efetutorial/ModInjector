package modinjector;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import modinjector.CodeRedirector.Target;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;
import org.objectweb.asm.commons.SimpleRemapper;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.BasicInterpreter;

import static modinjector.Assets.call;
import static modinjector.ClassTools.accessibleSuper;
import static modinjector.ClassTools.findClass;
import static modinjector.ClassTools.findTarget;
import static modinjector.ClassTools.bytesAfterMixins;
import static modinjector.ClassTools.isAccessible;
import static modinjector.ClassTools.loadClass;
import static modinjector.ClassTools.newName;
import static modinjector.ClassTools.printDebugClasses;
import static modinjector.ClassTools.readClass;
import static modinjector.ClassTools.toByteArray;
import static modinjector.CodeComparison.cloneMethod;
import static modinjector.CodeComparison.compareInsn;
import static modinjector.CodeComparison.compareMethods;
import static modinjector.CodeComparison.isSameKind;
import static modinjector.CodeComparison.normalize;
import static modinjector.CodeRedirector.redirect;
import static modinjector.GameRewriter.guardWrappers;
import static modinjector.MixinConfigs.mixinTargets;
import static modinjector.Environment.classLoader;

public final class MixinApplier {

	/** targetClass -> static block after mixins were applied last time: its tail has already been executed. */
	private static final Map<String, MethodNode> appliedInitializers = Rollback.map();
	/** targetClass -> the generated class with moved methods. */
	private static final Map<String, Class<?>> handlers = Rollback.map();

	private static final Set<Integer> ZEROS = Set.of(Opcodes.ACONST_NULL, Opcodes.ICONST_0, Opcodes.LCONST_0, Opcodes.FCONST_0, Opcodes.DCONST_0);
	private static final String INITIALIZER = "initializer$tail";
	private static final String FIELDS_INITIALIZER = "initializer$fields$";

	/** The class with methods that mixins added to targetClass, null if there are none. */
	static Class<?> handlersOf(String target) {
		return handlers.get(target);
	}

	/**
	 * RedefineClasses can't change the schema of a class, so everything added by our mixins
	 * (methods, fields, bodies of @Overwrite, the tail of the static block) is moved to a separate static class,
	 * and the schema of targetClass stays exactly as it was before them.
	 * Methods of other mixins that were created again under different names get their names from before.
	 *
	 * @param before - the class before our mixins
	 * @param after - the class after our mixins
	 * @return bytecode of after for redefine
	 */
	public static byte[] postApply(ClassNode before, ClassNode after) throws Exception {
		String handlersName = newName("StaticHandlers") + "_" + after.name.replace('/', '_');
		ClassNode external = new ClassNode(), holder = new ClassNode(); // code of new methods; declarations of new members for reflection
		external.visit(after.version, Opcodes.ACC_PUBLIC, handlersName, null, "java/lang/Object", null);
		holder.visit(after.version, Opcodes.ACC_PUBLIC, handlersName.replace("StaticHandlers_", "Members_"), null, "java/lang/Object", null);

		Set<String> moved = new HashSet<>();
		Map<String, String> renamed = moveMethods(before, after, external, holder, moved);
		Set<String> added = moveFields(before, after, holder);
		if (!holder.fields.isEmpty() || !holder.methods.isEmpty()) {
			ReflectionPatcher.addHolder(findTarget(after.name), loadClass(toByteArray(holder, true)));
		}
		restoreSchema(before, after);
		renameCalls(after, after.name, renamed);
		renameCalls(external, after.name, renamed);

		Set<String> original = new HashSet<>();
		for (MethodNode m : before.methods) original.add(m.name + m.desc);
		copyDefaults(after, external, original);
		if (!external.methods.isEmpty()) {
			Map<String, String> types = TypeNames.replacements();
			Target target = new Target(after.name, handlersName, moved, added);
			defineInnerClasses(external, target, types);
			handlers.put(after.name, defineStatics(external, target, types));
			redirect(after, target, Collections.emptySet(), types);
			runInitializers(after.name);
		}

		if (ModClasses.contains(after.name)) redirect(after, null, Collections.emptySet(), Collections.emptyMap()); // a mixin into a mod
		byte[] bytes = toByteArray(after, true);
		if (printDebugClasses) Files.write(new File("after_patched.class").toPath(), bytes);
		return bytes;
	}

	/** Leaves in after only the methods of before. Fills moved with name + desc of the others, returns new names -> names from before. */
	private static Map<String, String> moveMethods(ClassNode before, ClassNode after, ClassNode external, ClassNode holder, Set<String> moved) {
		Map<String, MethodNode> original = new HashMap<>(), missing = new LinkedHashMap<>(); // missing - not present in after
		for (MethodNode m : before.methods) {
			original.put(m.name + m.desc, m);
			missing.put(m.name + m.desc, m);
		}
		for (MethodNode m : after.methods) missing.remove(m.name + m.desc);

		Map<String, String> renamed = new HashMap<>();
		for (MethodNode mn : new ArrayList<>(after.methods)) {
			MethodNode old = original.get(mn.name + mn.desc);
			MethodNode applied = mn.name.equals("<clinit>") ? appliedInitializers.put(after.name, cloneMethod(mn)) : null;
			if (mn.name.equals("<init>")) extractInitializers(before, mn, external);

			if (old == null && (old = findSame(mn, missing.values())) != null) {
				missing.remove(old.name + old.desc);
				renamed.put(mn.name, old.name);
				mn.name = old.name;
			} else if (mn.name.equals("<clinit>")) {
				MethodNode tail = initializerTail(applied == null ? old : applied, mn);
				if (tail != null) external.methods.add(tail);
				if (old == null) after.methods.remove(mn);
				else if (tail != null || applied != null) after.methods.set(after.methods.indexOf(mn), old);
			} else if (old == null) {
				after.methods.remove(mn);
				moved.add(mn.name + mn.desc);
				if ((mn.access & Opcodes.ACC_SYNTHETIC) == 0) holder.methods.add(declaration(mn));
				external.methods.add(toStatic(after.name, mn));
			} else if (isOurs(mn) && !isOurs(old)) { // @Overwrite
				MethodNode body = toStatic(after.name, mn);
				external.methods.add(body);
				after.methods.set(after.methods.indexOf(mn), delegate(old, external.name, body.desc));
			}
			if (old != null) mn.access = old.access;
		}
		after.methods.addAll(missing.values());
		return renamed;
	}

	/** Leaves in after only the fields of before, returns name + desc of the others. */
	private static Set<String> moveFields(ClassNode before, ClassNode after, ClassNode holder) {
		Set<String> old = new HashSet<>(), added = new HashSet<>();
		for (FieldNode f : before.fields) old.add(f.name + f.desc);
		for (FieldNode f : after.fields) {
			if (old.contains(f.name + f.desc)) continue;
			added.add(f.name + f.desc);
			holder.fields.add(f);
			AddedFields.add(after.name, f);
		}
		return added;
	}

	/** The JVM rejects a new version of a class where any of this is different. */
	private static void restoreSchema(ClassNode before, ClassNode after) {
		after.fields = before.fields;
		after.interfaces = before.interfaces;
		after.nestHostClass = before.nestHostClass;
		after.nestMembers = before.nestMembers;
		after.permittedSubclasses = before.permittedSubclasses;
		after.recordComponents = before.recordComponents;
		after.access = before.access;
	}

	/** Runs the new part of the static block and remembers initializers of new fields for the objects that already exist. */
	private static void runInitializers(String owner) throws ReflectiveOperationException {
		for (Method m : handlers.get(owner).getMethods()) {
			if (m.getName().equals(INITIALIZER)) m.invoke(null);
			if (m.getName().startsWith(FIELDS_INITIALIZER)) AddedFields.addInitializer(owner, m);
		}
	}

	/** Changes names of methods of owner in calls and method references. */
	private static void renameCalls(ClassNode node, String owner, Map<String, String> names) {
		for (MethodNode method : node.methods) {
			for (AbstractInsnNode insn : method.instructions) {
				if (insn instanceof MethodInsnNode call && call.owner.equals(owner)) call.name = names.getOrDefault(call.name, call.name);
				if (!(insn instanceof InvokeDynamicInsnNode indy)) continue;
				indy.bsmArgs = indy.bsmArgs.clone(); // the array is shared with copies of the method
				for (int i = 0; i < indy.bsmArgs.length; i++) {
					if (!(indy.bsmArgs[i] instanceof Handle handle) || !handle.getOwner().equals(owner)) continue;
					String name = names.getOrDefault(handle.getName(), handle.getName());
					indy.bsmArgs[i] = new Handle(handle.getTag(), owner, name, handle.getDesc(), handle.isInterface());
				}
			}
		}
	}

	/** The class whose name an instruction contains, an empty string if there is none. */
	private static String mentionedClass(AbstractInsnNode insn) {
		if (insn instanceof TypeInsnNode type) return type.desc;
		if (insn instanceof MethodInsnNode call) return call.owner;
		if (insn instanceof FieldInsnNode field) return field.owner;
		return "";
	}

	/** Mixin puts inner classes of mixins in the package of targetClass, but the mixin code has moved to another one. They become public here. */
	public static void defineInnerClasses(ClassNode external, Target target, Map<String, String> types) throws Exception {
		Field delegate = classLoader.getClass().getDeclaredField("delegate");
		delegate.setAccessible(true);
		Pattern generated = Pattern.compile(Pattern.quote(target.name()) + "\\$.+\\$[0-9a-f]{32}"); // Mixin ends the names with a UUID, 32 hex digits
		Set<String> known = new HashSet<>();
		Deque<ClassNode> queue = new ArrayDeque<>(Collections.singleton(external));
		List<byte[]> result = new ArrayList<>();
		while (!queue.isEmpty()) {
			for (MethodNode method : queue.poll().methods) {
				for (AbstractInsnNode insn : method.instructions) {
					String name = mentionedClass(insn);
					if (!generated.matcher(name).matches() || !known.add(name)) continue;
					ClassNode inner = readClass(bytesAfterMixins(delegate.get(classLoader), name.replace('/', '.')));
					queue.add(inner);
					redirect(inner, target, Collections.emptySet(), types);
					int hidden = Opcodes.ACC_PRIVATE | Opcodes.ACC_PROTECTED;
					inner.access |= Opcodes.ACC_PUBLIC;
					for (MethodNode m : inner.methods) if (!m.name.equals("<clinit>")) m.access = m.access & ~hidden | Opcodes.ACC_PUBLIC;
					for (FieldNode f : inner.fields) f.access = f.access & ~hidden | Opcodes.ACC_PUBLIC;
					inner.nestHostClass = null;
					ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
					inner.accept(new ClassRemapper(cw, new SimpleRemapper(types)));
					result.add(cw.toByteArray());
				}
			}
		}
		for (byte[] inner : result) loadClass(inner);
	}

	/**
	 * Loads a class with static methods that act on behalf of target.
	 * Parents of target and classes of its package that are inaccessible from outside get into types too.
	 */
	public static Class<?> defineStatics(ClassNode external, Target target, Map<String, String> types) throws Exception {
		String owner = target.name();
		Set<String> hierarchy = new HashSet<>();
		hierarchy.add(owner);
		for (Class<?> c : findClass(owner).getNestMembers()) hierarchy.add(Type.getInternalName(c)); // they share private members
		for (Class<?> c = findClass(owner); c != null && c.getClassLoader() == classLoader; c = c.getSuperclass()) {
			hierarchy.add(Type.getInternalName(c));
			if (!isAccessible(c)) types.put(Type.getInternalName(c), accessibleSuper(c));
		}
		for (String name : classesIn(external, owner.substring(0, owner.lastIndexOf('/') + 1))) {
			if (!isAccessible(findClass(name))) types.put(name, accessibleSuper(findClass(name)));
		}

		redirect(external, target, hierarchy, types);
		guardWrappers(external);
		ClassWriter cw = new KnotClassWriter(ClassWriter.COMPUTE_MAXS | ClassWriter.COMPUTE_FRAMES);
		external.accept(new ClassRemapper(cw, new SimpleRemapper(types)));
		byte[] bytes = cw.toByteArray();
		if (printDebugClasses) Files.write(new File(external.name.substring(external.name.lastIndexOf('/') + 1) + ".class").toPath(), bytes);

		Class<?> result = loadClass(bytes);
		System.out.println("[Injector] Loaded generated class " + external.name + " for " + owner);
		return result;
	}

	/** Classes of the package that the code mentions. */
	private static Set<String> classesIn(ClassNode code, String folder) {
		Set<String> found = new HashSet<>();
		code.accept(new ClassRemapper(new ClassNode(), new Remapper(Opcodes.ASM9) {
			@Override
			public String map(String name) {
				if (name.startsWith(folder) && name.indexOf('/', folder.length()) < 0) found.add(name);
				return name;
			}
		}));
		return found;
	}

	/**
	 * Mixin adds initializers of new fields to constructors. For the objects that already exist the same part
	 * is moved to a separate method, see {@link AddedFields#initialize}.
	 *
	 * @param target - the class without mixins
	 */
	private static void extractInitializers(ClassNode target, MethodNode constructor, ClassNode external) {
		String owner = target.name;
		Set<String> ownFields = target.fields.stream().map(field -> field.name).collect(Collectors.toSet());
		zeroAssignments(code(constructor)).stream().filter(assignment -> !ownFields.contains(((FieldInsnNode) assignment.get(assignment.size() - 1)).name))
				.forEach(assignment -> assignment.forEach(constructor.instructions::remove));

		for (String mixinName : ModClasses.mixins()) {
			ClassNode mixin = ModClasses.get(mixinName);
			if ((mixin.access & Opcodes.ACC_INTERFACE) != 0 || !mixinTargets(mixin).contains(owner)) continue;

			List<AbstractInsnNode> init = new ArrayList<>();
			for (MethodNode m : mixin.methods) if (m.name.equals("<init>")) init = code(m);
			int parentCall = 0;
			while (!(init.get(parentCall) instanceof MethodInsnNode call && call.name.equals("<init>"))) parentCall++;
			init = new ArrayList<>(init.subList(parentCall + 1, init.size() - 1)); // without super() and return
			zeroAssignments(init).forEach(init::removeAll);
			int from = init.isEmpty() ? -1 : indexOf(code(constructor), init);
			if (from < 0) continue;

			String name = FIELDS_INITIALIZER + mixinName.replace('/', '_');
			if (external.methods.stream().noneMatch(m -> m.name.equals(name))) {
				MethodNode copy = toStatic(owner, constructor);
				List<AbstractInsnNode> code = code(copy);
				LabelNode start = new LabelNode();
				copy.instructions.insertBefore(code.get(from), start);
				copy.instructions.insert(code.get(from + init.size() - 1), new InsnNode(Opcodes.RETURN));
				copy.instructions.insert(new JumpInsnNode(Opcodes.GOTO, start));
				copy.name = name;
				copy.desc = "(L" + owner + ";)V";
				copy.localVariables = null;
				external.methods.add(copy);
			}

			InsnList mark = new InsnList();
			mark.add(new VarInsnNode(Opcodes.ALOAD, 0));
			mark.add(new LdcInsnNode(name));
			mark.add(new MethodInsnNode(Opcodes.INVOKESTATIC, Type.getInternalName(AddedFields.class),
					"constructed", "(Ljava/lang/Object;Ljava/lang/String;)V", false));
			constructor.instructions.insertBefore(code(constructor).get(from), mark);
		}
	}

	/**
	 * Many mods write "= null" or "= 0" at new fields. It changes nothing, but every new object would get a record in {@link FieldStorage}
	 * for it, and the game creates thousands of objects in every frame.
	 */
	private static List<List<AbstractInsnNode>> zeroAssignments(List<AbstractInsnNode> code) {
		List<List<AbstractInsnNode>> found = new ArrayList<>();
		for (int i = 2; i < code.size(); i++) {
			boolean isZero = ZEROS.contains(code.get(i - 1).getOpcode()) && code.get(i).getOpcode() == Opcodes.PUTFIELD;
			if (isZero && code.get(i - 2) instanceof VarInsnNode load && load.getOpcode() == Opcodes.ALOAD && load.var == 0) found.add(code.subList(i - 2, i + 1));
		}
		return found.stream().map(List::copyOf).toList();
	}

	public static int indexOf(List<AbstractInsnNode> code, List<AbstractInsnNode> part) {
		for (int i = 0; i + part.size() <= code.size(); i++) {
			int n = 0;
			while (n < part.size() && isSameKind(code.get(i + n), part.get(n))) n++;
			if (n == part.size()) return i;
		}
		return -1;
	}

	/** default methods of added interfaces that targetClass itself does not implement. */
	public static void copyDefaults(ClassNode target, ClassNode external, Set<String> existing) {
		Set<String> present = new HashSet<>(existing);
		for (MethodNode m : external.methods) present.add(m.name + m.desc.replace("(L" + target.name + ";", "("));

		for (String itf : AddedInterfaces.accessorsOf(target.name)) {
			for (MethodNode m : ModClasses.get(itf).methods) {
				if ((m.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_STATIC)) == 0 && present.add(m.name + m.desc)) {
					external.methods.add(toStatic(target.name, m));
				}
			}
		}
	}

	public static MethodNode findSame(MethodNode method, Collection<MethodNode> candidates) {
		MethodNode normalized = cloneMethod(method);
		normalize(normalized);
		for (MethodNode candidate : candidates) {
			MethodNode other = cloneMethod(candidate);
			normalize(other);
			if (method.desc.equals(candidate.desc) && compareMethods(normalized, other)) return candidate;
		}
		return null;
	}

	/** The method came from one of our mixins. */
	public static boolean isOurs(MethodNode method) {
		if (method.visibleAnnotations == null) return false;
		for (AnnotationNode annotation : method.visibleAnnotations) {
			if (annotation.desc.equals("Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;")
					&& ModClasses.isMixin(((String) annotation.values.get(1)).replace('.', '/'))) return true;
		}
		return false;
	}

	/** A copy of the method as public static, where this is the first argument. */
	public static MethodNode toStatic(String owner, MethodNode method) {
		MethodNode copy = cloneMethod(method);
		if ((method.access & Opcodes.ACC_STATIC) == 0) copy.desc = "(L" + owner + ";" + method.desc.substring(1);
		copy.access = Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC;
		copy.signature = null;
		copy.visibleAnnotations = copy.invisibleAnnotations = null;
		copy.visibleParameterAnnotations = copy.invisibleParameterAnnotations = null;
		return copy;
	}

	/** The same method without a body. */
	public static MethodNode declaration(MethodNode method) {
		MethodNode copy = cloneMethod(method);
		copy.instructions.clear();
		copy.tryCatchBlocks.clear();
		copy.localVariables = null;
		copy.visibleLocalVariableAnnotations = copy.invisibleLocalVariableAnnotations = null;
		copy.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
		copy.instructions.add(new InsnNode(Opcodes.ATHROW));
		return copy;
	}

	/** A method with the signature of original that only calls the static owner.name + desc. */
	public static MethodNode delegate(MethodNode original, String owner, String desc) {
		MethodNode stub = new MethodNode(original.access, original.name,
				original.desc, original.signature, original.exceptions.toArray(new String[0]));
		stub.visibleAnnotations = original.visibleAnnotations;
		loadArguments(stub, desc);
		stub.visitMethodInsn(Opcodes.INVOKESTATIC, owner, original.name, desc, false);
		stub.visitInsn(Type.getReturnType(desc).getOpcode(Opcodes.IRETURN));
		return stub;
	}

	public static void loadArguments(MethodNode method, String desc) {
		loadArguments(method, desc, 0);
	}

	/** @param local - number of the first argument among local variables */
	static void loadArguments(MethodNode method, String desc, int local) {
		for (Type argument : Type.getArgumentTypes(desc)) {
			method.visitVarInsn(argument.getOpcode(Opcodes.ILOAD), local);
			local += argument.getSize();
		}
	}

	/**
	 * The static block of a loaded class will not run again, so the part added by mixins
	 * becomes a separate method. null - nothing was added.
	 */
	public static MethodNode initializerTail(MethodNode before, MethodNode after) {
		List<AbstractInsnNode> a = before == null ? Collections.emptyList() : code(before);
		MethodNode copy = toStatic(null, after);
		List<AbstractInsnNode> b = code(copy);

		int from = 0;
		while (from < a.size() && from < b.size() && isSameInitializer(a.get(from), b.get(from))) from++;
		int to = 0;
		while (to < a.size() - from && to < b.size() - from && isSameInitializer(a.get(a.size() - 1 - to), b.get(b.size() - 1 - to))) to++;
		if (from == b.size() || before != null && a.size() == b.size()) return null;
		// the boundary has to be between assignments
		while (from > 0 && b.get(from - 1).getOpcode() != Opcodes.PUTSTATIC && isSameInitializer(b.get(from - 1), b.get(b.size() - 1 - to))) {
			from--;
			to++;
		}

		LabelNode start = new LabelNode();
		copy.instructions.insertBefore(b.get(from), start);
		if (to > 0) copy.instructions.insertBefore(b.get(b.size() - to), new InsnNode(Opcodes.RETURN));
		copy.instructions.insert(new JumpInsnNode(Opcodes.GOTO, start));
		copy.name = INITIALIZER;
		try {
			new Analyzer<>(new BasicInterpreter()).analyzeAndComputeMaxs("java/lang/Object", copy);
			return copy;
		} catch (AnalyzerException e) { // only a part of an expression has changed
			System.out.println("[Injector] The mod changes a static value that already exists, this part of the mod will not work");
			return null;
		}
	}

	/** Names of methods that came from mixins are different each time they are applied. */
	public static boolean isSameInitializer(AbstractInsnNode a, AbstractInsnNode b) {
		if (compareInsn(a, b)) return true;
		if (!isSameKind(a, b) || !(a instanceof MethodInsnNode first) || !(b instanceof MethodInsnNode second)) return false;
		return first.name.contains("$") && second.name.contains("$") && first.desc.equals(second.desc);
	}

	public static List<AbstractInsnNode> code(MethodNode method) {
		List<AbstractInsnNode> result = new ArrayList<>();
		for (AbstractInsnNode insn : method.instructions) if (insn.getOpcode() >= 0) result.add(insn);
		return result;
	}
}
