package modinjector;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;

import static modinjector.Assets.call;
import static modinjector.ClassTools.findClass;
import static modinjector.EventReplay.attempt;
import static modinjector.Game.get;
import static modinjector.Game.invoke;
import static modinjector.Natives.setField;

public final class KeyMappings {

	private static final String KEYS = "net/fabricmc/fabric/api/client/keymapping/v1/KeyMappingHelper";
	private static final String IMPLEMENTATION = "net/fabricmc/fabric/impl/client/keymapping/";

	public static void redirectKeys(ClassNode node) {
		for (MethodNode method : node.methods) {
			for (AbstractInsnNode insn : method.instructions.toArray()) {
				if (!(insn instanceof MethodInsnNode call) || !call.owner.equals(KEYS) || !call.name.equals("registerKeyMapping")) continue;
				if (Type.getArgumentTypes(call.desc).length == 1) method.instructions.insertBefore(call, new InsnNode(Opcodes.ACONST_NULL));
				method.maxStack++;
				method.instructions.insert(call, new TypeInsnNode(Opcodes.CHECKCAST, Type.getReturnType(call.desc).getInternalName()));
				String desc = "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;";
				String self = Type.getInternalName(KeyMappings.class);
				method.instructions.set(call, new MethodInsnNode(Opcodes.INVOKESTATIC, self, "registerKey", desc, false));
			}
		}
	}

	/** Fabric API accepts keys only before Options is created, so the key is added to the existing Options here. */
	public static Object registerKey(Object key, Object context) throws Exception {
		synchronized (Environment.class) {
			Class<?> registry = findClass(IMPLEMENTATION + "KeyMappingRegistryImpl"), keyClass = findClass("net/minecraft/client/KeyMapping");
			Object game = call(findClass("net/minecraft/client/Minecraft"), null, "getInstance");
			Object options = game.getClass().getField("options").get(game);
			Field field = registry.getDeclaredField("MODDED_KEY_BINDINGS");
			field.setAccessible(true);
			@SuppressWarnings("unchecked")
			List<Object> known = (List<Object>) field.get(null);
			String name = (String) call(keyClass, key, "getName");
			for (Object other : known) {
				if (!call(keyClass, other, "getName").equals(name)) continue;
				throw new IllegalArgumentException("Attempted to register two key mappings with equal ID: " + name + "!");
			}
			if (context != null) {
				for (Method m : findClass(IMPLEMENTATION + "KeyMappingExtensions").getMethods()) {
					if (m.getName().equals("fabric_setContext")) m.invoke(key, context);
				}
			}
			Field all = options.getClass().getField("keyMappings");
			Object before = all.get(options);
			Rollback.add(() -> attempt(() -> {
				known.remove(key);
				((Map<?, ?>) get(keyClass, "ALL")).remove(name);
				setField(all, options, before);
				invoke(keyClass, "resetMapping");
			}));
			known.add(key);
			setField(all, options, registry.getMethod("process", all.getType()).invoke(null, before));
			SavedKeys.add(name, key);
			return key;
		}
	}
}
