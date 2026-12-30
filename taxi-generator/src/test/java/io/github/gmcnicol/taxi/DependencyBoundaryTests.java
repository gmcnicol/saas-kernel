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
        Path jar = jar("Adapter", HELPER.formatted("project"));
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
