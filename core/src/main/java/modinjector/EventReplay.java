package modinjector;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;

import static modinjector.ClassTools.findClass;
import static modinjector.Game.get;
import static modinjector.Game.invoke;

/** A mod loaded in the middle of the game has missed "game started" and "world joined", so its listeners get them after loading. */
public final class EventReplay {

	private static final String API = "net/fabricmc/fabric/api/";
	private static final String LIFECYCLE = API + "event/lifecycle/v1/";
	private static final String CLIENT_LIFECYCLE = API + "client/event/lifecycle/v1/";
	private static final String SERVER_PLAY = API + "networking/v1/ServerPlayConnectionEvents";
	private static final String CLIENT_PLAY = API + "client/networking/v1/ClientPlayConnectionEvents";
	private static final String COMMANDS = API + "command/v2/CommandRegistrationCallback";
	private static final String CLIENT_COMMANDS = API + "client/command/v2/ClientCommandRegistrationCallback";
	private static final String[] EVENTS = {
			COMMANDS + ".EVENT",
			LIFECYCLE + "ServerLifecycleEvents.SERVER_STARTING",
			LIFECYCLE + "ServerLifecycleEvents.SERVER_STARTED",
			LIFECYCLE + "ServerLevelEvents.LOAD",
			LIFECYCLE + "ServerEntityEvents.ENTITY_LOAD",
			SERVER_PLAY + ".INIT",
			SERVER_PLAY + ".JOIN"
	};
	private static final String[] CLIENT_EVENTS = {
			CLIENT_COMMANDS + ".EVENT",
			CLIENT_LIFECYCLE + "ClientLifecycleEvents.CLIENT_STARTED",
			CLIENT_LIFECYCLE + "ClientLevelEvents.AFTER_CLIENT_LEVEL_CHANGE",
			CLIENT_LIFECYCLE + "ClientEntityEvents.ENTITY_LOAD",
			CLIENT_PLAY + ".INIT",
			CLIENT_PLAY + ".JOIN"
	};

	private final Map<String, Object[]> known = new HashMap<>();
	private final Map<String, List<Object>> added = new HashMap<>();

	/** Remembers listeners of other mods. */
	public EventReplay() throws ReflectiveOperationException {
		for (String event : EVENTS) known.put(event, listeners(event));
		if (Game.client() != null) for (String event : CLIENT_EVENTS) known.put(event, listeners(event));
	}

	private static Object[] listeners(String event) {
		try {
			int dot = event.lastIndexOf('.');
			return ((Object[]) get(get(findClass(event.substring(0, dot)), event.substring(dot + 1)), "handlers")).clone();
		} catch (ReflectiveOperationException | LinkageError e) {
			return null; // no such module of Fabric API
		}
	}

	public void run() throws ReflectiveOperationException {
		known.forEach((event, old) -> {
			if (old == null) return;
			List<Object> result = new ArrayList<>(Arrays.asList(listeners(event)));
			for (Object listener : old) result.remove(listener);
			if (!result.isEmpty()) added.put(event, result);
		});
		if (added.isEmpty()) return;
		Object client = Game.client(), server = Game.server();
		if (server != null) ((Executor) server).execute(() -> attempt(() -> replayServer(server, client != null)));
		if (client != null) ((Executor) client).execute(() -> attempt(() -> replayClient(client)));
	}

	private void replayServer(Object server, boolean isIntegrated) throws ReflectiveOperationException {
		List<Object> players = new ArrayList<>((List<?>) invoke(invoke(server, "getPlayerList"), "getPlayers"));
		if (added.containsKey(COMMANDS + ".EVENT")) {
			Object commands = invoke(server, "getCommands");
			Object selection = get(findClass("net/minecraft/commands/Commands$CommandSelection"), isIntegrated ? "INTEGRATED" : "DEDICATED");
			fire(COMMANDS + ".EVENT", invoke(commands, "getDispatcher"),
					context(invoke(server, "registryAccess"), invoke(get(server, "worldData"), "enabledFeatures")),
					selection);
			for (Object player : players) invoke(commands, "sendCommands", player);
		}
		fire(LIFECYCLE + "ServerLifecycleEvents.SERVER_STARTING", server);
		List<Object> levels = new ArrayList<>();
		((Iterable<?>) invoke(server, "getAllLevels")).forEach(levels::add);
		for (Object level : levels) fire(LIFECYCLE + "ServerLevelEvents.LOAD", server, level);
		fire(LIFECYCLE + "ServerLifecycleEvents.SERVER_STARTED", server);
		if (added.containsKey(LIFECYCLE + "ServerEntityEvents.ENTITY_LOAD")) {
			for (Object level : levels) {
				for (Object entity : copy(invoke(level, "getAllEntities"))) fire(LIFECYCLE + "ServerEntityEvents.ENTITY_LOAD", entity, level);
			}
		}
		for (Object player : players) {
			Object connection = get(player, "connection");
			fire(SERVER_PLAY + ".INIT", connection, server);
			if (added.containsKey(SERVER_PLAY + ".JOIN")) {
				Object sender = invoke(findClass(API + "networking/v1/ServerPlayNetworking"), "getSender", player);
				fire(SERVER_PLAY + ".JOIN", connection, sender, server);
			}
		}
	}

	private void replayClient(Object client) throws ReflectiveOperationException {
		fire(CLIENT_LIFECYCLE + "ClientLifecycleEvents.CLIENT_STARTED", client);
		Object level = get(client, "level"), connection = invoke(client, "getConnection");
		if (level == null || connection == null) return;

		if (added.containsKey(CLIENT_COMMANDS + ".EVENT")) {
			Class<?> internals = findClass("net/fabricmc/fabric/impl/command/client/ClientCommandInternals");
			fire(CLIENT_COMMANDS + ".EVENT", invoke(internals, "getActiveDispatcher"),
					context(invoke(connection, "registryAccess"), invoke(connection, "enabledFeatures")));
			invoke(internals, "addCommands", invoke(connection, "getCommands"), invoke(connection, "getSuggestionsProvider"));
		}
		fire(CLIENT_PLAY + ".INIT", connection, client);
		fire(CLIENT_LIFECYCLE + "ClientLevelEvents.AFTER_CLIENT_LEVEL_CHANGE", client, level);
		if (added.containsKey(CLIENT_LIFECYCLE + "ClientEntityEvents.ENTITY_LOAD")) {
			for (Object entity : copy(invoke(level, "entitiesForRendering"))) {
				fire(CLIENT_LIFECYCLE + "ClientEntityEvents.ENTITY_LOAD", entity, level);
			}
		}
		if (added.containsKey(CLIENT_PLAY + ".JOIN")) {
			Object sender = invoke(findClass(API + "client/networking/v1/ClientPlayNetworking"), "getSender");
			fire(CLIENT_PLAY + ".JOIN", connection, sender, client);
		}
	}

	private static Object context(Object registries, Object features) throws ReflectiveOperationException {
		return invoke(findClass("net/minecraft/commands/CommandBuildContext"), "simple", registries, features);
	}

	private static List<Object> copy(Object iterable) {
		List<Object> result = new ArrayList<>();
		((Iterable<?>) iterable).forEach(result::add);
		return result;
	}

	private void fire(String event, Object... arguments) throws ReflectiveOperationException {
		if (!added.containsKey(event)) return;
		int dot = event.lastIndexOf('.');
		Class<?> type = ((Object[]) get(get(findClass(event.substring(0, dot)), event.substring(dot + 1)), "handlers")).getClass().getComponentType();
		for (Method method : type.getMethods()) {
			if (!Modifier.isAbstract(method.getModifiers())) continue;
			method.setAccessible(true);
			for (Object listener : added.get(event)) {
				try {
					method.invoke(listener, arguments);
				} catch (InvocationTargetException e) {
					System.out.println("[Injector] A listener of " + event.substring(event.lastIndexOf('/') + 1) + " failed");
					e.getCause().printStackTrace();
				}
			}
		}
	}

	interface Action {
		void run() throws ReflectiveOperationException;
	}

	public static void attempt(Action action) {
		try {
			action.run();
		} catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
			System.out.println("[Injector] Part of the mod may not work until the world is opened again: " + e);
			e.printStackTrace();
		}
	}
}
