package io.github.gmcnicol.taxi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Properties;
import java.util.Set;
import javax.tools.ToolProvider;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginExecution;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.project.MavenProject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConformanceTests {
    @TempDir Path work;

    @Test void aSecondOrdinaryBuildClearsTheOldVerdictWithoutRequiringBindings() throws Exception {
        var project = new MavenProject();
        project.getBuild().setDirectory(work.toString());
        Path result = Files.createDirectories(work.resolve("kernel-conformance")).resolve("result.properties");
        Files.writeString(result, "status=pass");
        ConformanceMojo.prepare(project, false);
        assertTrue(Files.notExists(result));
        Files.writeString(result, "status=pass");
        assertThrows(IllegalArgumentException.class, () -> ConformanceMojo.prepare(project, true));
        assertTrue(Files.notExists(result));
    }

    @Test void optingInRequiresTheVerifyBinding() {
        var project = new MavenProject();
        var plugin = new Plugin();
        plugin.setGroupId("io.github.gmcnicol");
        plugin.setArtifactId("saas-kernel-taxi-generator");
        project.getBuild().addPlugin(plugin);
        var execution = new PluginExecution();
        plugin.addExecution(execution);
        execution.addGoal("generate");
        assertThrows(IllegalArgumentException.class, () -> ConformanceMojo.requireBinding(project));
        execution.addGoal("conformance");
        execution.setPhase("none");
        assertThrows(IllegalArgumentException.class, () -> ConformanceMojo.requireBinding(project));
        execution.setPhase("verify");
        assertThrows(IllegalArgumentException.class, () -> ConformanceMojo.requireBinding(project));
        execution.setPhase("generate-sources");
        execution.removeGoal("conformance");
        var verify = new PluginExecution();
        verify.setId("kernel-conformance");
        verify.addGoal("conformance");
        verify.setPhase("verify");
        plugin.addExecution(verify);
        ConformanceMojo.requireBinding(project);
        verify.addGoal("conformance");
        assertThrows(IllegalArgumentException.class, () -> ConformanceMojo.requireBinding(project));
    }

    @Test void detectsAnAddedWriteWithoutChangingTheModel() throws Exception {
        var index = new Properties();
        compile("class View { String format(int n) { return Integer.toString(n); } }");
        new ApplicationChecks(index, "bindings").verify(work);
        compile("""
                class ExtraService {
                    int seed(java.sql.Statement sql) throws Exception {
                        return sql.executeUpdate("insert into project values (1)");
                    }
                }
                """);
        var failure = assertThrows(MojoFailureException.class, () -> new ApplicationChecks(index, "bindings").verify(work));
        assertTrue(failure.getMessage().contains("SK002: ExtraService.seed:3"), failure::getMessage);
    }

    @Test void privateWriteHelperMustBeExclusiveToTheBoundProjector() throws Exception {
        var index = new Properties();
        index.setProperty("action.0", "demo.Actions.book|demo.State|demo.Book|demo.Booked");
        index.setProperty("type.0", "demo.Booked|EVENT|1|bindings.demo.Booked||");
        index.setProperty("generated-content.0", "bindings/demo/Actions.class");
        index.setProperty("generated-content.1", "bindings/demo/Booked.class");
        index.setProperty("slot.0", "PROJECTOR|demo.Booked");
        String source = """
                package bindings.demo;
                import io.github.gmcnicol.kernel.application.*;
                import io.github.gmcnicol.kernel.semanticpack.TypedEventProjector;
                class Actions { static ActionType<Object,Object,Booked> BOOK; }
                class Booked { static EventType<Booked> TYPE; }
                class Handler {
                    TypedEventProjector<Object,Booked> projector(java.sql.Statement sql) {
                        return Actions.BOOK.bindProjector(Booked.TYPE, event -> write(sql));
                    }
                    private void write(java.sql.Statement sql) {
                        try { sql.executeUpdate("insert into bookings values (1)"); }
                        catch (java.sql.SQLException e) { throw new IllegalStateException(e); }
                    }
                    %s
                }
                """;
        compile(source.formatted(""));
        new ApplicationChecks(index, "bindings").verify(work);
        compile(source.formatted("void direct(java.sql.Statement sql) { write(sql); }"));
        var failure = assertThrows(MojoFailureException.class, () -> new ApplicationChecks(index, "bindings").verify(work));
        assertTrue(failure.getMessage().contains("SK002: bindings.demo.Handler.write"), failure::getMessage);
    }

    @Test void flagsRawQueryBehindMappedMethodAndLambda() throws Exception {
        compile("""
                package org.springframework.web.bind.annotation;
                @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) @interface GetMapping {}
                class Export {
                    @GetMapping Object download(java.sql.Statement sql) throws Exception {
                        java.util.concurrent.Callable<Object> raw = () -> sql.executeQuery("select * from customer");
                        return raw.call();
                    }
                }
                """);
        var failure = assertThrows(MojoFailureException.class,
                () -> new ApplicationChecks(new Properties(), "bindings").verify(work));
        assertTrue(failure.getMessage().contains("SK003:"), failure::getMessage);
    }

    @Test void reportsEveryMissingActionBinding() throws Exception {
        var index = new Properties();
        index.setProperty("slot.0", "HANDLER|app.Actions.book");
        index.setProperty("slot.1", "HANDLER|app.Actions.cancel");
        var failure = assertThrows(MojoFailureException.class, () -> new ApplicationChecks(index, "bindings").verify(work));
        assertTrue(failure.getMessage().contains("SK004: missing generated binding for HANDLER|app.Actions.book"));
        assertTrue(failure.getMessage().contains("HANDLER|app.Actions.cancel"));
    }

    @Test void onlyFreshPassingCasesFromTheActualContractImplementationCount() throws Exception {
        compile("""
                package io.github.gmcnicol.kernel.contract;
                interface SampleContract { @org.junit.jupiter.api.Test default void replay() {} }
                class ConsumerTests implements SampleContract {}
                """);
        var reports = Files.createDirectory(work.resolve("surefire-reports"));
        var report = reports.resolve("TEST-consumer.xml");
        String xml = "<testsuite><testcase classname=\"io.github.gmcnicol.kernel.contract.ConsumerTests\" name=\"replay\">%s</testcase></testsuite>";
        var start = Instant.now().minusSeconds(2);
        for (String status : Set.of("error", "failure", "skipped")) {
            Files.writeString(report, xml.formatted("<" + status + "/>"));
            assertThrows(MojoFailureException.class, () -> verifyProof(start));
        }
        Files.writeString(report, xml.formatted("").replace("ConsumerTests", "OtherTests"));
        assertThrows(MojoFailureException.class, () -> verifyProof(start));
        Files.writeString(report, xml.formatted(""));
        verifyProof(start);
        Files.setLastModifiedTime(report, FileTime.from(Instant.EPOCH));
        assertThrows(MojoFailureException.class, () -> verifyProof(start));
    }

    private void verifyProof(Instant start) throws Exception {
        ContractProof.verify(work, work, work, start, Set.of("SampleContract"));
    }

    private void compile(String source) throws Exception {
        Path file = Files.writeString(work.resolve("Fixture.java"), source);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "-d", work.toString(), file.toString()));
    }
}
