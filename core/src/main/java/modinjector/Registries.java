package modinjector;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.Reference2IntMap;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;

import static modinjector.ClassTools.findClass;
import static modinjector.EventReplay.attempt;
import static modinjector.Game.create;
import static modinjector.Game.field;
import static modinjector.Game.get;
import static modinjector.Game.invoke;
import static modinjector.Natives.setField;

/**
 * Lets a mod register blocks, items and so on in the running game. The game freezes registries at startup and reads them from
 * several threads without locks, so new entries go to separate layers, and complete maps replace the old ones at the end.
 */
public final class Registries {

	private static final String[] MAPS = {"byLocation", "byKey", "byValue", "registrationInfos"};

	private final List<Object> registries = new ArrayList<>(), stateIds = new ArrayList<>();
	private final Map<Object, Map<String, Object>> originals = new IdentityHashMap<>();
	private final Map<Object, Integer> sizes = new IdentityHashMap<>();
	private final Object root;
	private int knownComponents;

	private Registries() throws ReflectiveOperationException {
		root = get(findClass("net/minecraft/core/registries/BuiltInRegistries"), "REGISTRY");
	}

	public static Registries open() throws ReflectiveOperationException {
		Registries result = new Registries();
		Class<?> mapped = findClass("net/minecraft/core/MappedRegistry");
		result.registries.add(result.root);
		for (Object registry : (Iterable<?>) result.root) if (mapped.isInstance(registry) && registry != result.root) result.registries.add(registry);
		result.stateIds.add(get(findClass("net/minecraft/world/level/block/Block"), "BLOCK_STATE_REGISTRY"));
		result.stateIds.add(get(findClass("net/minecraft/world/level/material/Fluid"), "FLUID_STATE_REGISTRY"));
		result.knownComponents = ((List<?>) get(componentInitializers(), "initializers")).size();
		try {
			for (Object ids : result.stateIds) {
				result.replace(ids, "tToId", new LayeredIds<>((Reference2IntMap<?>) get(ids, "tToId")));
				result.replace(ids, "idToT", new ObjectArrayList<>((List<?>) get(ids, "idToT")));
			}
			for (Object registry : result.registries) if ((boolean) get(registry, "frozen")) result.thaw(registry);
		} catch (Throwable e) {
			result.restore();
			throw e;
		}
		Rollback.add(() -> attempt(result::restore));
		return result;
	}

	private void thaw(Object registry) throws ReflectiveOperationException {
		sizes.put(registry, (int) invoke(registry, "size"));
		for (String name : MAPS) replace(registry, name, new LayeredMap<>((Map<?, ?>) get(registry, name)));
		replace(registry, "toId", new LayeredIds<>((Reference2IntMap<?>) get(registry, "toId")));
		replace(registry, "byId", new ObjectArrayList<>((List<?>) get(registry, "byId")));
		if (isIntrusive(registry)) field(registry.getClass(), "unregisteredIntrusiveHolders").set(registry, new NewHolders());
		field(registry.getClass(), "frozen").set(registry, false);
	}

	/** Such values create their holder in the constructor. */
	private static boolean isIntrusive(Object registry) throws ReflectiveOperationException {
		for (Object value : (Iterable<?>) registry) {
			for (Class<?> c = value.getClass(); c != null; c = c.getSuperclass()) {
				for (Method m : c.getDeclaredMethods()) if (m.getName().equals("builtInRegistryHolder")) return true;
			}
			return false;
		}
		return false;
	}

	private void replace(Object owner, String name, Object value) throws ReflectiveOperationException {
		Field field = field(owner.getClass(), name);
		originals.computeIfAbsent(owner, k -> new HashMap<>()).putIfAbsent(name, field.get(owner));
		setField(field, owner, value);
	}

	/** @return whether the mod has added anything */
	public boolean close() throws ReflectiveOperationException {
		List<Object> changed = new ArrayList<>();
		for (Object registry : registries) {
			if (!sizes.containsKey(registry)) continue;
			int size = sizes.get(registry);
			if ((int) invoke(registry, "size") != size) {
				changed.add(registry);
				freeze(registry, size);
			} else {
				restore(registry);
			}
			field(registry.getClass(), "unregisteredIntrusiveHolders").set(registry, null);
			field(registry.getClass(), "frozen").set(registry, true);
		}
		for (Object ids : stateIds) {
			LayeredIds<?> layers = (LayeredIds<?>) get(ids, "tToId");
			if (layers.added.isEmpty()) restore(ids);
			else setField(field(ids.getClass(), "tToId"), ids, merge(layers));
		}
		for (Object registry : (Iterable<?>) root) {
			if (!registries.contains(registry) && !(boolean) get(registry, "frozen")) invoke(registry, "freeze"); // created by the mod
		}
		if (changed.isEmpty()) return false;

		bindComponents();
		if (Game.client() != null) field(findClass("net/minecraft/world/item/CreativeModeTabs"), "CACHED_PARAMETERS").set(null, null);
		for (Object registry : changed) {
			int count = (int) invoke(registry, "size") - sizes.get(registry);
			System.out.println("[Injector] Added " + count + " entries to " + invoke(invoke(registry, "key"), "identifier"));
		}
		return true;
	}

	private void restore() throws ReflectiveOperationException {
		List<?> initializers = (List<?>) get(componentInitializers(), "initializers");
		initializers.subList(knownComponents, initializers.size()).clear();
		for (Object owner : originals.keySet()) {
			restore(owner);
			if (!sizes.containsKey(owner)) continue;
			field(owner.getClass(), "unregisteredIntrusiveHolders").set(owner, null);
			field(owner.getClass(), "frozen").set(owner, true);
		}
	}

	/** Undoes {@link #replace} for all fields of the object. */
	private void restore(Object owner) throws ReflectiveOperationException {
		for (Map.Entry<String, Object> entry : originals.get(owner).entrySet()) {
			setField(field(owner.getClass(), entry.getKey()), owner, entry.getValue());
		}
	}

	/** Does the work of MappedRegistry.freeze, which refuses to run twice. */
	private void freeze(Object registry, int oldSize) throws ReflectiveOperationException {
		List<?> holders = (List<?>) get(registry, "byId");
		LayeredMap<?, ?> byValue = (LayeredMap<?, ?>) get(registry, "byValue");
		for (Map.Entry<?, ?> entry : byValue.added.entrySet()) invoke(entry.getValue(), "bindValue", entry.getKey());
		for (Object holder : new ArrayList<>(holders.subList(oldSize, holders.size()))) invoke(holder, "bindTags", Collections.emptySet());
		for (String name : MAPS) {
			LayeredMap<?, ?> layers = (LayeredMap<?, ?>) get(registry, name);
			Map<Object, Object> merged = name.equals("byValue") ? new IdentityHashMap<>(layers) : new HashMap<>(layers);
			setField(field(registry.getClass(), name), registry, merged);
		}
		setField(field(registry.getClass(), "toId"), registry, merge((LayeredIds<?>) get(registry, "toId")));
		replace(registry, "componentLookup", create(findClass("net/minecraft/core/component/DataComponentLookup"), holders));
	}

	private static <T> Reference2IntMap<T> merge(LayeredIds<T> layers) {
		Reference2IntOpenHashMap<T> merged = new Reference2IntOpenHashMap<>(layers.base);
		layers.added.forEach(merged::put);
		merged.defaultReturnValue(layers.defaultReturnValue());
		return merged;
	}

	private static Object componentInitializers() throws ReflectiveOperationException {
		return get(findClass("net/minecraft/core/registries/BuiltInRegistries"), "DATA_COMPONENT_INITIALIZERS");
	}

	/** The game does this for all items when a world is opened. */
	private void bindComponents() throws ReflectiveOperationException {
		Object client = Game.client(), server = Game.server(), connection = client == null ? null : invoke(client, "getConnection");
		if (server == null && connection == null) return;
		Object access = invoke(server != null ? server : connection, "registryAccess");
		List<?> initializers = (List<?>) get(componentInitializers(), "initializers");
		Map<Object, Object> builders = new LinkedHashMap<>();
		for (Object initializer : new ArrayList<>(initializers.subList(knownComponents, initializers.size()))) {
			Object key = invoke(initializer, "key");
			if (!builders.containsKey(key)) builders.put(key, invoke(findClass("net/minecraft/core/component/DataComponentMap"), "builder"));
			invoke(initializer, "run", builders.get(key), access);
		}
		for (Object registry : registries) {
			for (Map.Entry<Object, Object> builder : builders.entrySet()) {
				Object holder = ((Map<?, ?>) get(registry, "byKey")).get(builder.getKey());
				if (holder != null) invoke(holder, "bindComponents", invoke(builder.getValue(), "build"));
			}
		}
	}

	/** Holders of created, but not registered values. A registry takes a value out of here before it changes anything. */
	private final class NewHolders extends IdentityHashMap<Object, Object> {
		@Override
		public Object remove(Object value) {
			try {
				if (findClass("net/minecraft/world/level/block/Block").isInstance(value)) {
					checkStates((Collection<?>) invoke(invoke(value, "getStateDefinition"), "getPossibleStates"));
				}
			} catch (ReflectiveOperationException e) {
				throw new IllegalStateException(e);
			}
			return super.remove(value);
		}
	}

	/** Chunks of an open world store numbers of states in a fixed count of bits. */
	private void checkStates(Collection<?> added) throws ReflectiveOperationException {
		Object client = Game.client();
		if (Game.server() == null && (client == null || get(client, "level") == null)) return;
		int size = (int) invoke(stateIds.get(0), "size"), limit = Integer.highestOneBit(size - 1) << 1;
		if (size + added.size() > limit) {
			throw new IllegalStateException("An open world has space for " + (limit - size)
				+ " more block states, load this mod from the title screen");
		}
	}
}
