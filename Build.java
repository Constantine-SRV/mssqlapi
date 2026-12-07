import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.jar.*;
import java.util.stream.*;
import javax.tools.*;

/**
 * Builds build/mssqlapi.jar without javac.exe / jar.exe.
 * Run from the project root:  java Build.java
 * Needs a Java 17+ runtime that contains the jdk.compiler module (a JDK, or the IDE's bundled runtime).
 */
public class Build {
    public static void main(String[] args) throws Exception {
        Path root = Path.of("").toAbsolutePath();
        Path src = root.resolve("src"), classes = root.resolve("build/classes");
        Path manifest = root.resolve("resources/META-INF/MANIFEST.MF"), jar = root.resolve("build/mssqlapi.jar");

        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        if (javac == null) fail("No Java compiler in this runtime (" + System.getProperty("java.home") + ")");

        deleteTree(root.resolve("build"));
        Files.createDirectories(classes);
        List<String> sources;
        try (var s = Files.walk(src)) {
            sources = s.filter(p -> p.toString().endsWith(".java")).map(Path::toString).sorted().collect(Collectors.toList());
        }
        var cmd = new ArrayList<>(List.of("--release", "17", "-encoding", "UTF-8", "-d", classes.toString()));
        cmd.addAll(sources);
        System.out.println("Compiling " + sources.size() + " files with " + System.getProperty("java.home"));
        if (javac.run(null, null, null, cmd.toArray(String[]::new)) != 0) fail("Compilation failed");

        Manifest mf;
        try (var in = Files.newInputStream(manifest)) { mf = new Manifest(in); }
        try (var out = new JarOutputStream(Files.newOutputStream(jar), mf); var s = Files.walk(classes)) {
            for (Path p : s.filter(Files::isRegularFile).sorted().collect(Collectors.toList())) {
                out.putNextEntry(new JarEntry(classes.relativize(p).toString().replace('\\', '/')));
                Files.copy(p, out);
                out.closeEntry();
            }
        }
        deleteTree(classes);
        System.out.println("Built " + jar);
    }

    static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (var s = Files.walk(dir)) {
            for (Path p : s.sorted(Comparator.reverseOrder()).collect(Collectors.toList())) Files.delete(p);
        }
    }

    static void fail(String msg) { System.err.println(msg); System.exit(1); }
}
