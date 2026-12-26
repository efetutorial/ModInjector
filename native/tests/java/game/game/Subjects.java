package game;

import java.util.List;

/**
 * Classes the tests change. javac does not compile a subclass of a final class, so there are pairs of the same length:
 * a subclass is compiled for Open..., and then the tests replace the name with Shut... in its bytes.
 */
public class Subjects {

	public static class OpenFinal {}
	public static final class ShutFinal {}
	public static class OpenFinalChild extends OpenFinal {}

	public static class OpenSealed { public OpenSealed() {} }
	public static sealed class ShutSealed permits Permitted { ShutSealed(int unused) {} private ShutSealed() {} }
	public static final class Permitted extends ShutSealed { Permitted() { super(0); } }
	public static class OpenSealedChild extends OpenSealed {}

	public enum Color { RED }

	public static class Fields {
		public static final int CONSTANT = 12345;
		public static final transient List<String> GENERIC = List.of();
		private final String name = String.valueOf("name");
		public volatile long counter;
	}

	public static class Values {
		public static final Object STATIC = new Object();
		public final boolean z = Boolean.parseBoolean("false");
		public final byte b = Byte.parseByte("0");
		public final char c = String.valueOf("a").charAt(0);
		public final short s = Short.parseShort("0");
		public final int i = Integer.parseInt("0");
		public final long j = Long.parseLong("0");
		public final float f = Float.parseFloat("0");
		public final double d = Double.parseDouble("0");
		public final String text = String.valueOf("old");
	}

	public record Point(int x) {}

	public interface Named { default String title() { return "default"; } }
	public static class Parent implements Named { public String name() { return "parent"; } }
	public static class Child extends Parent {}
	public static class LateChild extends Child {}
	public static class Holder extends Parent { public String name() { return "patched"; } }

	public static class Redefined { public static String text() { return "before"; } }
	public static class Watched { public static String text() { return "before"; } public static int marker_field; }
	public static class LateWatched { public static String text() { return "before" + Watched.marker_field; } }

	public static class Hot {
		public static int value = 1;
		public static int read(int count) {
			int sum = 0;
			for (int i = 0; i < count; i++) sum += value;
			return sum;
		}
	}
}
