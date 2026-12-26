package modinjector;

import java.nio.charset.StandardCharsets;

/** Stands for the real one: replaces "before" with "after!" in classes that reach it. */
public final class GameRewriter {

	public static volatile boolean isBroken;

	public static byte[] rewrite(byte[] bytes) {
		if (isBroken) throw new IllegalStateException("This exception is a part of the test");
		return replace(bytes, "before", "after!");
	}

	public static byte[] replace(byte[] bytes, String from, String to) {
		if (from.length() != to.length()) throw new IllegalArgumentException("Lengths are stored in the class file");
		String content = new String(bytes, StandardCharsets.ISO_8859_1);
		return content.contains(from) ? content.replace(from, to).getBytes(StandardCharsets.ISO_8859_1) : null;
	}
}
