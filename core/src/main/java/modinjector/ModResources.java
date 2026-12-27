package modinjector;

import java.io.ByteArrayInputStream;
import java.io.FileNotFoundException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/** Serves files of mods from memory, {@link Injector#start} adds it to the class path of the game. */
public final class ModResources extends URLStreamHandler {

	/** All files of mods: Mixin reads classes and the refmap from here, and mods read their own resources. */
	private static final Map<String, byte[]> modResources = Rollback.map();

	/** Files of the mod that was loaded first win, but services of all mods work together. */
	static void add(String name, byte[] content) {
		if (name.startsWith("META-INF/services/")) modResources.merge(name, content, ModResources::joinLines);
		else modResources.putIfAbsent(name, content);
	}

	private static byte[] joinLines(byte[] first, byte[] second) {
		return (new String(first, StandardCharsets.UTF_8) + "\n" + new String(second, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8);
	}

	@Override
	protected URLConnection openConnection(URL url) throws FileNotFoundException {
		String path = url.getPath();
		byte[] data = modResources.get(path.startsWith("/") ? path.substring(1) : path);
		if (data == null) throw new FileNotFoundException(path);
		return new MemoryConnection(url, data);
	}

	private static final class MemoryConnection extends URLConnection {

		private final byte[] data;

		MemoryConnection(URL url, byte[] data) {
			super(url);
			this.data = data;
		}

		@Override
		public void connect() {
			// the data is already in memory
		}

		@Override
		public InputStream getInputStream() {
			return new ByteArrayInputStream(data);
		}
	}
}
