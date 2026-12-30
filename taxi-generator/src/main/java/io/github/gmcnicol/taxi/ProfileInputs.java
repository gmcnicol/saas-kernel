package io.github.gmcnicol.taxi;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Properties;
import org.apache.maven.project.MavenProject;

/** Verify the operator pin in Maven as well as the fork. Never take it from a POM or test JVM. */
record ProfileInputs(String approval, String profile) {
    static ProfileInputs check(MavenProject project, byte[] index, Properties report) {
        String application = project.getGroupId() + ":" + project.getArtifactId();
        String fixture = System.getenv("KERNEL_CONFORMANCE_FIXTURE_SHA256");
        String pin = System.getenv("KERNEL_CONFORMANCE_APPROVAL_SHA256");
        String expected = fixture == null ? pin : fixture;
        String observed = "missing-or-ambiguous";
        try {
            Path directory = Path.of(System.getenv().getOrDefault("KERNEL_CONFORMANCE_REVIEW", ""));
            if (fixture != null && pin != null || expected == null || !expected.matches("[a-f0-9]{64}")
                    || !directory.isAbsolute() || directory.toRealPath().startsWith(project.getBasedir().toPath().toRealPath()))
                throw new IOException();
            try (var entries = Files.list(directory)) {
                if (entries.count() != 2) throw new IOException();
            }
            byte[] approval = read(directory.resolve("approval.properties"));
            observed = PackageCheck.sha256(new ByteArrayInputStream(approval));
            if (!expected.equals(observed)) throw new IOException();
            var review = new Properties();
            review.load(new ByteArrayInputStream(approval));
            String id = review.getProperty("profile", "");
            if (!id.matches("[A-Za-z0-9._-]{1,150}")) throw new IOException();
            application += " profile=" + id;
            expected = project.getGroupId() + ":" + project.getArtifactId();
            observed = review.getProperty("application", "missing");
            if (!expected.equals(observed)) throw new IOException();
            expected = fixture == null ? "application" : "fixture";
            observed = review.getProperty("purpose", "missing");
            if (!expected.equals(observed)) throw new IOException();
            expected = "current-approval";
            observed = "invalid-or-expired";
            var now = Instant.now();
            if (now.isBefore(Instant.parse(review.getProperty("from"))) || !now.isBefore(Instant.parse(review.getProperty("until"))))
                throw new IOException();
            expected = review.getProperty("sha256");
            byte[] bytes = read(directory.resolve("profile.properties"));
            observed = PackageCheck.sha256(new ByteArrayInputStream(bytes));
            if (!observed.equals(expected)) throw new IOException();
            var profile = new Properties();
            profile.load(new ByteArrayInputStream(bytes));
            if (!java.util.Set.of("1", "2").contains(review.getProperty("schema"))
                    || !review.getProperty("schema").equals(profile.getProperty("schema"))) throw new IOException();
            expected = profile.getProperty("index");
            observed = PackageCheck.sha256(new ByteArrayInputStream(index));
            if (!observed.equals(expected)) throw new IOException();
            if (report != null) {
                expected = profile.getProperty("policy");
                observed = report.getProperty("authorisation.checksum");
                if (!report.getProperty("rules").equals(review.getProperty("rules")) || !observed.equals(expected))
                    throw new IOException();
                report.setProperty("profile.id", id);
                report.setProperty("profile.claim", fixture == null ? "application" : "engineering-fixture-only");
                report.setProperty("profile.lifecycle", profile.getProperty("lifecycle"));
                report.setProperty("profile.predecessors", profile.getProperty("predecessors"));
                report.setProperty("profile.schema", profile.getProperty("schema"));
                if ("2".equals(profile.getProperty("schema"))) {
                    for (String key : profile.stringPropertyNames()) {
                        if (key.startsWith("scope.") || key.startsWith("operations.") || key.startsWith("events.")
                                || key.startsWith("history."))
                            report.setProperty("profile." + key, profile.getProperty(key));
                    }
                } else report.setProperty("profile.projection", profile.getProperty("projection"));
                report.setProperty("profile.export", profile.getProperty("export"));
                report.setProperty("profile.erasure", profile.getProperty("erasure"));
                report.setProperty("profile.downstream", profile.getProperty("downstream"));
                report.setProperty("profile.approval", fixture == null ? pin : fixture);
                for (String key : List.of("application", "version", "purpose", "authority", "provenance", "from", "until", "sha256"))
                    report.setProperty("profile." + key, review.getProperty(key));
            }
            return new ProfileInputs(fixture == null ? pin : fixture, review.getProperty("sha256"));
        } catch (IOException | RuntimeException failure) {
            throw new IllegalArgumentException("SK007: " + application + " expected=" + safe(expected) + " observed=" + safe(observed)
                    + "; supply one current independently pinned profile outside the Application and requalify");
        }
    }

    private static String safe(String value) {
        return value != null && value.matches("[A-Za-z0-9._:-]{1,200}") ? value : "missing-or-invalid";
    }

    private static byte[] read(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 1048576) throw new IOException();
        return Files.readAllBytes(file);
    }
}
