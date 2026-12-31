package io.github.gmcnicol.kernel.contract;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Properties;
import java.util.Set;

/** The operator selects one external review, never a resource on the Application classpath. */
record ConformanceProfile(Properties pins, String binding) {
    private static final Set<String> APPROVAL = Set.of("schema", "application", "profile", "version", "rules",
            "sha256", "authority", "provenance", "purpose", "from", "until");
    private static final Set<String> FIELDS = Set.of("schema", "application", "profile", "version", "rules", "projection",
            "index", "policy", "catalogue", "lifecycle", "receipts", "export", "erasure", "downstream", "exceptions",
            "migrations", "cutover", "predecessors", "scope", "routes");

    static ConformanceProfile current() {
        String fixture = System.getenv("KERNEL_CONFORMANCE_FIXTURE_SHA256");
        String approval = System.getenv("KERNEL_CONFORMANCE_APPROVAL_SHA256");
        return load(Path.of(System.getenv().getOrDefault("KERNEL_CONFORMANCE_REVIEW", "")),
                fixture == null ? approval : approval == null ? fixture : null,
                fixture == null ? "application" : "fixture", Instant.now());
    }

    static ConformanceProfile load(Path root, String pin, String purpose, Instant now) {
        String context = "approval";
        try {
            if (pin == null || !pin.matches("[0-9a-f]{64}") || !root.isAbsolute()
                    || root.toRealPath().startsWith(Path.of("").toRealPath())) throw new IllegalArgumentException();
            try (var entries = Files.list(root)) {
                if (entries.count() != 2) throw new IllegalArgumentException();
            }
            byte[] approval = read(root.resolve("approval.properties"));
            match(context, pin, hash(approval));
            Properties a = parse(approval);
            if (!a.stringPropertyNames().equals(APPROVAL)) throw new IllegalArgumentException();
            for (String key : List.of("application", "profile", "authority", "provenance")) {
                if (!a.getProperty(key).matches("[A-Za-z0-9._:-]{1,200}")) throw new IllegalArgumentException();
            }
            context = a.getProperty("application") + " profile=" + a.getProperty("profile") + " approval=" + pin;
            boolean scoped = "2".equals(a.getProperty("schema"));
            if (!scoped) match(context + " schema", "1", a.getProperty("schema"));
            match(context + " purpose", purpose, a.getProperty("purpose"));
            match(context + " rules", "SK001-SK009/0.4.1", a.getProperty("rules"));
            if (!a.getProperty("version").matches("1\\.(0|[1-9][0-9]*)")) throw invalid(context, "version 1.x", "unsupported");
            if (now.isBefore(Instant.parse(a.getProperty("from"))) || !now.isBefore(Instant.parse(a.getProperty("until"))))
                throw invalid(context, "current approval", "outside validity");
            byte[] profile = read(root.resolve("profile.properties"));
            String digest = hash(profile);
            match(context + " bytes", a.getProperty("sha256"), digest);
            Properties p = parse(profile);
            for (String key : List.of("schema", "application", "profile", "version", "rules"))
                match(context + " " + key, a.getProperty(key), p.getProperty(key));
            match(context, "postgres18-replay-rls-v1", p.getProperty("catalogue"));
            match(context, "pending-promote-discard-cascade", p.getProperty("lifecycle"));
            match(context, "references-only", p.getProperty("receipts"));
            match(context, "storage-only", p.getProperty("export"));
            match(context, "storage-only", p.getProperty("erasure"));
            match(context, "not-qualified", p.getProperty("downstream"));
            match(context, "none", p.getProperty("exceptions"));
            var fields = new HashSet<>(FIELDS);
            if (scoped) fields.removeAll(List.of("scope", "projection"));
            if (!p.stringPropertyNames().containsAll(fields) || !p.getProperty("index").matches("[0-9a-f]{64}")
                    || !p.getProperty("policy").matches("[0-9a-f]{64}") || !scoped && p.getProperty("scope").split(",", -1).length != 6)
                throw new IllegalArgumentException();
            var versions = List.of(p.getProperty("migrations").split(",", -1));
            var prior = List.of(p.getProperty("predecessors").split(",", -1));
            if (scoped) {
                match(context + " cutover", "none", p.getProperty("cutover"));
                if (!versions.getFirst().equals("1") || !(versions.size() == 1 ? prior.equals(List.of("none"))
                        : prior.equals(versions.subList(0, versions.size() - 1)))) throw new IllegalArgumentException();
                for (String version : versions.subList(0, versions.size() - 1)) {
                    if (!p.getProperty("history." + version, "").matches("[0-9a-f]{64}( [0-9a-f]{64}){2}"))
                        throw invalid(context, "pinned history for V" + version, "missing-or-invalid");
                }
                var relations = new HashSet<String>();
                var additional = new java.util.HashMap<String, String>();
                for (String key : p.stringPropertyNames()) {
                    if (!key.startsWith("scope.")) continue;
                    String[] scope = p.getProperty(key).split(",", -1);
                    if (scope.length < 4 || scope.length % 2 != 0 || !relations.add(scope[0]) || !relations.add(scope[1]))
                        throw new IllegalArgumentException();
                    for (int i = 0; i < scope.length; i++) {
                        if (i >= 5 && i % 2 == 1) {
                            StorageLifecycleContract.Access.valueOf(scope[i]);
                            String previous = additional.put(scope[i - 1], scope[i]);
                            if (previous != null && !previous.equals(scope[i])) throw new IllegalArgumentException();
                        } else if (!scope[i].matches("[a-z][a-z0-9_]{0,62}")) throw new IllegalArgumentException();
                    }
                }
                if (relations.isEmpty() || !java.util.Collections.disjoint(relations, additional.keySet()))
                    throw new IllegalArgumentException();
            } else if (versions.indexOf(p.getProperty("cutover")) < 1 || new HashSet<>(prior).size() != prior.size()
                    || !versions.subList(0, versions.size() - 1).containsAll(prior)) throw new IllegalArgumentException();
            int last = 0;
            for (String v : versions) {
                if (!v.matches("[1-9][0-9]*") || Integer.parseInt(v) <= last || !p.getProperty(v, "").matches(
                        "V" + v + "__[a-z0-9_]+\\.sql -?[0-9]+ [0-9a-f]{64}")) throw new IllegalArgumentException();
                last = Integer.parseInt(v);
            }
            // The remaining keys must be exactly the observed Semantic Index Actions (StorageReview).
            for (String key : p.stringPropertyNames())
                if (!fields.contains(key) && !versions.contains(key) && !key.contains(".")) throw new IllegalArgumentException();
            return new ConformanceProfile(p, pin + "\n" + digest + "\n");
        } catch (IOException | RuntimeException malformed) {
            throw invalid(context, "one pinned schema-1 or schema-2 review", "missing, ambiguous or invalid");
        }
    }

    boolean scoped() { return pins.getProperty("schema").equals("2"); }

    String[] scope(String projection) {
        String value = pins.getProperty(scoped() ? "scope." + projection : "scope");
        if (value == null) throw invalid(projection, "reviewed storage scope", "missing");
        return value.split(",", -1);
    }

    List<String> events(io.github.gmcnicol.kernel.application.ActionType<?, ?, ?> action) {
        if (!scoped()) return List.of(action.eventTypes().getFirst().qualifiedName());
        var expected = List.of(pins.getProperty("events." + action.qualifiedName(), "").split(",", -1));
        var allowed = action.eventTypes().stream().map(e -> e.qualifiedName()).toList();
        if (!allowed.containsAll(expected) || !expected.containsAll(allowed))
            throw invalid(action.qualifiedName(), "ordered coverage of each bound Event", "incomplete");
        return expected;
    }

    private static byte[] read(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 1048576) throw new IOException();
        return Files.readAllBytes(file);
    }

    private static Properties parse(byte[] bytes) throws IOException {
        var result = new Properties() {
            @Override public synchronized Object put(Object key, Object value) {
                if (containsKey(key) || value.toString().isBlank()) throw new IllegalArgumentException();
                return super.put(key, value);
            }
        };
        result.load(new ByteArrayInputStream(bytes));
        return result;
    }

    private static void match(String context, String expected, String actual) {
        if (!expected.equals(actual)) throw invalid(context, expected, actual != null && actual.matches("[A-Za-z0-9._:/-]{1,200}")
                ? actual : "missing-or-invalid");
    }

    private static AssertionError invalid(String context, String expected, String observed) {
        return new AssertionError("SK007 " + context + " expected=" + expected + " observed=" + observed
                + "; obtain the current independent review and requalify");
    }

    static String hash(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }
}
