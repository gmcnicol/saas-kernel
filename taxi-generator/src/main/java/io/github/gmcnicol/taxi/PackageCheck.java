package io.github.gmcnicol.taxi;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Properties;
import java.util.zip.ZipFile;
import org.apache.maven.plugin.MojoFailureException;

/** Compare the final Application, in both directions, with the files used by the test JVM. */
final class PackageCheck {
    private static final String BOOT = "BOOT-INF/classes/";
    private static final String LIB = "BOOT-INF/lib/";

    static void verify(Path jar, Path classes, Path runtime, Properties index, Properties report)
            throws IOException, MojoFailureException {
        report.setProperty("application", sha256(jar));
        compare(jar, classes, runtime);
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

    static void compare(Path jar, Path classes, Path runtime) throws IOException, MojoFailureException {
        var remaining = new HashSet<String>();
        try (var files = Files.walk(classes)) {
            files.filter(Files::isRegularFile).forEach(file ->
                    remaining.add(classes.relativize(file).toString().replace('\\', '/')));
        }
        boolean foundRuntime = false;
        try (var zip = new ZipFile(jar.toFile())) {
            boolean boot = zip.stream().anyMatch(entry -> entry.getName().startsWith(BOOT));
            var entries = zip.entries();
            var seen = new HashSet<String>();
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                if (entry.isDirectory()) continue;
                String name = entry.getName();
                if (!seen.add(name)) throw mismatch(name);
                if (boot && name.startsWith(LIB)) {
                    String library = name.substring(LIB.length());
                    if (library.startsWith("junit-") || library.startsWith("assertj-")) throw mismatch(name);
                    if (!library.startsWith("saas-kernel-")) continue;
                    if (foundRuntime || !library.equals(runtime.getFileName().toString())) throw mismatch(name);
                    try (var in = zip.getInputStream(entry)) {
                        if (!sha256(in).equals(sha256(runtime))) throw mismatch(name);
                    }
                    foundRuntime = true;
                    continue;
                }
                if (boot && (name.startsWith("org/springframework/boot/loader/")
                        || name.equals("BOOT-INF/classpath.idx") || name.equals("BOOT-INF/layers.idx")
                        || name.equals("META-INF/BOOT.SF")
                        || name.equals("META-INF/services/java.nio.file.spi.FileSystemProvider"))) continue;
                if (name.equals("META-INF/MANIFEST.MF") || name.startsWith("META-INF/maven/")) continue;
                if (boot && !name.startsWith(BOOT) && !name.startsWith("META-INF/")) throw mismatch(name);
                String file = name.startsWith(BOOT) ? name.substring(BOOT.length()) : name;
                if (!remaining.remove(file)) throw mismatch(name);
                try (var in = zip.getInputStream(entry)) {
                    if (!sha256(in).equals(sha256(classes.resolve(file)))) throw mismatch(name);
                }
            }
            if (boot && !foundRuntime) throw mismatch("nested Kernel runtime");
        }
        if (!remaining.isEmpty()) throw mismatch(remaining.iterator().next());
    }

    private static MojoFailureException mismatch(String name) {
        return new MojoFailureException("SK008: packaged input differs from tested output: " + name
                + "; clean and rebuild the Application without replacing tested files");
    }

    static String sha256(Path path) throws IOException {
        try (var in = Files.newInputStream(path)) { return sha256(in); }
    }

    private static String sha256(InputStream in) throws IOException {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            in.transferTo(new DigestOutputStream(OutputStream.nullOutputStream(), digest));
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
