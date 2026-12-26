import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Writes classes of the injector and a whole mod to a C++ source file. CMake runs it, see CMakeLists.txt. */
public class Pack {

    public static void main(String[] args) throws IOException {
        if (args.length != 3) throw new IllegalArgumentException("Usage: java Pack.java <core jar> <mod jar> <output file>");
        try (ZipFile mod = new ZipFile(args[1])) {
            if (mod.getEntry("fabric.mod.json") == null) throw new IOException(args[1] + " is not a Fabric mod: there is no fabric.mod.json");
        }

        try (ZipFile core = new ZipFile(args[0]); PrintWriter out = new PrintWriter(Files.newBufferedWriter(Path.of(args[2])))) {
            out.println("module;\n\n#include <cstddef>\n#include <span>\n\nmodule modinjector.embedded;\n");
            List<String> classes = new ArrayList<>();
            for (ZipEntry entry : (Iterable<ZipEntry>) () -> core.stream().map(ZipEntry.class::cast).iterator()) {
                if (entry.getName().endsWith(".class")) classes.add(write(out, "class" + classes.size(), core.getInputStream(entry).readAllBytes()));
            }
            out.println("static constexpr Embedded classes[] = {" + String.join(", ", classes) + "};\nconstinit const std::span<const Embedded> embeddedClasses = classes;");
            out.println("constinit const Embedded embeddedMod = " + write(out, "mod", Files.readAllBytes(Path.of(args[1]))) + ";");
        }
    }

    private static final int BYTES_PER_LINE = 64; // only for readability of the output

    /** Eight bytes in one number: compilers read this many times faster than separate bytes. */
    private static String write(PrintWriter out, String name, byte[] data) {
        out.print("static constexpr unsigned long long " + name + "[] = {");
        for (int i = 0; i < data.length; i += Long.BYTES) {
            long word = 0;
            for (int j = 0; j < Long.BYTES && i + j < data.length; j++) word |= (data[i + j] & 0xFFL) << 8 * j;
            out.print((i % BYTES_PER_LINE == 0 ? "\n0x" : "0x") + Long.toHexString(word) + "ULL,");
        }
        out.println("\n};");
        return "{" + name + ", " + data.length + "}";
    }
}
