package modinjector;

import java.lang.invoke.MethodHandles;

import static modinjector.Natives.trustedLookup;

/** What the injector works in. The class itself is also the lock of everything that changes loaded classes. */
final class Environment {

	/** The class loader of the game and mods, KnotClassLoader. */
	static final ClassLoader classLoader = Environment.class.getClassLoader();
	/** A Lookup without access checks, also for JDK internals. */
	static final MethodHandles.Lookup trusted = trustedLookup();
}
