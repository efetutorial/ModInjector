import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Writes classes of the injector and a whole mod to a C++ header. CMake runs it, see CMakeLists.txt. */
public class Pack {

    public static void main(String[] args) throws IOException {
        if (args.length != 3) throw new IllegalArgumentException("Usage: java Pack.java <core jar> <mod jar> <output header>");
        try (ZipFile mod = new ZipFile(args[1])) {
            if (mod.getEntry("fabric.mod.json") == null) throw new IOException(args[1] + " is not a Fabric mod: there is no fabric.mod.json");
        }

        try (ZipFile core = new ZipFile(args[0]); PrintWriter out = new PrintWriter(Files.newBufferedWriter(Path.of(args[2])))) {
            out.println("#pragma once\n\n#include <cstddef>\n\nstruct Embedded { const unsigned long long *data; size_t size; };\n");
            List<String> classes = new ArrayList<>();
            for (ZipEntry entry : (Iterable<ZipEntry>) () -> core.stream().map(ZipEntry.class::cast).iterator()) {
                if (entry.getName().endsWith(".class")) classes.add(write(out, "class" + classes.size(), core.getInputStream(entry).readAllBytes()));
            }
            out.println("static const Embedded embeddedClasses[] = {" + String.join(", ", classes) + "};");
            out.println("static const Embedded embeddedMod = " + write(out, "mod", Files.readAllBytes(Path.of(args[1]))) + ";");
        }
    }

    /** Eight bytes in one number: compilers read this many times faster than separate bytes. */
    private static String write(PrintWriter out, String name, byte[] data) {
        out.print("static const unsigned long long " + name + "[] = {");
        for (int i = 0; i < data.length; i += 8) {
            long word = 0;
            for (int j = 0; j < 8 && i + j < data.length; j++) word |= (data[i + j] & 0xFFL) << 8 * j;
            out.print((i % 64 == 0 ? "\n0x" : "0x") + Long.toHexString(word) + "ULL,");
        }
        out.println("\n};");
        return "{" + name + ", " + data.length + "}";
    }
}
