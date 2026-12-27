package modinjector;

import java.util.List;
import java.util.stream.Stream;

import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.MethodNode;

/** Reads annotations of methods of mixins, like {@code @Inject}. */
final class InjectorAnnotations {

	/** Whether the injector adds something to the method. */
	static boolean changes(MethodNode injector, String method) {
		return annotations(injector).flatMap(annotation -> values(annotation, "method").stream())
				.anyMatch(target -> target.toString().startsWith(method));
	}

	static Stream<AnnotationNode> annotations(MethodNode method) {
		return method.visibleAnnotations == null ? Stream.empty() : method.visibleAnnotations.stream();
	}

	/** ASM keeps names and values of an annotation in one list, one after another. */
	static List<?> values(AnnotationNode annotation, String name) {
		int index = annotation.values == null ? -1 : annotation.values.indexOf(name);
		if (index < 0) return List.of();
		return annotation.values.get(index + 1) instanceof List<?> list ? list : List.of(annotation.values.get(index + 1));
	}
}
