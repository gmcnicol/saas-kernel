package io.github.gmcnicol.taxi;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.apache.maven.plugin.MojoFailureException;
import org.w3c.dom.Element;
import org.xml.sax.SAXException;

/** Reconcile approved bytecode, Maven test reports and the fork's ordered Jupiter event digest. */
final class ContractProof {
    /** Report-only compatibility seam for the original fixture. Never used for an enabled build. */
    static void verify(Path library, Path tests, Path build, Instant start, Set<String> required)
            throws IOException, MojoFailureException {
        reports(ContractCases.expected(library, tests, build, required, "", Map.of()), build, start, null);
    }

    static int verify(Path library, Path tests, Path build, Instant start, Set<String> required, String runId)
            throws IOException, MojoFailureException {
        return verifiedCases(library, tests, build, start, required, runId, "").size();
    }

    static java.util.List<String> verifiedCases(Path library, Path tests, Path build, Instant start, Set<String> required, String runId,
            String mappings) throws IOException, MojoFailureException {
        return verifiedCases(library, tests, build, start, required, runId, mappings, null, null, new Properties());
    }

    static List<String> verifiedCases(Path library, Path tests, Path build, Instant start, Set<String> required, String runId,
            String mappings, ApplicationChecks application, Properties index, Properties report)
            throws IOException, MojoFailureException {
        if (runId == null || !runId.matches("[a-zA-Z0-9_-]+")) {
            throw new MojoFailureException("SK009: generate a fresh conformance run ID before testing");
        }
        try {
            var operations = application == null ? Map.<String, List<OperationProof.Required>>of()
                    : OperationProof.required(application, index, report);
            var exact = new java.util.TreeMap<String, String>();
            if ("2".equals(report.getProperty("profile.schema"))) {
                for (String key : index.stringPropertyNames()) {
                    if (!key.startsWith("action.")) continue;
                    var action = index.getProperty(key).split("\\|");
                    exact.put(action[0], action[1] + "|" + report.getProperty("profile.events." + action[0])
                            + "|caller-exact|transaction,actor,rollback,commit,receipts,replay,conflict,queued-isolation,erasure");
                }
            }
            var expected = ContractCases.expected(library, tests, build, required, mappings, operations,
                    exact.isEmpty() ? "" : exact.toString(), report.getProperty("boot.start-class"));
            String sites = operations.values().stream().flatMap(List::stream).map(OperationProof.Required::site)
                    .collect(java.util.stream.Collectors.joining("; "));
            String context = sites.isEmpty() ? "" : " for " + sites;
            Map<String, StringBuilder> events;
            try {
                events = reports(expected, build, start, runId);
            } catch (MojoFailureException invalid) {
                throw new MojoFailureException(invalid.getMessage() + context + "; rerun the required contracts");
            }
            Path directory = build.resolve("kernel-conformance/proof").resolve(runId);
            if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
                throw new MojoFailureException("SK009: run the Kernel contract listener in this invocation" + context);
            }
            try (var files = Files.list(directory)) {
                if (files.count() != expected.size()) {
                    throw new MojoFailureException("SK009: incomplete or duplicate Kernel proof; run each contract suite once" + context);
                }
            }
            // Same framing as ContractListener. The test JVM cannot choose which outcomes are expected.
            String inputs = "SK009-v1\n" + runId + "\n" + build.toRealPath() + "\n" + fingerprint(build.resolve("classes"))
                    + "\n" + fingerprint(tests) + "\n" + fingerprint(library) + "\n";
            if (report.containsKey("test-classpath")) inputs += report.getProperty("test-classpath") + "\n";
            if (report.containsKey("profile.approval"))
                inputs += report.getProperty("profile.approval") + "\n" + report.getProperty("profile.sha256") + "\n";
            for (String test : expected.keySet()) {
                Path file = directory.resolve(test + ".sha256");
                String digest = HexFormat.of().formatHex(sha256().digest((inputs + events.get(test)).getBytes(UTF_8)));
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) != digest.length()
                        || Files.getLastModifiedTime(file).toInstant().isBefore(start) || !digest.equals(Files.readString(file))) {
                    throw new MojoFailureException("SK009: stale or mismatched JUnit evidence; check live registrations and rerun "
                            + test + context);
                }
            }
            exact.forEach((action, evidence) -> report.setProperty("caller-proof." + action, evidence));
            operations.values().forEach(items -> items.forEach(item -> {
                // The listener digest above matched the ordered checkpoints emitted by this dispatch.
                report.setProperty(item.key() + "observed", item.evidence().substring(item.evidence().lastIndexOf('|') + 1));
                report.setProperty(item.key() + "outcome", "passed");
            }));
            return expected.entrySet().stream().flatMap(suite -> suite.getValue().keySet().stream()
                    .map(name -> suite.getKey() + "#" + name)).toList();
        } catch (IOException | RuntimeException e) {
            throw new MojoFailureException("SK009: invalid contract proof; rebuild and run all required suites", e);
        }
    }

    private static Map<String, StringBuilder> reports(Map<String, Map<String, ContractCases.Case>> expected,
            Path build, Instant start, String runId) throws IOException, MojoFailureException {
        var events = new HashMap<String, StringBuilder>();
        for (String directory : Set.of("surefire-reports", "failsafe-reports")) {
            Path reports = build.resolve(directory);
            if (!Files.isDirectory(reports)) continue;
            try (var files = Files.newDirectoryStream(reports, "TEST-*.xml")) {
                for (Path file : files) {
                    if (Files.getLastModifiedTime(file).toInstant().isBefore(start)) continue;
                    Element suite = parse(file);
                    var results = suite.getElementsByTagName("testcase");
                    String test = suite.getAttribute("name");
                    if (runId == null && results.getLength() > 0) test = ((Element) results.item(0)).getAttribute("classname");
                    for (int i = 0; i < results.getLength(); i++) {
                        String name = ((Element) results.item(i)).getAttribute("classname");
                        if (expected.containsKey(name) && !name.equals(test)) {
                            throw new MojoFailureException("SK009: wrong test suite for " + name);
                        }
                    }
                    if (!expected.containsKey(test)) continue;
                    if (events.containsKey(test)) throw new MojoFailureException("SK009: duplicate report for " + test);
                    if (runId != null && (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                            || !file.getFileName().toString().equals("TEST-" + test + ".xml")
                            || !suite.getAttribute("tests").equals(Integer.toString(results.getLength()))
                            || !suite.getAttribute("failures").equals("0") || !suite.getAttribute("errors").equals("0")
                            || !suite.getAttribute("skipped").equals("0") || !current(suite, runId, build))) {
                        throw new MojoFailureException("SK009: require one current passing report for " + test);
                    }
                    events.put(test, check(suite, test, expected.get(test)));
                }
            }
        }
        for (String test : expected.keySet()) {
            if (!events.containsKey(test)) throw new MojoFailureException("SK009: run the missing contract suite " + test);
        }
        return events;
    }

    private static StringBuilder check(Element suite, String test, Map<String, ContractCases.Case> cases)
            throws MojoFailureException {
        var events = new StringBuilder();
        var passed = new HashSet<String>();
        var results = suite.getElementsByTagName("testcase");
        for (int i = 0; i < results.getLength(); i++) {
            var result = (Element) results.item(i);
            String name = result.getAttribute("name");
            var item = cases.get(name);
            if (item == null) {
                if (result.hasAttribute("status") || result.getElementsByTagName("skipped").getLength() != 0
                        || result.getElementsByTagName("failure").getLength() != 0 || result.getElementsByTagName("error").getLength() != 0) {
                    throw new MojoFailureException("SK009: contradictory outcomes in " + test);
                }
                // Implementation-specific tests may coexist with the inherited contract.
                String method = name.split("[\\[(]", 2)[0];
                if (cases.containsKey(method) || cases.containsKey(method + "()[1]")) {
                    throw new MojoFailureException("SK009: unexpected contract case in " + test);
                }
                continue;
            }
            if (result.getParentNode() != suite || result.hasAttribute("status") || !test.equals(result.getAttribute("classname"))
                    || !passed.add(name) || item.previous() != null && !passed.contains(item.previous())) {
                throw new MojoFailureException("SK009: duplicate, reordered or mismatched " + test + "#" + name);
            }
            for (var child = result.getFirstChild(); child != null; child = child.getNextSibling()) {
                if (child instanceof Element && !Set.of("system-out", "system-err").contains(child.getNodeName())) {
                    throw new MojoFailureException("SK009: require a passing " + test + "#" + name);
                }
            }
            events.append(item.events());
        }
        for (String name : cases.keySet()) {
            if (!passed.contains(name)) throw new MojoFailureException("SK009: run missing case " + test + "#" + name);
        }
        return events;
    }

    private static boolean current(Element suite, String runId, Path build) throws IOException {
        var required = Map.of("kernel.conformance.runId", runId, "user.dir", build.toRealPath().getParent().toString());
        var found = new HashSet<String>();
        var properties = suite.getElementsByTagName("property");
        for (int i = 0; i < properties.getLength(); i++) {
            var property = (Element) properties.item(i);
            String key = property.getAttribute("name");
            if (required.containsKey(key) && (!property.getParentNode().getNodeName().equals("properties")
                    || property.getParentNode().getParentNode() != suite || !found.add(key)
                    || !required.get(key).equals(property.getAttribute("value")))) {
                return false;
            }
        }
        return found.size() == required.size();
    }

    private static Element parse(Path report) throws IOException, MojoFailureException {
        try {
            var factory = DocumentBuilderFactory.newDefaultInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            var parser = factory.newDocumentBuilder();
            parser.setErrorHandler(new org.xml.sax.helpers.DefaultHandler());
            var suite = parser.parse(report.toFile()).getDocumentElement();
            if (!suite.getTagName().equals("testsuite")) throw new MojoFailureException("SK009: invalid test suite");
            return suite;
        } catch (ParserConfigurationException | SAXException e) {
            throw new MojoFailureException("SK009: regenerate malformed Maven test reports");
        }
    }

    static String fingerprint(Path root) throws IOException {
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
