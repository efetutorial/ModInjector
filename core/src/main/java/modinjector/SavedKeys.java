package modinjector;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;

import net.fabricmc.loader.impl.FabricLoaderImpl;

import static modinjector.ClassTools.findClass;
import static modinjector.Game.invoke;

/** options.txt forgets keys of mods that are not loaded at startup, so they are kept in a separate file. */
public final class SavedKeys {

	private static final Map<String, Object> keys = new ConcurrentHashMap<>();
	private static Properties saved;

	/** Milliseconds between checks for changed buttons. */
	private static final long SAVE_INTERVAL = 5_000;

	/** Restores the button chosen in one of the previous sessions. */
	public static void add(String name, Object key) throws ReflectiveOperationException {
		if (saved == null) start();
		String button = saved.getProperty(name);
		if (button != null) {
			try {
				invoke(key, "setKey", invoke(findClass("com/mojang/blaze3d/platform/InputConstants"), "getKey", button));
			} catch (IllegalArgumentException e) {
				System.out.println("[Injector] Unknown button " + button + " of " + name);
			}
		}
		invoke(findClass("net/minecraft/client/KeyMapping"), "resetMapping");
		keys.put(name, key);
	}

	private static Path file() {
		return FabricLoaderImpl.INSTANCE.getConfigDir().resolve("modinjector-keys.properties");
	}

	private static void start() {
		saved = new Properties();
		if (Files.exists(file())) {
			try (Reader reader = Files.newBufferedReader(file())) {
				saved.load(reader);
			} catch (IOException | IllegalArgumentException e) {
				System.out.println("[Injector] Can't read " + file() + ": " + e);
			}
		}
		Thread saver = new Thread(() -> {
			while (true) {
				try {
					Thread.sleep(SAVE_INTERVAL);
				} catch (InterruptedException e) {
					return;
				}
				save();
			}
		}, "Key mappings saver");
		saver.setDaemon(true);
		saver.start();
		Runtime.getRuntime().addShutdownHook(new Thread(SavedKeys::save, "Key mappings saver on exit"));
	}

	private static synchronized void save() {
		boolean changed = false;
		try {
			for (Map.Entry<String, Object> key : keys.entrySet()) {
				String button = (String) invoke(key.getValue(), "saveString");
				boolean isDefault = (boolean) invoke(key.getValue(), "isDefault");
				changed |= isDefault ? saved.remove(key.getKey()) != null : !button.equals(saved.put(key.getKey(), button));
			}
			if (!changed) return;
			Files.createDirectories(file().getParent());
			try (Writer writer = Files.newBufferedWriter(file())) {
				saved.store(writer, null);
			}
		} catch (IOException | ReflectiveOperationException e) {
			System.out.println("[Injector] Can't save key mappings: " + e);
		}
	}
}
