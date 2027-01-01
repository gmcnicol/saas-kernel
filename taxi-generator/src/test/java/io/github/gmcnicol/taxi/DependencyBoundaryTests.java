package io.github.gmcnicol.taxi;

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import javax.tools.ToolProvider;
import org.apache.maven.plugin.MojoFailureException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DependencyBoundaryTests {
    @TempDir Path work;
    private final Properties index = new Properties();
    private static final String MODULE = "unrelated.vendor:adapter:1.0";
    private static final String WORKER = """
            class Worker implements Runnable {
                public void run() { %s }
            }
            """;
    private static final String HELPER = """
            package other;
            public final class Adapter {
                public static String format(String text) { return text.strip(); }
                public static void apply() {
                    try { java.sql.Statement statement = null; statement.executeUpdate("insert into %s values (1)"); }
                    catch (java.sql.SQLException ex) { throw new IllegalStateException(ex); }
                }
            }
            """;

    @Test void incompleteGraphsIdentifyTheLimitAndNeverPass() throws Exception {
        String root = "package other; public class Root { public void apply() {} }";
        Path api = jar("Root", root);
        Path worker = compile(WORKER.formatted("new other.Root().apply();"), api);
        for (boolean large : List.of(false, true)) {
            var source = new StringBuilder(root);
            String field = large ? "static final String TEXT = \"" + "x".repeat(50_000) + "\";" : "";
            for (int i = 0; i < (large ? 40 : 512); i++) {
                source.append("class Leaf").append(i).append(" extends Root {").append(field).append("}\n");
            }
            String message = failure(worker, Map.of(jar("Root", source.toString()), MODULE));
            assertTrue(message.contains("SK006: " + MODULE) && message.contains(large
                    ? "aggregate byte budget 2000000" : "dependency class budget 512"), message);
        }
        Path heavy = jar("Root", "package other; public class Root { int n; public void apply() {"
                + "n++;".repeat(1000) + "} }");
        String method = failure(worker, Map.of(heavy, MODULE));
        assertTrue(method.contains("method instruction limit 4096") && method.contains("other/Root.apply"), method);
        Path copy = Files.copy(api, work.resolve("copy.jar"));
        assertTrue(failure(worker, Map.of(api, MODULE, copy, "copy")).contains("ambiguous class other/Root"));
        try (var jar = new JarOutputStream(Files.newOutputStream(copy))) {
            jar.putNextEntry(new JarEntry("other/Root.class"));
            jar.write(new byte[]{1, 2, 3});
        }
        assertTrue(failure(worker, Map.of(copy, MODULE)).contains("unreadable class other/Root"));
    }

    @Test void retainsInitializersAndExactCallbackEdgesButNotDormantOverloads() throws Exception {
        String source = """
                package other;
                public class Helper {
                    static { %s }
                    public static String format(String text) { %s return text.strip(); }
                    public String label(String text) { return text.strip(); }
                    public void label(int ignored) { int n = 0; %3$s }
                    public static void format(int ignored) { int n = 0; %3$s }
                    private static void write() {
                        try { java.sql.Statement s = null; s.executeUpdate("insert into history values (1)"); }
                        catch (java.sql.SQLException e) { throw new RuntimeException(e); }
                    }
                }
                """;
        String heavy = "n++;".repeat(4200);
        Path clean = jar("Helper", source.formatted("", "", heavy));
        Path worker = compile(WORKER.formatted("other.Helper.format(\"ok\"); new other.Helper().label(\"ok\");"), clean);
        verify(worker, Map.of(clean, MODULE));
        for (String edge : List.of("write();", "Runnable later = Helper::write; later.run();")) {
            Path changed = jar("Helper", source.formatted("", edge, heavy));
            String message = failure(worker, Map.of(changed, MODULE));
            assertTrue(message.contains("SK002: other.Helper.write") && message.contains("writes history"), message);
        }
        Path initializer = jar("Helper", source.formatted("write();", "", heavy));
        assertTrue(failure(worker, Map.of(initializer, MODULE)).contains("SK002: other.Helper.write"));
    }

    @Test void escapedObjectsRetainIndirectCallbacksEvenWithoutALocalInvocation() throws Exception {
        String source = """
                package other;
                public class Helper {
                    public static Object make() { return %s; }
                    static class Parent { Object expose() { return this; } }
                    static class Hidden extends Parent implements Runnable {
                        public void run() {
                            try { java.sql.Statement s = null; s.executeUpdate("delete from history"); }
                            catch (java.sql.SQLException e) { throw new RuntimeException(e); }
                        }
                    }
                }
                """;
        for (String value : List.of("new Hidden()", "new Hidden().expose()",
                "(java.util.function.Supplier<Hidden>) Hidden::new")) {
            Path helper = jar("Helper", source.formatted(value));
            Path worker = compile("class Worker { Object escape() { return other.Helper.make(); } }", helper);
            String message = failure(worker, Map.of(helper, MODULE));
            assertTrue(message.contains("SK002: other.Helper$Hidden.run"), message);
        }
    }

    @Test void unrelatedJarAndItsMethodReferencesArePartOfTheSameOperationGraph() throws Exception {
        Path pure = jar("Adapter", """
                package other;
                public class Adapter { public static String format(String value) { return value.strip(); } }
                """);
        verify(compile(WORKER.formatted("other.Adapter.format(\"text\");"), pure), Map.of(pure, MODULE));
        for (String table : List.of("project", "shared_history")) {
            Path jar = jar("Adapter", HELPER.formatted(table));
            Path classes = compile(WORKER.formatted("Runnable task = other.Adapter::apply; task.run();"), jar);
            String failure = failure(classes, Map.of(jar, MODULE));
            assertTrue(failure.contains("SK002: other.Adapter.apply") && failure.contains("Worker.run")
                    && failure.contains(MODULE) && failure.contains("writes " + table), failure);
        }
    }

    @Test void onlyTheExclusiveStaticHelperInheritsTheProjectorRole() throws Exception {
        index.setProperty("action.0", "demo.Actions.book|demo.State|demo.Book|demo.Booked");
        index.setProperty("type.0", "demo.Booked|EVENT|1|bindings.demo.Booked||");
        index.setProperty("generated-content.0", "bindings/demo/Actions.class");
        index.setProperty("generated-content.1", "bindings/demo/Booked.class");
        index.setProperty("slot.0", "PROJECTOR|demo.Booked");
        Path jar = jar("Adapter", HELPER.formatted("project").replace("final class", "class"));
        String config = """
                package bindings.demo;
                import io.github.gmcnicol.kernel.application.*;
                import io.github.gmcnicol.kernel.semanticpack.*;
                record State(boolean open) {}
                class Booked { static EventType<Booked> TYPE; }
                class Actions { static ActionType<State, Object, Booked> BOOK; }
                class Config {
                    TypedEventProjector<State,Booked> bind() {
                        return Actions.BOOK.bindProjector(Booked.TYPE, event -> other.Adapter.apply());
                    }
                    %s
                }
                """;
        var deps = Map.of(jar, MODULE);
        var report = verify(compile(config.formatted(""), jar), deps);
        assertEquals(MODULE, report.getProperty("operation.0.dependency"));
        assertEquals("PROJECTOR:demo.Booked", report.getProperty("operation.0.roles"));
        String failure = failure(compile(config.formatted("void extra() { other.Adapter.apply(); }"), jar), deps);
        assertTrue(failure.contains("SK002: other.Adapter.apply") && failure.contains("writes project"), failure);
        String inherited = config.formatted("void extra() { Alias.apply(); }") + "class Alias extends other.Adapter {}";
        String alias = failure(compile(inherited, jar), deps);
        assertTrue(alias.contains("SK002: other.Adapter.apply") && alias.contains(MODULE), alias);
        String escaped = config.formatted("static Runnable later;").replace("event -> other.Adapter.apply()",
                "event -> { later = () -> other.Adapter.apply(); }");
        String callback = failure(compile(escaped, jar), deps);
        assertTrue(callback.contains("SK002: other.Adapter.apply"), callback);
    }

    @Test void followsAnInjectedInterfaceIntoASeparateImplementationJar() throws Exception {
        Path api = jar("Port", "package other; public interface Port { void run(); }");
        Path impl = jar("Impl", """
                package other;
                public class Impl implements Port {
                    public void run() { try { java.sql.Statement s = null; s.executeUpdate("delete from history"); }
                        catch (Exception e) { throw new RuntimeException(e); } }
                }
                """, api);
        Path classes = compile("class Worker implements Runnable { other.Port port; public void run(){port.run();} }", api);
        String missing = failure(classes, Map.of(api, MODULE));
        assertTrue(missing.contains("SK006: Worker.run") && missing.contains("Port.run") && missing.contains(MODULE), missing);
        String write = failure(classes, Map.of(api, MODULE, impl, "another.group:impl:1"));
        assertTrue(write.contains("SK002: other.Impl.run") && write.contains("Worker.run"), write);
    }

    @Test void detectsAnUnreferencedScheduledRegistrationAndUnresolvedNativeCall() throws Exception {
        Path job = jar("Hidden", """
                package other;
                @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) @interface Scheduled {}
                @Scheduled @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) @interface Daily {}
                public class Hidden {
                    @Daily void tick() throws Exception {
                        java.sql.Statement statement = null;
                        statement.executeUpdate("insert into history values (1)");
                    }
                }
                """);
        Path classes = compile(WORKER.formatted(""));
        String hidden = failure(classes, Map.of(job, MODULE));
        assertTrue(hidden.contains("SK002: other.Hidden.tick") && hidden.contains(MODULE), hidden);
        Path opaque = jar("Opaque", "package other; public class Opaque { public static native void apply(); }");
        classes = compile(WORKER.formatted("other.Opaque.apply();"), opaque);
        String nativeCall = failure(classes, Map.of(opaque, MODULE));
        assertTrue(nativeCall.contains("SK006: Worker.run") && nativeCall.contains("Opaque.apply")
                && nativeCall.contains(MODULE), nativeCall);
        String missing = failure(classes, Map.of());
        assertTrue(missing.contains("SK006: Worker.run") && missing.contains("other/Opaque"), missing);
    }

    @Test void transitiveExecutionIsBoundedAtTheActualDependencySite() throws Exception {
        String leaf = """
                package other;
                public class Leaf {
                    public static void execute() throws Exception { %s }
                }
                """;
        Path pure = jar("Leaf", leaf.formatted("java.math.BigDecimal.ONE.stripTrailingZeros();"));
        Path bridge = jar("Bridge", """
                package other;
                public class Bridge {
                    public static void run() {
                        try { Leaf.execute(); } catch (Exception e) { throw new RuntimeException(e); }
                    }
                }
                """, pure);
        Path classes = compile(WORKER.formatted("other.Bridge.run();"), bridge);
        String leafId = "another.group:leaf:1";
        verify(classes, Map.of(bridge, MODULE, pure, leafId));
        for (String operation : List.of("new java.beans.XMLDecoder(System.in).readObject();",
                "java.lang.invoke.MethodHandles.lookup().findStatic(Leaf.class, \"execute\", java.lang.invoke.MethodType.methodType(void.class));",
                "javax.sql.rowset.RowSetProvider.newFactory().createCachedRowSet().acceptChanges();",
                "java.util.concurrent.Executor executor = null; Runnable task = null; executor.execute(task);",
                "new java.io.ObjectInputStream(System.in).readObject();")) {
            Path changed = jar("Leaf", leaf.formatted(operation));
            String failure = failure(classes, Map.of(bridge, MODULE, changed, leafId));
            assertTrue(failure.contains("SK006: other.Leaf.execute:") && failure.contains(leafId)
                    && failure.contains("other.Bridge.run") && failure.contains("Worker.run"), failure);
        }
    }

    @Test void lifecycleCallbacksAndOpaqueSpringRegistrationCannotBypassTheJobBoundary() throws Exception {
        Path hook = jar("InitializingBean", """
                package org.springframework.beans.factory;
                public interface InitializingBean { void afterPropertiesSet(); }
                """);
        String source = """
                package other;
                public class Start implements org.springframework.beans.factory.InitializingBean {
                    Runnable supplied;
                    public void afterPropertiesSet() { %s }
                }
                """;
        Path classes = compile(WORKER.formatted(""));
        Path fixed = jar("Start", source.formatted("Runnable task = () -> {}; task.run();"), hook);
        verify(classes, Map.of(hook, "spring-api", fixed, MODULE));
        Path indirect = jar("Start", source.formatted("supplied.run();"), hook);
        String failure = failure(classes, Map.of(hook, "spring-api", indirect, MODULE));
        assertTrue(failure.contains("SK006: other.Start.afterPropertiesSet") && failure.contains("Runnable.run")
                && failure.contains(MODULE), failure);
        Path xml = jar("Registration", """
                package org.springframework.context.annotation;
                @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) @interface ImportResource {}
                @ImportResource public class Registration {}
                """);
        String registration = failure(classes, Map.of(xml, MODULE));
        assertTrue(registration.contains("SK006:") && registration.contains("Registration")
                && registration.contains("ImportResource") && registration.contains(MODULE), registration);
    }

    @Test void injectionAndNamedLifecycleHooksAreNotPrivateHelpers() throws Exception {
        String source = """
                package org.springframework.context.annotation;
                @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) @interface Autowired {}
                @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) @interface Bean {
                    String initMethod() default "";
                }
                class Wiring {
                    Runnable task;
                    %s private void invoke() { task.run(); }
                    @Bean%s String label() { return "fixed"; }
                }
                """;
        verify(compile(source.formatted("", "")), Map.of());
        String injection = failure(compile(source.formatted("@Autowired", "")), Map.of());
        assertTrue(injection.contains("SK006: org.springframework.context.annotation.Wiring.invoke:")
                && injection.contains("Runnable.run"), injection);
        String hook = failure(compile(source.formatted("", "(initMethod=\"invoke\")")), Map.of());
        assertTrue(hook.contains("SK006: org.springframework.context.annotation.Wiring.label")
                && hook.contains("initMethod"), hook);
    }

    @Test void inheritedCallbacksAndFrameworkSuppliedFunctionsNeedAnInspectedTarget() throws Exception {
        String source = """
                class Worker implements Runnable {
                    interface Task extends Runnable {}
                    Task supplied;
                    java.util.function.Consumer<String> next;
                    public void run() { %s }
                }
                """;
        verify(compile(source.formatted("java.util.List.of(\"fixed\").forEach(value -> value.strip());")), Map.of());
        for (String operation : List.of("supplied.run();", "java.util.List.of(\"fixed\").forEach(next);")) {
            String message = failure(compile(source.formatted(operation)), Map.of());
            assertTrue(message.contains("SK006: Worker.run:") && message.contains("dispatch"), message);
        }
    }

    @Test void mappedReadsDoNotAuthoriseAnUnresolvedFrameworkCallback() throws Exception {
        String source = """
                package org.springframework.jdbc.core;
                interface RowMapper { String mapRow(); }
                interface JdbcOperations { String queryForObject(String sql, RowMapper mapper); }
                class Worker implements Runnable {
                    JdbcOperations jdbc;
                    RowMapper supplied;
                    public void run() { jdbc.queryForObject("select id from items", %s); }
                }
                """;
        verify(compile(source.formatted("() -> \"fixed\"")), Map.of());
        String message = failure(compile(source.formatted("supplied")), Map.of());
        assertTrue(message.contains("SK006: org.springframework.jdbc.core.Worker.run:")
                && message.contains("JdbcOperations.queryForObject") && message.contains("dispatch"), message);
    }

    @Test void aLazyJdbcCallbackDoesNotInheritAnExclusiveProjectorRole() throws Exception {
        index.setProperty("action.0", "demo.Actions.book|demo.State|demo.Book|demo.Booked");
        index.setProperty("type.0", "demo.Booked|EVENT|1|bindings.demo.Booked||");
        index.setProperty("generated-content.0", "bindings/demo/Actions.class");
        index.setProperty("generated-content.1", "bindings/demo/Booked.class");
        index.setProperty("slot.0", "PROJECTOR|demo.Booked");
        Path jdbc = jar("JdbcTemplate", """
                package org.springframework.jdbc.core;
                public class JdbcTemplate {
                    public Object queryForStream(String query, Runnable action) { return action; }
                }
                """);
        String config = """
                package bindings.demo;
                import io.github.gmcnicol.kernel.application.*;
                import io.github.gmcnicol.kernel.semanticpack.*;
                class Booked { static EventType<Booked> TYPE; }
                class Actions { static ActionType<Object, Object, Booked> BOOK; }
                class Config {
                    Object deferred;
                    TypedEventProjector<Object,Booked> bind(org.springframework.jdbc.core.JdbcTemplate jdbc) {
                        return Actions.BOOK.bindProjector(Booked.TYPE, event ->
                            deferred = jdbc.queryForStream("select id from state", () -> {
                                try { java.sql.Statement sql = null; sql.executeUpdate("delete from history"); }
                                catch (java.sql.SQLException e) { throw new IllegalStateException(e); }
                            }));
                    }
                }
                """;
        String failure = failure(compile(config, jdbc), Map.of(jdbc, MODULE));
        assertTrue(failure.contains("SK002: bindings.demo.Config.lambda$") && failure.contains("writes history"), failure);
    }

    @Test void jdbcUnwrapAndDisguisedSqlRoutinesAreNotBoundedOperations() throws Exception {
        String source = """
                class Report {
                    void load(java.sql.Statement sql) throws Exception { %s }
                }
                """;
        verify(compile(source.formatted("sql.executeQuery(\"select count(*) from entries\");")), Map.of());
        for (String operation : List.of("sql.unwrap(Object.class);",
                "sql.executeUpdate(\"update entries set value = \\\"hidden\\\"()\");",
                "sql.executeQuery(\"select my$next() from entries\");")) {
            String message = failure(compile(source.formatted(operation)), Map.of());
            assertTrue(message.contains("SK006: Report.load:") && message.contains("persistence"), message);
        }
    }

    @Test void validKernelExecutionDoesNotAuthoriseAnAdjacentMutationOrProjector() throws Exception {
        String source = """
                import io.github.gmcnicol.kernel.application.*;
                import io.github.gmcnicol.kernel.semanticpack.TypedEventProjector;
                class Commands {
                    void execute(Kernel kernel, SemanticRegistry registry, String tenant, Principal actor,
                            java.util.UUID offer, java.util.UUID intent, String action, String type, byte[] json,
                            TypedEventProjector<?,?> projector, java.sql.Statement sql) throws Exception {
                        var payload = registry.decodeJson(action, type, 1, json, java.util.Optional.empty(), java.util.Optional.empty());
                        kernel.execute(tenant, actor, offer, intent, payload, java.time.Instant.now());
                        %s
                    }
                }
                """;
        verify(compile(source.formatted("")), Map.of());
        String direct = failure(compile(source.formatted("projector.project(null);")), Map.of());
        assertTrue(direct.contains("SK001: Commands.execute:") && direct.contains("TypedEventProjector.project"), direct);
        String extra = failure(compile(source.formatted("sql.executeUpdate(\"delete from history\");")), Map.of());
        assertTrue(extra.contains("SK002: Commands.execute:") && extra.contains("writes history"), extra);
    }

    @Test void historicalEvidenceCanBeReadButCannotBecomeACandidate() throws Exception {
        index.setProperty("action.0", "demo.Actions.book|demo.State|demo.Book|demo.Booked");
        index.setProperty("type.0", "demo.Book|CANDIDATE|1|bindings.demo.Book||");
        index.setProperty("generated-content.0", "bindings/demo/Actions.class");
        index.setProperty("generated-content.1", "bindings/demo/Book.class");
        String source = """
                package bindings.demo;
                import io.github.gmcnicol.kernel.application.*;
                record Book(String note) {}
                class Actions { static ActionType<Object, Book, Object> BOOK; }
                class View {
                    String evidence(Book old) { return old.note(); }
                    %s
                }
                """;
        verify(compile(source.formatted("")), Map.of());
        String rejected = failure(compile(source.formatted("Object submit(Book old) { return Actions.BOOK.candidate(old); }")), Map.of());
        assertTrue(rejected.contains("SK004: bindings.demo.View.submit:") && rejected.contains("ActionType.candidate"), rejected);
    }

    private Properties verify(Path classes, Map<Path, String> dependencies) throws Exception {
        var report = new Properties();
        new ApplicationChecks(index, "bindings").verify(classes, null, report, dependencies);
        return report;
    }

    private String failure(Path classes, Map<Path, String> dependencies) {
        return assertThrows(MojoFailureException.class, () -> verify(classes, dependencies)).getMessage();
    }

    private Path jar(String name, String source, Path... dependencies) throws Exception {
        Path classes = compileSource(name, source, dependencies);
        Path out = Files.createTempFile(work, "module", ".jar");
        try (var jar = new JarOutputStream(Files.newOutputStream(out)); var files = Files.walk(classes)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                jar.putNextEntry(new JarEntry(classes.relativize(file).toString().replace(File.separatorChar, '/')));
                Files.copy(file, jar);
                jar.closeEntry();
            }
        }
        return out;
    }

    private Path compile(String source, Path... dependencies) throws Exception {
        return compileSource("Fixture", source, dependencies);
    }

    private Path compileSource(String name, String source, Path... dependencies) throws Exception {
        Path classes = Files.createTempDirectory(work, "classes");
        var classpath = new StringJoiner(File.pathSeparator).add(System.getProperty("java.class.path"));
        for (Path dependency : dependencies) classpath.add(dependency.toString());
        Path file = Files.writeString(work.resolve(name + ".java"), source);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "-d", classes.toString(), "-cp", classpath.toString(), file.toString()));
        return classes;
    }
}
