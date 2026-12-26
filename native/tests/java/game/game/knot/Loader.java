package game.knot;

/** The injector finds the class loader of Fabric by "knot" in the name of its class. */
public class Loader extends ClassLoader {

	public Loader(ClassLoader parent) {
		super(parent);
	}
}
