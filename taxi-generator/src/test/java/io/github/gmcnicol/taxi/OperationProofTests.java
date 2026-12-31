package io.github.gmcnicol.taxi;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import javax.tools.ToolProvider;
import org.apache.maven.plugin.MojoFailureException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OperationProofTests {
    @TempDir Path work;

    private final Properties index = new Properties();

    private ApplicationChecks controller(String addition) throws Exception {
        return controller(work, index, addition);
    }

    static ApplicationChecks controller(Path work, Properties index, String addition) throws Exception {
        index.setProperty("action.0", "demo.Actions.book|demo.State|demo.Book|demo.Booked");
        index.setProperty("type.0", "demo.State|PROJECTION|1|bindings.demo.State||");
        index.setProperty("type.1", "demo.Book|CANDIDATE|2|bindings.demo.Book||");
        index.setProperty("type.2", "demo.Booked|EVENT|3|bindings.demo.Booked||");
        index.setProperty("slot.0", "HANDLER|demo.Actions.book");
        index.setProperty("slot.1", "PROJECTOR|demo.Booked");
        index.setProperty("slot.2", "APPLICABILITY|demo.Actions.book");
        for (String name : java.util.List.of("State", "Book", "Booked", "Actions")) {
            index.setProperty("generated-content." + name, "bindings/demo/" + name + ".class");
        }
        var classes = Files.createTempDirectory(work, "classes");
        var mapping = Files.writeString(work.resolve("GetMapping.java"), """
                package org.springframework.web.bind.annotation;
                @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
                public @interface GetMapping { String[] value(); String[] produces() default {}; }
                """);
        var post = Files.writeString(work.resolve("PostMapping.java"), Files.readString(mapping).replace("GetMapping", "PostMapping"));
        var source = Files.writeString(work.resolve("Controller.java"), """
                package bindings.demo;
                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.PostMapping;
                import io.github.gmcnicol.kernel.application.*;
                import io.github.gmcnicol.kernel.semanticpack.*;
                class Book {}
                class State { static ProjectionType<?, State> TYPE; }
                class Booked { static EventType<Booked> TYPE; }
                class Actions { static ActionType<State, Book, Booked> BOOK; }
                class Controller {
                    Kernel kernel;
                    SemanticRegistry registry;
                    TypedApplicabilityPolicy<State> policy() {
                        return Actions.BOOK.bindApplicability((state, facts) -> true);
                    }
                    TypedIntentHandler<State, Book, Booked> handler() {
                        return Actions.BOOK.bindHandler((intent, value, state) ->
                                java.util.List.of(new TypedStateTransition<>(new Booked(), state)));
                    }
                    TypedEventProjector<State, Booked> projector() {
                        return Actions.BOOK.bindProjector(Booked.TYPE, transition -> {});
                    }
                    @GetMapping("/records") Object list() { return kernel.present(null, null, null, null, State.TYPE); }
                    %s
                }
                """.formatted(addition));
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "-d", classes.toString(), mapping.toString(), post.toString(), source.toString()));
        var app = new ApplicationChecks(index, "bindings");
        app.verify(classes);
        return app;
    }

    @Test void derivesEveryRouteAndRejectsAnUnprovedModeBehindTheSameBindings() throws Exception {
        var report = new Properties();
        report.setProperty("semantic-pack.checksum", "pack");
        report.setProperty("authorisation.checksum", "bundle");
        var baseline = controller("");
        assertThrows(MojoFailureException.class, () -> OperationProof.required(baseline, index, report));
        report.setProperty("operation.0.roles", "readState:fixture");
        report.setProperty("operation.0.target", "records");
        var original = OperationProof.required(baseline, index, report);
        assertEquals(java.util.Set.of("GET /records"), original.keySet());
        assertTrue(original.get("GET /records").getFirst().evidence().contains(
                "|present|demo.Actions.book|demo.State@1|demo.Book@2|demo.Booked@3|"));
        assertTrue(report.getProperty("operation-proof.0.HANDLER").contains("Controller.lambda$handler"));
        assertEquals("unverified", report.getProperty("operation-proof.0.outcome"));
        String extra = "@GetMapping(\"/more\") Object more() { return kernel.present(null,null,null,null,null); }";
        assertEquals(java.util.Set.of("GET /records", "GET /more"),
                OperationProof.required(controller(extra), index, report).keySet());
        for (String change : java.util.List.of(
                "Object poll() { return kernel.processNext(null); }",
                "Object exact() { return kernel.execute(null,null,null,null,registry.decodeJson(null,null,1,null,null,null),null); }",
                "@GetMapping(\"/more\") Object more() { return list(); }",
                "@GetMapping(\"/more\") Object more() { return helper(); } private Object helper() { return kernel.present(null,null,null,null,null); }")) {
            var app = controller(change);
            var failure = assertThrows(MojoFailureException.class, () -> OperationProof.required(app, index, report));
            assertTrue(failure.getMessage().startsWith("SK009: missing operation proof"), failure.getMessage());
        }
        var conditional = controller(extra.replace("(\"/more\")", "(value=\"/more\", produces={\"text/plain\",\"text/html\"})"));
        assertTrue(assertThrows(MojoFailureException.class, conditional::protectedRoutes).getMessage().startsWith("SK006:"));
    }

    @Test void scopedReviewCannotDropARouteThatCanDispatchTheAction() throws Exception {
        var app = controller("""
                @PostMapping("/submit") Object submit() {
                    return kernel.accept(null,null,null,null,registry.decodeJson(null,null,1,null,null,null));
                }
                """);
        var report = new Properties();
        report.setProperty("profile.schema", "2");
        report.setProperty("profile.scope.demo.State", "records,history,id,applied");
        report.setProperty("profile.events.demo.Actions.book", "demo.Booked");
        report.setProperty("semantic-pack.checksum", "pack");
        report.setProperty("authorisation.checksum", "bundle");
        report.setProperty("operation.0.roles", "readState:fixture");
        report.setProperty("operation.0.target", "records");
        report.setProperty("operation.1.roles", "saveCandidate:fixture");
        report.setProperty("operation.1.target", "history");
        report.setProperty("profile.operations.demo.Actions.book", "GET /records,POST /submit");
        assertEquals(2, OperationProof.required(app, index, report).size());
        report.setProperty("profile.operations.demo.Actions.book", "POST /submit");
        var failure = assertThrows(MojoFailureException.class, () -> OperationProof.required(app, index, report));
        assertTrue(failure.getMessage().contains("GET /records") && failure.getMessage().contains("demo.Actions.book route assignment"));
    }

    @Test void anAddedWorkerCannotBorrowTheExistingWorkflowContract() throws Exception {
        var classes = Files.createDirectory(work.resolve("classes"));
        var source = Files.writeString(work.resolve("Worker.java"), """
                package fixture;
                @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) @interface Scheduled {}
                class Worker {
                    io.github.gmcnicol.kernel.application.Kernel kernel;
                    @Scheduled void poll() { drain(); }
                    private void drain() { kernel.processDue(java.time.Instant.now()); }
                }
                """);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "-d", classes.toString(), source.toString()));
        var app = new ApplicationChecks(new Properties(), "bindings");
        app.verify(classes);
        assertTrue(app.protectedRoutes().isEmpty());
        var failure = assertThrows(MojoFailureException.class,
                () -> OperationProof.required(app, new Properties(), new Properties()));
        assertTrue(failure.getMessage().startsWith("SK009: missing operation proof"));
        assertTrue(failure.getMessage().contains("Worker.poll") && failure.getMessage().contains("Worker.drain")
                && failure.getMessage().contains("Kernel.processDue"));
    }
}
