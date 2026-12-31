package io.github.gmcnicol.kernel.contract;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.jar.JarFile;
import java.util.regex.Pattern;

/** Ordered Surefire/Failsafe application classpath, not Maven's own JVM or its provider realm. */
final class TestClasspath {
    static String fingerprint() throws IOException {
        Path directory = Path.of("target/kernel-conformance/classpath", System.getProperty("kernel.conformance.runId"));
        // JUnit can swallow listener failures; leave an invalid digest rather than silently dropping a fork.
        Path proof = Files.createTempFile(Files.createDirectories(directory), "jvm-", ".sha256");
        String digest = measure();
        Files.writeString(proof, digest);
        return digest;
    }

    static String measure() throws IOException {
        String classpath = System.getProperty("java.class.path");
        if (!classpath.equals(System.getProperty("surefire.test.class.path"))) {
            throw new IOException("Inconsistent test JVM classpath");
        }
        var files = new ArrayList<Path>();
        for (String element : classpath.split(Pattern.quote(File.pathSeparator))) files.add(Path.of(element).toRealPath());
        verifyLaunch(files);
        var entries = new StringBuilder();
        for (Path file : files) {
            entries.append(file).append('\0');
            var hash = sha256();
            if (Files.isDirectory(file)) {
                // Include non-contract forks too. Match ContractProof.fingerprint's output-tree format.
                try (var paths = Files.walk(file)) {
                    for (Path path : paths.filter(Files::isRegularFile).sorted().toList()) {
                        hash.update(file.relativize(path).toString().getBytes(UTF_8));
                        hash.update((byte) 0);
                        hash.update(sha256().digest(Files.readAllBytes(path)));
                    }
                }
            } else {
                try (var in = Files.newInputStream(file)) {
                    in.transferTo(new DigestOutputStream(OutputStream.nullOutputStream(), hash));
                }
            }
            entries.append(HexFormat.of().formatHex(hash.digest())).append('\n');
        }
        return HexFormat.of().formatHex(sha256().digest(entries.toString().getBytes(UTF_8)));
    }

    // Surefire rewrites java.class.path. Check the actual fork's manifest, which also includes its provider.
    private static void verifyLaunch(List<Path> files) throws IOException {
        var args = List.of(ProcessHandle.current().info().arguments().orElseThrow());
        int launch = args.indexOf("-jar");
        if (launch < 0) throw new IOException("Require a forked Surefire/Failsafe manifest classpath");
        Path booter = Path.of(args.get(launch + 1));
        try (var jar = new JarFile(booter.toFile(), false)) {
            var attributes = jar.getManifest().getMainAttributes();
            String manifest = attributes.getValue("Class-Path");
            if (!"org.apache.maven.surefire.booter.ForkedBooter".equals(attributes.getValue("Main-Class"))
                    || manifest == null) throw new IOException("Unsupported test JVM launcher");
            var actual = new ArrayList<Path>();
            for (String entry : manifest.split(" +")) actual.add(Path.of(booter.toUri().resolve(entry)).toRealPath());
            verifyEntries(actual, files);
        }
    }

    // Standard Maven Surefire/Failsafe JUnit Platform layout. A matching sublist alone permits shadowing.
    private static void verifyEntries(List<Path> actual, List<Path> files) throws IOException {
        if (actual.isEmpty() || actual.getFirst().getNameCount() < 7) throw new IOException("Invalid test JVM launch classpath");
        Path version = actual.getFirst().getParent();
        Path group = version.getParent().getParent();
        if (!group.endsWith("org/apache/maven/surefire")) throw new IOException("Unsupported test JVM provider");
        var expected = new ArrayList<Path>();
        for (String id : List.of("surefire-booter", "surefire-api", "surefire-extensions-spi", "surefire-shared-utils",
                "surefire-logger-api", "surefire-junit-platform", "common-java5")) {
            if (id.equals("surefire-junit-platform")) expected.addAll(files);
            expected.add(group.resolve(id).resolve(version.getFileName()).resolve(id + "-" + version.getFileName() + ".jar"));
        }
        // Surefire supplies the engine when the test module declares only the Jupiter API.
        if (actual.size() == expected.size() + 1) {
            for (Path file : files) {
                if (file.getNameCount() < 6) continue;
                Path parent = file.getParent();
                if (!parent.getParent().endsWith("org/junit/jupiter/junit-jupiter-api")) continue;
                String v = parent.getFileName().toString();
                expected.add(parent.resolve("../../junit-jupiter-engine/" + v + "/junit-jupiter-engine-" + v + ".jar").normalize());
            }
        }
        if (!actual.equals(expected)) throw new IOException("Unmatched test JVM launch classpath");
        for (Path file : actual) {
            if (Files.isDirectory(file)) continue;
            try (var jar = new JarFile(file.toFile(), false)) {
                if (jar.getManifest() == null) continue;
                String path = jar.getManifest().getMainAttributes().getValue("Class-Path");
                if (path == null) continue;
                for (String entry : path.split(" +")) {
                    if (!entry.matches("[a-zA-Z0-9._+-]+\\.jar") || !Files.notExists(file.resolveSibling(entry))) {
                        throw new IOException("Implicit test JVM manifest classpath");
                    }
                }
            }
        }
    }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
}
