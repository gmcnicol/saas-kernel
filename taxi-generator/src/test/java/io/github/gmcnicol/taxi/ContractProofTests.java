package io.github.gmcnicol.taxi;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.tools.ToolProvider;
import org.apache.maven.plugin.MojoFailureException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ContractProofTests {
    private static final Set<String> REQUIRED = Set.of("BaseContract", "RouteContract");
    private static final String EVENTS = """
            ConsumerTests\tio.github.gmcnicol.kernel.contract.BaseContract#replay\tmethod\t\tSUCCESSFUL
            ConsumerTests\tio.github.gmcnicol.kernel.contract.RouteContract#access\tdynamic-test\t#1:allow\tSUCCESSFUL
            ConsumerTests\tio.github.gmcnicol.kernel.contract.RouteContract#access\tdynamic-test\t#2:deny\tSUCCESSFUL
            ConsumerTests\tio.github.gmcnicol.kernel.contract.RouteContract#access\ttest-factory\t\tSUCCESSFUL
            """;
    private String xml = """
            <testsuite name="ConsumerTests" tests="3" failures="0" errors="0" skipped="0">
              <properties>
                <property name="kernel.conformance.runId" value="current"/>
                <property name="user.dir" value="%s"/>
              </properties>
              <testcase classname="ConsumerTests" name="replay"/>
              <testcase classname="ConsumerTests" name="access()[1]"/>
              <testcase classname="ConsumerTests" name="access()[2]"/>
            </testsuite>
            """;

    @TempDir Path work;
    private Path library, build, tests, report, evidence;
    private final Instant start = Instant.now().minusSeconds(2);

    private void fixture(String extra) throws Exception {
        library = work.resolve("library");
        build = Files.createDirectory(work.resolve("target"));
        Files.createDirectory(build.resolve("classes"));
        tests = build.resolve("test-classes");
        Path api = Files.writeString(work.resolve("RouteContract.java"), """
                package io.github.gmcnicol.kernel.contract;
                import org.junit.jupiter.api.*;
                class ContractListener { @interface Cases { String[] value(); } }
                interface BaseContract { @Test default void replay() {} }
                public interface RouteContract extends BaseContract {
                    @TestFactory @ContractListener.Cases({"allow", "deny"})
                    default java.util.stream.Stream<DynamicTest> access() {
                        return java.util.stream.Stream.of("allow", "deny").map(s -> DynamicTest.dynamicTest(s, () -> {}));
                    }
                }
                """);
        Path http = Files.writeString(work.resolve("HttpRouteContract.java"), """
                package io.github.gmcnicol.kernel.contract;
                public interface HttpRouteContract {
                    @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
                    @interface Covers { String[] value(); }
                    @org.junit.jupiter.api.Test default void checkRoutes() {}
                }
                """);
        var javac = ToolProvider.getSystemJavaCompiler();
        assertEquals(0, javac.run(null, null, null, "-proc:none", "-d", library.toString(), api.toString(), http.toString()));
        Path source = Files.writeString(work.resolve("ConsumerTests.java"), """
                abstract class Adapter implements io.github.gmcnicol.kernel.contract.RouteContract {}
                class ConsumerTests extends Adapter {}
                class Measurement extends ConsumerTests { void measure() {} }
                """ + extra);
        assertEquals(0, javac.run(null, null, null, "-proc:none", "-cp", library.toString(), "-d", tests.toString(), source.toString()));
        report = Files.createDirectory(build.resolve("surefire-reports")).resolve("TEST-ConsumerTests.xml");
        evidence = Files.createDirectories(build.resolve("kernel-conformance/proof/current")).resolve("ConsumerTests.sha256");
        xml = xml.formatted(work.toRealPath());
        Files.writeString(report, xml);
        record(evidence, EVENTS);
    }

    private void record(Path file, String events) throws Exception {
        String transcript = "SK009-v1\ncurrent\n" + build.toRealPath() + "\n" + ContractProof.fingerprint(build.resolve("classes"))
                + "\n" + ContractProof.fingerprint(tests) + "\n" + ContractProof.fingerprint(library) + "\n" + events;
        Files.writeString(file, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(transcript.getBytes(UTF_8))));
    }

    private int verify() throws Exception {
        return ContractProof.verify(library, tests, build, start, REQUIRED, "current");
    }

    private void rejected() {
        assertTrue(assertThrows(MojoFailureException.class, this::verify).getMessage().startsWith("SK009:"));
    }

    @Test void aPassingReportCannotHideAReplacedLiveHandler() throws Exception {
        fixture("""
                @io.github.gmcnicol.kernel.contract.HttpRouteContract.Covers("GET /records")
                class RoutesTests implements io.github.gmcnicol.kernel.contract.HttpRouteContract {}
                """);
        Files.writeString(report.resolveSibling("TEST-RoutesTests.xml"), xml.replace("ConsumerTests", "RoutesTests")
                .replace("tests=\"3\"", "tests=\"1\"").replace("replay", "checkRoutes")
                .replaceAll("(?m)^.*name=\"access.*$", ""));
        var required = Set.of("BaseContract", "RouteContract", "HttpRouteContract", "HTTP:GET /records");
        String mapping = "{GET /records=Records.list()Ljava/lang/String;}";
        String event = "RoutesTests\tio.github.gmcnicol.kernel.contract.HttpRouteContract#checkRoutes\tmethod\t"
                + mapping + "\tSUCCESSFUL\n";
        Path proof = evidence.resolveSibling("RoutesTests.sha256");
        record(proof, event);
        assertEquals(List.of("ConsumerTests#access()[1]", "ConsumerTests#access()[2]", "ConsumerTests#replay",
                "RoutesTests#checkRoutes"), ContractProof.verifiedCases(library, tests, build, start, required, "current", mapping));
        record(proof, event.replace("Records.list", "Alternate.raw"));
        var failure = assertThrows(MojoFailureException.class,
                () -> ContractProof.verifiedCases(library, tests, build, start, required, "current", mapping));
        assertTrue(failure.getMessage().contains("live registrations"));
    }

    @Test void completeNewProofCannotBeReplacedWithTheOldRouteModeBindingOrPolicy() throws Exception {
        fixture("""
                @io.github.gmcnicol.kernel.contract.HttpRouteContract.Covers({"GET /records", "GET /second"})
                class RoutesTests implements io.github.gmcnicol.kernel.contract.HttpRouteContract {}
                """);
        Files.writeString(report.resolveSibling("TEST-RoutesTests.xml"), xml.replace("ConsumerTests", "RoutesTests")
                .replace("tests=\"3\"", "tests=\"1\"").replace("replay", "checkRoutes")
                .replaceAll("(?m)^.*name=\"access.*$", ""));
        var index = new java.util.Properties();
        var app = OperationProofTests.controller(work, index,
                "@GetMapping(\"/second\") Object second() { return kernel.present(null,null,null,null,null); }");
        var result = new java.util.Properties();
        result.setProperty("semantic-pack.checksum", "pack");
        result.setProperty("authorisation.checksum", "policy");
        result.setProperty("operation.0.roles", "readState:fixture");
        result.setProperty("operation.0.target", "records");
        var required = new java.util.HashSet<>(REQUIRED);
        required.add("HttpRouteContract");
        required.addAll(app.protectedRoutes());
        String mapping = app.httpRegistrations().toString();
        var operations = OperationProof.required(app, index, result);
        String first = operations.get("GET /records").getFirst().evidence();
        String second = operations.get("GET /second").getFirst().evidence();
        var proof = evidence.resolveSibling("RoutesTests.sha256");
        String prefix = "RoutesTests\tio.github.gmcnicol.kernel.contract.HttpRouteContract#checkRoutes\tmethod\t" + mapping;
        String success = "\tSUCCESSFUL\n";
        String pair = List.of(first, second).toString();
        record(proof, prefix + pair + success);
        assertEquals(4, ContractProof.verifiedCases(library, tests, build, start, required, "current", mapping,
                app, index, result).size());
        assertEquals("passed", result.getProperty("operation-proof.1.outcome"));
        for (String wrong : List.of(List.of(first).toString(), List.of(first, first).toString(),
                List.of(second, first).toString(), pair.replace("|present|", "|accept-worker|"),
                pair.replace("Controller.handler", "Controller.replacement"), pair.replace("|policy|", "|old|"),
                pair.replace("demo.Book@2", "demo.Book@1"), pair.replace("[records]", "[other]"))) {
            assertNotEquals(pair, wrong);
            record(proof, prefix + wrong + success);
            var failure = assertThrows(MojoFailureException.class, () -> ContractProof.verifiedCases(library, tests,
                    build, start, required, "current", mapping, app, index, result));
            assertTrue(failure.getMessage().contains("GET /second") && failure.getMessage().contains("records"));
            assertEquals("unverified", result.getProperty("operation-proof.1.outcome"));
        }
    }

    @Test void unchangedFamilyCannotSatisfyAnotherOperationOrMode() throws Exception {
        fixture("""
                @io.github.gmcnicol.kernel.contract.HttpRouteContract.Covers("GET /records")
                class RoutesTests implements io.github.gmcnicol.kernel.contract.HttpRouteContract {}
                """);
        var required = Set.of("BaseContract", "RouteContract", "HttpRouteContract", "HTTP:GET /records");
        var cases = List.of(new OperationProof.Required("0.", "Records.view:10", "present|Action.one"),
                new OperationProof.Required("1.", "Records.view:10", "present|Action.two"));
        var expected = ContractCases.expected(library, tests, build, required, "registry", Map.of("GET /records", cases));
        assertTrue(expected.get("RoutesTests").get("checkRoutes").events()
                .contains("registry[present|Action.one, present|Action.two]"));

        var more = new java.util.HashSet<>(required);
        // The independent operation inventory remains mandatory even if a caller drops a family declaration.
        var job = new OperationProof.Required("2.", "POST /jobs Jobs.enqueue:32", "accept-worker|Action.one");
        var failure = assertThrows(MojoFailureException.class, () -> ContractCases.expected(library, tests, build,
                more, "registry", Map.of("GET /records", cases, "POST /jobs", List.of(job))));
        assertTrue(failure.getMessage().contains("SK009: missing operation proof for POST /jobs Jobs.enqueue:32"));
        more.add("HTTP:POST /jobs");
        assertThrows(MojoFailureException.class, () -> ContractCases.expected(library, tests, build,
                more, "registry", Map.of("GET /records", cases, "POST /jobs", List.of(job))));
    }

    @Test void reconcilesEveryOrderedJupiterChildAndTheFactoryOutcome() throws Exception {
        fixture("");
        assertEquals(3, verify());
        for (String events : List.of(EVENTS.replace("#1:allow", "#1:deny"), EVENTS.replace("#2:deny", "#1:allow"),
                EVENTS.replace("SUCCESSFUL", "ABORTED"), EVENTS.replace("BaseContract", "RouteContract"),
                EVENTS.replaceAll("(?m)^.*dynamic-test.*\\n", ""), EVENTS.replace("SUCCESSFUL", "SKIPPED"),
                EVENTS.replace("test-factory\t\tSUCCESSFUL", "test-factory\t\tFAILED"), EVENTS + EVENTS)) {
            record(evidence, events);
            rejected();
        }
        Files.delete(evidence);
        rejected();
    }

    @Test void rejectsPartialDuplicateReorderedOrNonPassingReports() throws Exception {
        fixture("");
        for (String broken : List.of("<testsuite>", xml.replace("current", "old"), xml.replace("user.dir", "elsewhere"),
                xml.replace("[2]", "[1]"), xml.replace("[2]", "[3]"),
                xml.replace("properties>", "unrelated>"),
                xml.replace("tests=\"3\"", "tests=\"4\"").replace("</testsuite>",
                        "<testcase classname=\"ConsumerTests\" name=\"pass\"><failure/></testcase></testsuite>"),
                xml.replace("[2]", "[0]").replace("[1]", "[2]").replace("[0]", "[1]"),
                xml.replace("tests=\"3\"", "tests=\"2\"").replace("<testcase classname=\"ConsumerTests\" name=\"access()[2]\"/>", ""),
                xml.replace("replay\"/>", "replay\"><skipped/></testcase>"), xml.replace("failures=\"0\"", "failures=\"1\""))) {
            Files.writeString(report, broken);
            rejected();
        }
        Files.writeString(report, xml);
        Files.copy(report, Files.createDirectory(build.resolve("failsafe-reports")).resolve(report.getFileName()));
        rejected();
    }

    @Test void bindsProofToThisRunModuleAndUnchangedInputs() throws Exception {
        fixture("");
        Path next = Files.createDirectory(evidence.getParent().resolveSibling("next"));
        Files.copy(evidence, next.resolve(evidence.getFileName()));
        Files.writeString(report, xml.replace("current", "next"));
        assertThrows(MojoFailureException.class, () -> ContractProof.verify(library, tests, build, start, REQUIRED, "next"));
        Files.writeString(report, xml);
        Files.setLastModifiedTime(evidence, FileTime.from(Instant.EPOCH));
        rejected();
        record(evidence, EVENTS);
        Files.writeString(evidence.resolveSibling("duplicate"), Files.readString(evidence));
        rejected();
        Files.delete(evidence.resolveSibling("duplicate"));
        for (Path root : List.of(library, tests, build.resolve("classes"))) {
            var extra = Files.writeString(root.resolve("changed"), "different");
            rejected();
            Files.delete(extra);
        }
        assertEquals(3, verify());
        Path moved = Files.move(build, work.resolve("other-module"));
        assertThrows(MojoFailureException.class, () -> ContractProof.verify(library, moved.resolve("test-classes"),
                moved, start, REQUIRED, "current"));
    }

    @Test void requiresEachImplementationAndEveryObservedFamily() throws Exception {
        fixture("class OtherTests extends Adapter {}");
        rejected();
        Files.writeString(report.resolveSibling("TEST-OtherTests.xml"), xml.replace("ConsumerTests", "OtherTests"));
        record(evidence.resolveSibling("OtherTests.sha256"), EVENTS.replace("ConsumerTests", "OtherTests"));
        assertEquals(6, verify());
        assertThrows(MojoFailureException.class, () -> ContractProof.verify(library, tests, build, start,
                Set.of("MissingContract"), "current"));
    }

    @Test void rejectsInheritedOverridesEvenIfTheyHavePlausibleNames() throws Exception {
        fixture("abstract class Bypass extends Adapter { public void replay() {} } class OtherTests extends Bypass {}");
        assertTrue(assertThrows(MojoFailureException.class, this::verify).getMessage().contains("override"));
    }
}
