package io.github.gmcnicol.kernel.contract;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.annotation.ElementType;
import java.lang.annotation.Target;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.TestPlan;

/** Test JVM half of SK009. Persist only a digest, never display names, output or exception details. */
public final class ContractListener implements TestExecutionListener {
    @Target(ElementType.METHOD)
    @interface Cases { String[] value(); }

    private static final ThreadLocal<String> OPERATIONS = new ThreadLocal<>();

    static void observedOperations(String cases) { OPERATIONS.set(cases); }

    private final Map<String, StringBuilder> events = new HashMap<>();
    private static volatile ConformanceProfile profile;

    static ConformanceProfile review() {
        var current = ConformanceProfile.current();
        if (!current.equals(profile)) throw new AssertionError("SK007 review changed during testing; restart with one pinned profile");
        return current;
    }

    private Path pending;
    private String inputs;
    private java.net.URL tests;

    @Override public void testPlanExecutionStarted(TestPlan plan) {
        OPERATIONS.remove();
        inputs = null;
        String run = System.getProperty("kernel.conformance.runId", "");
        if (!run.matches("[a-zA-Z0-9_-]+")) return;
        try {
            Path build = Path.of("target").toRealPath();
            Path directory = Files.createDirectories(build.resolve("kernel-conformance/proof").resolve(run));
            // JUnit logs listener exceptions rather than failing the build. Leave incomplete plans visible.
            pending = Files.createTempFile(directory, "plan-", ".pending");
            events.clear();
            tests = build.resolve("test-classes").toUri().toURL();
            String index = "META-INF/saas-kernel/semantic-index.properties";
            if (!build.resolve("classes").resolve(index).toUri().toURL().equals(getClass().getClassLoader().getResource(index))) {
                throw new IllegalStateException("Test the Application from this module's compiled classes");
            }
            Path library = Path.of(getClass().getProtectionDomain().getCodeSource().getLocation().toURI());
            profile = ConformanceProfile.current();
            inputs = "SK009-v1\n" + run + "\n" + build + "\n" + fingerprint(build.resolve("classes"))
                    + "\n" + fingerprint(build.resolve("test-classes")) + "\n" + fingerprint(library) + "\n"
                    + TestClasspath.fingerprint() + "\n" + profile.binding();
        } catch (IOException | java.net.URISyntaxException e) {
            throw new IllegalStateException("Cannot bind Kernel test evidence", e);
        }
    }

    @Override public void executionStarted(TestIdentifier test) {
        if (inputs != null && test.isTest()) OPERATIONS.remove();
    }

    @Override public void executionSkipped(TestIdentifier test, String reason) { record(test, "SKIPPED"); }

    @Override public void executionFinished(TestIdentifier test, TestExecutionResult result) {
        record(test, result.getStatus().name());
    }

    private synchronized void record(TestIdentifier test, String status) {
        if (inputs == null || !(test.getSource().orElse(null) instanceof MethodSource source)) return;
        Class<?> owner = source.getJavaMethod().getDeclaringClass();
        if (!owner.getPackageName().equals(getClass().getPackageName())) return;
        var id = test.getUniqueIdObject();
        if (!id.getEngineId().orElse("").equals("junit-jupiter") || source.getJavaMethod().getParameterCount() != 0
                || !owner.getProtectionDomain().getCodeSource().equals(getClass().getProtectionDomain().getCodeSource())
                || !tests.equals(source.getJavaClass().getProtectionDomain().getCodeSource().getLocation())) {
            status = "WRONG_ORIGIN";
        }
        var segment = id.getLastSegment();
        String child = segment.getType().equals("dynamic-test") ? segment.getValue() + ":" + test.getDisplayName() : "";
        if (owner == HttpRouteContract.class || owner == StorageLifecycleContract.class && profile.scoped()
                && source.getMethodName().equals("promotesPendingInputAndRetainsOnlyReferencesAfterErasure")) {
            child = OPERATIONS.get();
            OPERATIONS.remove();
        }
        events.computeIfAbsent(source.getClassName(), ignored -> new StringBuilder(inputs))
                .append(source.getClassName()).append('\t').append(owner.getName()).append('#').append(source.getMethodName())
                .append('\t').append(segment.getType()).append('\t').append(child).append('\t').append(status).append('\n');
    }

    @Override public void testPlanExecutionFinished(TestPlan plan) {
        if (inputs == null) return;
        inputs = null;
        try {
            for (var entry : events.entrySet()) {
                var digest = sha256().digest(entry.getValue().toString().getBytes(UTF_8));
                Files.writeString(pending.resolveSibling(entry.getKey() + ".sha256"), HexFormat.of().formatHex(digest),
                        StandardOpenOption.CREATE_NEW);
            }
            Files.delete(pending);
            pending = null;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String fingerprint(Path root) throws IOException {
        var digest = sha256();
        try (var files = Files.walk(root)) {
            for (Path path : files.filter(Files::isRegularFile).sorted().toList()) {
                digest.update(root.relativize(path).toString().getBytes(UTF_8));
                digest.update((byte) 0);
                digest.update(sha256().digest(Files.readAllBytes(path)));
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }
}
