package io.github.gmcnicol.taxi;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.jar.JarFile;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import org.apache.maven.plugin.MojoFailureException;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;

/** Compare the final Application, in both directions, with the files used by the test JVM. */
final class PackageCheck {
    private static final String BOOT = "BOOT-INF/classes/";
    private static final String LIB = "BOOT-INF/lib/";

    static void verify(Path jar, Path classes, Map<String, String> libraries, Map<String, String> loader,
                       Properties index, Properties report) throws IOException, MojoFailureException {
        compare(jar, classes, libraries, loader);
        report.setProperty("semantic-index", sha256(classes.resolve(ConformanceMojo.INDEX)));
        for (String key : index.stringPropertyNames()) {
            if (!key.startsWith("source.")) continue;
            String[] source = index.getProperty(key).split("\\|", -1);
            if (source.length != 2 || !source[1].equals(sha256(classes.resolve(source[0])))) {
                throw mismatch("generated Taxi source " + key);
            }
        }
        for (String directory : new String[]{"semantic-pack", "authorisation"}) {
            Path root = classes.resolve(directory);
            report.setProperty(directory + ".manifest", sha256(root.resolve("manifest.properties")));
            String checksum = Files.readString(root.resolve("checksum.sha256")).strip();
            if (!checksum.matches("[a-f0-9]{64}")) throw mismatch(directory + " checksum");
            report.setProperty(directory + ".checksum", checksum);
        }
    }

    static String bootVersion(Path jar, Properties report) throws IOException, MojoFailureException {
        report.setProperty("application", sha256(jar));
        try (var zip = new JarFile(jar.toFile(), false)) {
            if (zip.getManifest() == null) throw mismatch("missing JAR manifest");
            var attributes = zip.getManifest().getMainAttributes();
            String main = attributes.getValue("Main-Class");
            String version = attributes.getValue("Spring-Boot-Version");
            if (attributes.getValue("Class-Path") != null || attributes.getValue("Launcher-Agent-Class") != null
                    || attributes.getValue("Multi-Release") != null) throw mismatch("unsupported manifest classpath");
            if (version == null && zip.stream().noneMatch(e -> e.getName().startsWith("BOOT-INF/"))) return null;
            String start = attributes.getValue("Start-Class");
            if (version == null || !"org.springframework.boot.loader.launch.JarLauncher".equals(main)
                    || !BOOT.equals(attributes.getValue("Spring-Boot-Classes"))
                    || !LIB.equals(attributes.getValue("Spring-Boot-Lib"))
                    || !"BOOT-INF/classpath.idx".equals(attributes.getValue("Spring-Boot-Classpath-Index"))) {
                throw mismatch("unsupported Spring Boot launcher layout");
            }
            if (start == null || !javax.lang.model.SourceVersion.isName(start)) throw mismatch("missing or invalid Start-Class");
            report.setProperty("boot.start-class", start);
            var entry = zip.getJarEntry(BOOT + start.replace('.', '/') + ".class");
            if (entry == null) throw mismatch("missing Start-Class " + start);
            var type = new ClassNode();
            try (var in = zip.getInputStream(entry)) {
                new ClassReader(in).accept(type, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG);
            }
            int required = Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC;
            if (!type.name.equals(start.replace('.', '/')) || type.methods.stream().noneMatch(method ->
                    method.name.equals("main") && method.desc.equals("([Ljava/lang/String;)V")
                    && (method.access & (required | Opcodes.ACC_NATIVE | Opcodes.ACC_ABSTRACT)) == required)) {
                throw mismatch("Start-Class " + start + " must declare public static void main(String[])");
            }
            return version;
        }
    }

    // Boot adds these bytes itself; neither the Application nor its test JVM supplies them.
    static Map<String, String> bootFiles(Path tools, String version, Map<String, String> libraries)
            throws IOException, MojoFailureException {
        var loader = new HashMap<String, String>();
        try (var zip = new ZipFile(tools.toFile())) {
            var mode = zip.getEntry("META-INF/jarmode/spring-boot-jarmode-tools.jar");
            var launcher = zip.getEntry("META-INF/loader/spring-boot-loader.jar");
            if (mode == null || launcher == null) throw mismatch("missing Boot packaging tools");
            String name = "spring-boot-jarmode-tools-" + version + ".jar";
            try (var in = zip.getInputStream(mode)) {
                if (libraries.putIfAbsent(name, sha256(in)) != null) throw mismatch("ambiguous library " + name);
            }
            try (var nested = new ZipInputStream(zip.getInputStream(launcher))) {
                for (ZipEntry entry; (entry = nested.getNextEntry()) != null;) {
                    String file = entry.getName();
                    if (file.endsWith(".class") || file.equals("META-INF/services/java.nio.file.spi.FileSystemProvider")) {
                        if (loader.put(file, sha256(nested)) != null) throw mismatch(file);
                    }
                }
            }
        }
        if (!loader.containsKey("org/springframework/boot/loader/launch/JarLauncher.class")) throw mismatch("Boot loader");
        return loader;
    }

    static void compare(Path jar, Path classes, Map<String, String> libraries, Map<String, String> loader)
            throws IOException, MojoFailureException {
        var remaining = new HashSet<String>();
        try (var files = Files.walk(classes)) {
            files.filter(Files::isRegularFile).forEach(file ->
                    remaining.add(classes.relativize(file).toString().replace('\\', '/')));
        }
        boolean boot = !loader.isEmpty();
        var expected = new LinkedHashMap<>(libraries);
        var launch = new HashMap<>(loader);
        var classpath = new ArrayList<String>();
        String compressed = null;
        try (var zip = new ZipFile(jar.toFile())) {
            var entries = zip.entries();
            var seen = new HashSet<String>();
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                String name = entry.getName();
                if (!seen.add(name)) throw mismatch("duplicate " + name);
                if (entry.isDirectory()) {
                    if (entry.getSize() != 0) throw mismatch("directory contains data " + name);
                    continue;
                }
                if (name.startsWith(LIB)) {
                    String library = name.substring(LIB.length());
                    String hash = expected.remove(library);
                    try (var in = zip.getInputStream(entry)) {
                        check("library " + name, hash, sha256(in));
                    }
                    if (entry.getMethod() != ZipEntry.STORED) compressed = name;
                    classpath.add(library);
                    continue;
                }
                if (launch.containsKey(name)) {
                    try (var in = zip.getInputStream(entry)) { check(name, launch.remove(name), sha256(in)); }
                    continue;
                }
                if (boot && (name.equals("BOOT-INF/classpath.idx") || name.equals("META-INF/BOOT.SF") && entry.getSize() == 0)) continue;
                if (name.equals("META-INF/MANIFEST.MF") || boot && name.equals("BOOT-INF/layers.idx")
                        || name.matches("META-INF/maven/[^/]+/[^/]+/pom\\.(xml|properties)")) {
                    try (var in = zip.getInputStream(entry)) {
                        byte[] magic = in.readNBytes(4);
                        rejectArchive(name, magic);
                        if (isClass(magic)) throw mismatch("class in packaging metadata " + name);
                    }
                    continue;
                }
                if (boot && !name.startsWith(BOOT) && !name.startsWith("META-INF/")) throw mismatch(name);
                String file = boot && name.startsWith(BOOT) ? name.substring(BOOT.length()) : name;
                if (!remaining.remove(file)) throw mismatch("unexpected " + name);
                try (var in = zip.getInputStream(entry)) { check(name, sha256(classes.resolve(file)), sha256(in)); }
            }
            if (!expected.isEmpty()) {
                var missing = expected.firstEntry();
                check("library " + LIB + missing.getKey(), missing.getValue(), null);
            }
            if (!launch.isEmpty()) throw mismatch("missing " + launch.keySet().iterator().next());
            if (compressed != null) throw mismatch("compressed library " + compressed);
            if (boot) {
                var index = zip.getEntry("BOOT-INF/classpath.idx");
                if (index == null || !classpath.equals(new ArrayList<>(libraries.keySet()))) {
                    throw mismatch("missing or reordered library classpath");
                }
                var lines = new StringBuilder();
                for (String library : classpath) lines.append("- \"").append(LIB).append(library).append("\"\n");
                try (var in = zip.getInputStream(index)) {
                    if (!lines.toString().equals(new String(in.readAllBytes(), UTF_8))) throw mismatch(index.getName());
                }
            }
        }
        if (!remaining.isEmpty()) throw mismatch("missing " + remaining.iterator().next());
    }

    static void rejectArchive(String name, byte[] magic) throws MojoFailureException {
        if (name.toLowerCase(java.util.Locale.ROOT).endsWith(".jar") || magic.length == 4
                && magic[0] == 'P' && magic[1] == 'K' && (magic[2] == 3 && magic[3] == 4
                || magic[2] == 5 && magic[3] == 6 || magic[2] == 7 && magic[3] == 8)) {
            throw mismatch("unsupported embedded archive " + name);
        }
    }

    static boolean isClass(byte[] magic) {
        return magic.length == 4 && magic[0] == (byte) 0xca && magic[1] == (byte) 0xfe
                && magic[2] == (byte) 0xba && magic[3] == (byte) 0xbe;
    }

    static void check(String name, String expected, String actual) throws MojoFailureException {
        if (expected == null || !expected.equals(actual)) {
            throw mismatch(name + " expected=" + (expected == null ? "absent" : expected)
                    + " actual=" + (actual == null ? "missing" : actual));
        }
    }

    static MojoFailureException mismatch(String name) {
        return new MojoFailureException("SK008: packaged input differs from tested output: " + name
                + "; clean and rebuild the Application without replacing tested files");
    }

    static String sha256(Path path) throws IOException {
        try (var in = Files.newInputStream(path)) { return sha256(in); }
    }

    static String sha256(InputStream in) throws IOException {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            in.transferTo(new DigestOutputStream(OutputStream.nullOutputStream(), digest));
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
