package modinjector;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import net.fabricmc.loader.impl.discovery.ModCandidateImpl;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import static modinjector.ClassTools.findTarget;
import static modinjector.Game.get;
import static modinjector.Game.invoke;
import static modinjector.InjectorAnnotations.annotations;
import static modinjector.InjectorAnnotations.changes;
import static modinjector.InjectorAnnotations.values;
import static modinjector.MixinConfigs.mixinsOf;

/** Mods use the end of a constructor as an event "the object is ready". For an object that exists already they can get it later. */
final class ConstructorHooks {

	/** The annotation of such a hook has no other parameters in "at", like a shift. */
	private static final List<List<Object>> ENDS = List.of(List.of("value", "TAIL"), List.of("value", "RETURN"));

	/** From MixinExtras, which the injector is compiled without. */
	private static final String MODIFY_VALUE = "Lcom/llamalad7/mixinextras/injector/ModifyExpressionValue;";

	/** Whether the method waits for something that has happened already and needs nothing that is gone. */
	private static boolean canRunLate(MethodNode hook) {
		return waitsForEnd(hook) || waitsForResources(hook);
	}

	/** Whether the method runs at the end of the constructor and needs nothing except the object. */
	private static boolean waitsForEnd(MethodNode hook) {
		if (hook.visibleAnnotations == null || hook.visibleAnnotations.size() != 1) return false;
		AnnotationNode inject = hook.visibleAnnotations.get(0);
		if (!inject.desc.equals(Type.getDescriptor(Inject.class))) return false;
		if (!values(inject, "method").stream().allMatch(target -> target.toString().startsWith("<init>"))) return false;
		if (!values(inject, "at").stream().allMatch(at -> ENDS.contains(((AnnotationNode) at).values))) return false;
		return hook.desc.endsWith(Type.getDescriptor(CallbackInfo.class) + ")V") // local variables would be after it
				&& !usesArguments(hook);
	}

	/** Whether the method only looks at the first loading of resources, usually to do something after it. */
	private static boolean waitsForResources(MethodNode hook) {
		Type reload = Type.getType(findTarget("net/minecraft/server/packs/resources/ReloadInstance"));
		return changes(hook, "<init>") && annotations(hook).allMatch(annotation -> annotation.desc.equals(MODIFY_VALUE))
				&& hook.desc.equals(Type.getMethodDescriptor(reload, reload)) && returnsArgument(hook);
	}

	private static boolean returnsArgument(MethodNode method) {
		for (var insn : method.instructions) {
			if (insn.getOpcode() == Opcodes.ASTORE && ((VarInsnNode) insn).var == 1) return false;
			if (insn.getOpcode() == Opcodes.ARETURN && !(insn.getPrevious() instanceof VarInsnNode result && result.var == 1)) return false;
		}
		return true;
	}

	private static boolean usesArguments(MethodNode method) {
		int end = Type.getArgumentsAndReturnSizes(method.desc) >> 2; // the lowest 2 bits are the size of the result
		for (var insn : method.instructions) if (insn instanceof VarInsnNode variable && variable.var > 0 && variable.var < end) return true;
		return false;
	}

	/** Calls hooks of the mods. */
	static void run(Object object, Map<ModCandidateImpl, Map<String, byte[]>> mods) throws ReflectiveOperationException {
		String target = Type.getInternalName(object.getClass());
		Class<?> handlers = MixinApplier.handlersOf(target);
		if (handlers == null) return;
		for (Map.Entry<ModCandidateImpl, Map<String, byte[]>> mod : mods.entrySet()) {
			for (ClassNode mixin : mixinsOf(mod.getValue(), target)) {
				for (MethodNode hook : mixin.methods) {
					if (!canRunLate(hook)) continue;
					Object argument = waitsForResources(hook) ? finishedReload(object) : null; // the others don't use theirs
					String name = "$" + mod.getKey().getId() + "$" + hook.name, desc = "(L" + target + ";" + hook.desc.substring(1);
					for (Method method : handlers.getMethods()) {
						if (method.getName().endsWith(name) && Type.getMethodDescriptor(method).equals(desc)) call(method, object, argument);
					}
				}
			}
		}
	}

	/** The game doesn't keep the real one. Without listeners there is nothing to wait for. */
	private static Object finishedReload(Object client) throws ReflectiveOperationException {
		return invoke(findTarget("net/minecraft/server/packs/resources/SimpleReloadInstance"), "create",
				get(client, "resourceManager"), List.of(), client, client, CompletableFuture.completedFuture(null), false);
	}

	private static void call(Method hook, Object object, Object argument) throws ReflectiveOperationException {
		Object[] arguments = new Object[hook.getParameterCount()];
		arguments[0] = object;
		arguments[1] = argument;
		hook.invoke(null, arguments);
	}
}
