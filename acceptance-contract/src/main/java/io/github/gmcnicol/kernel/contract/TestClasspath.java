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
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.jar.JarFile;
import java.util.regex.Pattern;

/** Ordered Surefire/Failsafe application classpath, not Maven's own JVM or its provider realm. */
final class TestClasspath {
    static String fingerprint() throws IOException {
        String digest = measure();
        Path directory = Path.of("target/kernel-conformance/classpath", System.getProperty("kernel.conformance.runId"));
        Files.writeString(Files.createTempFile(Files.createDirectories(directory), "jvm-", ".sha256"), digest);
        return digest;
    }

    static String measure() throws IOException {
        String path = System.getProperty("java.class.path");
        if (!path.equals(System.getProperty("surefire.test.class.path"))) {
            throw new IOException("Inconsistent test JVM classpath");
        }
        var files = new ArrayList<Path>();
        for (String element : path.split(Pattern.quote(File.pathSeparator))) files.add(Path.of(element).toRealPath());
        verifyLaunch(files);
        var entries = new StringBuilder();
        for (Path file : files) {
            // The listener independently fingerprints both output trees in the same transcript.
            entries.append(file).append('\0');
            if (!Files.isDirectory(file)) {
                var hash = sha256();
                try (var in = Files.newInputStream(file)) {
                    in.transferTo(new DigestOutputStream(OutputStream.nullOutputStream(), hash));
                }
                entries.append(HexFormat.of().formatHex(hash.digest()));
            }
            entries.append('\n');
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
            String manifest = jar.getManifest().getMainAttributes().getValue("Class-Path");
            var actual = new ArrayList<Path>();
            for (String entry : manifest.split(" +")) actual.add(Path.of(booter.toUri().resolve(entry)).toRealPath());
            if (Collections.indexOfSubList(actual, files) < 0) throw new IOException("Unmatched test JVM launch classpath");
        }
    }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
}
