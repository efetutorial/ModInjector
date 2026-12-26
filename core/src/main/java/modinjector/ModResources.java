package modinjector;

import java.io.ByteArrayInputStream;
import java.lang.reflect.Constructor;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

public class ModResources extends URLStreamHandler {

	public static Constructor<?> urlMemoryConnectionConstructor = null;
	/** All files of mods: Mixin reads classes and the refmap from here, and mods read their own resources. */
	public static final Map<String, byte[]> modResources = new ConcurrentHashMap<>();

	// public class MemoryURLConnection extends URLConnection {
	//    private final byte[] data;
	//
	//    protected MemoryURLConnection(URL url, byte[] data) {
	//        super(url);
	//        this.data = data;
	//    }
	//
	//    @Override
	//    public void connect() {
	//        // The connection is always "open" because the data is in memory
	//    }
	//
	//    @Override
	//    public InputStream getInputStream() {
	//        return new ByteArrayInputStream(data);
	//    }
	//}

	/**
	 * ** Written with the help of Gemini
	 * Generates the class MemoryURLConnection, which allows loading a class
	 * from byte[]
	 *
	 * @return byte[] of the generated class
	 */
	public static byte[] generateMemoryURLConnection() {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);

		// 1. Class header
		// public class MemoryURLConnection extends java.net.URLConnection
		cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC + Opcodes.ACC_SUPER, "MemoryURLConnection", null, "java/net/URLConnection", null);

		// 2. Field: private final byte[] data;
		cw.visitField(Opcodes.ACC_PRIVATE + Opcodes.ACC_FINAL, "data", "[B", null, null).visitEnd();

		// 3. Constructor: public MemoryURLConnection(URL url, byte[] data)
		{
			MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(Ljava/net/URL;[B)V", null, null);
			mv.visitCode();
			mv.visitVarInsn(Opcodes.ALOAD, 0); // this
			mv.visitVarInsn(Opcodes.ALOAD, 1); // url
			mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/net/URLConnection", "<init>", "(Ljava/net/URL;)V", false);

			mv.visitVarInsn(Opcodes.ALOAD, 0); // this
			mv.visitVarInsn(Opcodes.ALOAD, 2); // data
			mv.visitFieldInsn(Opcodes.PUTFIELD, "MemoryURLConnection", "data", "[B");

			mv.visitInsn(Opcodes.RETURN);
			mv.visitMaxs(0, 0); // calculated automatically because of COMPUTE_FRAMES
			mv.visitEnd();
		}

		// 4. Method: public void connect() { }
		{
			MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "connect", "()V", null, null);
			mv.visitCode();
			mv.visitInsn(Opcodes.RETURN);
			mv.visitMaxs(0, 0);
			mv.visitEnd();
		}

		// 5. Method: public InputStream getInputStream()
		{
			MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "getInputStream", "()Ljava/io/InputStream;", null, null);
			mv.visitCode();
			mv.visitTypeInsn(Opcodes.NEW, "java/io/ByteArrayInputStream");
			mv.visitInsn(Opcodes.DUP);
			mv.visitVarInsn(Opcodes.ALOAD, 0); // this
			mv.visitFieldInsn(Opcodes.GETFIELD, "MemoryURLConnection", "data", "[B");
			mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/io/ByteArrayInputStream", "<init>", "([B)V", false);
			mv.visitInsn(Opcodes.ARETURN);
			mv.visitMaxs(0, 0);
			mv.visitEnd();
		}

		cw.visitEnd();
		return cw.toByteArray();
	}

	@Override
	protected URLConnection openConnection(URL u) {
		String path = u.getPath();

		if (path.startsWith("/")) {
			path = path.substring(1);
		}

		byte[] data = modResources.get(path);

		if (data == null) {
			return null;
		}

		try {
			urlMemoryConnectionConstructor.setAccessible(true);
			Object object = urlMemoryConnectionConstructor.newInstance(u, data);
			return (URLConnection) object;
		} catch (Throwable e) {
			//noinspection CallToPrintStackTrace
			e.printStackTrace();
		}

		return null;
	}
}
