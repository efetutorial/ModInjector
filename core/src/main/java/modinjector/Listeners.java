package modinjector;

import java.lang.reflect.Array;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;

import static modinjector.ClassTools.findClass;
import static modinjector.Game.field;
import static modinjector.Game.get;
import static modinjector.Game.invoke;

/** Fabric API can only add listeners of its events. */
final class Listeners {

	/** The returned action removes all listeners that are added after this call. */
	static Runnable snapshot() throws ReflectiveOperationException {
		Set<?> events;
		try {
			events = (Set<?>) get(findClass("net/fabricmc/fabric/impl/base/event/EventFactoryImpl"), "ARRAY_BACKED_EVENTS");
		} catch (ClassNotFoundException e) {
			return () -> {}; // no Fabric API
		}
		Set<Object> known = Collections.newSetFromMap(new IdentityHashMap<>());
		for (Object event : Set.copyOf(events)) Collections.addAll(known, (Object[]) get(event, "handlers"));
		return () -> {
			for (Object event : Set.copyOf(events)) EventReplay.attempt(() -> retain(event, known));
		};
	}

	private static void retain(Object event, Set<Object> known) throws ReflectiveOperationException {
		synchronized (get(event, "lock")) {
			Object[] listeners = (Object[]) get(event, "handlers");
			int[] kept = IntStream.range(0, listeners.length).filter(i -> known.contains(listeners[i])).toArray();
			if (kept.length == listeners.length) return;

			for (Object phase : (List<?>) get(event, "sortedPhases")) { // each one is a part of the array
				int start = (int) get(phase, "start"), end = start + (int) get(phase, "size");
				field(phase.getClass(), "start").set(phase, (int) IntStream.of(kept).filter(i -> i < start).count());
				field(phase.getClass(), "size").set(phase, (int) IntStream.of(kept).filter(i -> i >= start && i < end).count());
			}
			Object[] result = (Object[]) Array.newInstance(listeners.getClass().getComponentType(), kept.length);
			for (int i = 0; i < kept.length; i++) result[i] = listeners[kept[i]];
			field(event.getClass(), "handlers").set(event, result);
			invoke(event, "update");
		}
	}
}
