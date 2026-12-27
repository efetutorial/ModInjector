package modinjector;

import java.util.Map;
import java.util.concurrent.Executor;

import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import static modinjector.ClassTools.findClass;
import static modinjector.EventReplay.attempt;
import static modinjector.Game.create;
import static modinjector.Game.get;
import static modinjector.Game.invoke;

/** Fabric API accepts renderers of pictures in the GUI only before the game creates its own ones, so they are added to the existing ones here. */
public final class Pictures {

	private static final String REGISTRY = "net/fabricmc/fabric/api/client/rendering/v1/PictureInPictureRendererRegistry";
	private static final String IMPLEMENTATION = "net/fabricmc/fabric/impl/client/rendering/PictureInPictureRendererRegistryImpl";

	static void redirectPictures(ClassNode node) {
		for (MethodNode method : node.methods) {
			for (AbstractInsnNode insn : method.instructions) {
				if (!(insn instanceof MethodInsnNode call) || !call.owner.equals(REGISTRY) || !call.name.equals("register")) continue;
				call.owner = Type.getInternalName(Pictures.class);
				call.desc = "(Ljava/lang/Object;)V";
			}
		}
	}

	public static void register(Object factory) throws ReflectiveOperationException {
		Object client = Game.client();
		((Executor) client).execute(() -> attempt(() -> add(factory, client))); // only the render thread may create renderers
	}

	@SuppressWarnings("unchecked")
	private static void add(Object factory, Object client) throws ReflectiveOperationException {
		Object renderer = invoke(factory, "createRenderer", create(findClass(IMPLEMENTATION + "$ContextImpl"), client));
		Object state = invoke(renderer, "getRenderStateClass");
		((Map<Object, Object>) get(get(get(client, "gameRenderer"), "guiRenderer"), "pictureInPictureRenderers")).put(state, renderer);
		((Map<Object, Object>) get(findClass(IMPLEMENTATION), "REGISTERED_FACTORIES")).put(state, factory);
	}
}
