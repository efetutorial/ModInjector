package modinjector;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.regex.Pattern;

import net.fabricmc.loader.impl.discovery.ModCandidateImpl;

import static modinjector.ClassTools.findClass;
import static modinjector.EventReplay.attempt;
import static modinjector.Game.get;
import static modinjector.Game.invoke;

/** Reloads resources in the background: unlike F3 + T, the game stays on the screen. */
public final class ResourceReload {

	/** What the game reads only once. {@link Assets} is enough for everything else. */
	private static final Pattern PREPARED = Pattern.compile(
			"assets/[^/]+/(sounds\\.json|(atlases|blockstates|equipment|font|items|models"
			+ "|particles|post_effect|shaders|waypoint_style)/.+"
			+ "|textures/(block|item|gui/sprites|particle|painting|mob_effect|map/decorations|trims)/.+)");

	public static void run(Map<ModCandidateImpl, Map<String, byte[]>> mods, boolean hasNewEntries) throws ReflectiveOperationException {
		boolean hasData = false, hasAssets = hasNewEntries;
		for (Map<String, byte[]> files : mods.values()) {
			for (String name : files.keySet()) {
				hasData |= name.startsWith("data/") && !name.endsWith("/");
				hasAssets |= PREPARED.matcher(name).matches();
			}
		}
		Object client = Game.client(), server = Game.server();
		if (hasData && server != null) ((Executor) server).execute(() -> attempt(() -> reloadData(server)));
		if (hasAssets && client != null) ((Executor) client).execute(() -> attempt(() -> reloadAssets(client)));
	}

	private static void reloadData(Object server) throws ReflectiveOperationException {
		Object packs = invoke(server, "getPackRepository");
		invoke(packs, "reload");
		Collection<?> selected = new ArrayList<>((Collection<?>) invoke(packs, "getSelectedIds"));
		// on the server thread this method blocks until the end, so it is called from another one
		CompletableFuture.supplyAsync(() -> {
			try {
				return (CompletableFuture<?>) invoke(server, "reloadResources", selected);
			} catch (ReflectiveOperationException e) {
				throw new IllegalStateException(e);
			}
		}).thenCompose(future -> future).whenComplete((result, e) -> report("Recipes, tags and loot tables", e));
	}

	private static void reloadAssets(Object client) throws ReflectiveOperationException {
		if (findClass("net/minecraft/client/gui/screens/LoadingOverlay").isInstance(invoke(get(client, "gui"), "overlay"))) {
			invoke(client, "reloadResourcePacks"); // the game is already reloading, it will do this once more
			return;
		}
		Object packs = get(client, "resourcePackRepository");
		invoke(packs, "reload");
		List<?> opened = (List<?>) invoke(packs, "openAllSelected");
		Executor background = (Executor) invoke(invoke(findClass("net/minecraft/util/Util"), "backgroundExecutor"), "forName", "resourceLoad");
		Object reload = invoke(get(client, "resourceManager"), "createReload",
				background, client, get(client.getClass(), "RESOURCE_RELOAD_INITIAL_TASK"), opened);
		((CompletableFuture<?>) invoke(reload, "done")).whenCompleteAsync((result, e) -> {
			if (e == null) attempt(() -> invoke(get(client, "levelExtractor"), "allChanged"));
			report("Models, textures and sounds", e);
		}, (Executor) client);
	}

	private static void report(String what, Throwable e) {
		System.out.println("[Injector] " + what + (e == null ? " are ready" : " are not loaded, press F3 + T"));
		if (e != null) e.printStackTrace();
	}
}
