package game;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Stands for the game: loads the library the same way as an injector does and waits for modinjector.Injector. */
public class Main {

	public static final CountDownLatch finished = new CountDownLatch(1);
	public static volatile Throwable error;

	public static void main(String[] args) throws Exception {
		Thread.currentThread().setContextClassLoader(new game.knot.Loader(Main.class.getClassLoader()));
		System.load(args[0]);
		boolean isFinished = finished.await(150, TimeUnit.SECONDS); // less than the timeout of CTest, to print a message
		if (!isFinished) System.err.println("The library did not start the tests or they hang");
		if (error != null) error.printStackTrace();
		System.exit(isFinished && error == null ? 0 : 1);
	}
}
