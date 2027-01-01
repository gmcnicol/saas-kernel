package io.github.gmcnicol.taxi;

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import javax.tools.ToolProvider;
import org.apache.maven.plugin.MojoFailureException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FrameworkTests {
    @TempDir Path work;

    @Test void reviewedGraphDoesNotGrantAuthorityToApplicationCallbacksOrReplacementJars() throws Exception {
        var graph = new LinkedHashMap<Path, String>();
        for (String item : Files.readString(Path.of("target/runtime.txt")).strip().split(File.pathSeparator)) {
            var path = Path.of(item);
            graph.put(path, path.getFileName().toString());
        }
        assertTrue(graph.containsValue("spring-modulith-runtime-2.1.1.jar"));
        assertTrue(graph.containsValue("spring-web-7.0.12.jar"));
        var view = compile("""
                @org.springframework.web.bind.annotation.RestController
                class View {
                    @org.springframework.web.bind.annotation.GetMapping("/items")
                    String items() { return org.springframework.web.util.HtmlUtils.htmlEscape("items"); }
                    @org.springframework.web.bind.annotation.RequestMapping(path={"/items", "/alias"},
                            method={org.springframework.web.bind.annotation.RequestMethod.GET,
                                    org.springframework.web.bind.annotation.RequestMethod.HEAD}, params="fragment")
                    String partial() { return "fragment"; }
                }
                """);
        assertEquals(Set.of("GET /items", "GET /items;mvc1;p=fragment", "GET /alias;mvc1;p=fragment",
                "HEAD /items;mvc1;p=fragment", "HEAD /alias;mvc1;p=fragment"),
                verify(view, graph).httpRegistrations().keySet());

        var filter = compile("""
                class Filter extends org.springframework.web.filter.OncePerRequestFilter {
                    protected void doFilterInternal(jakarta.servlet.http.HttpServletRequest request,
                            jakarta.servlet.http.HttpServletResponse response, jakarta.servlet.FilterChain chain) {
                        request.getParameter("mode");
                    }
                }
                """);
        assertTrue(verify(filter, graph).inventory().jobs.stream().anyMatch(m -> m.name().equals("doFilterInternal")));
        var job = compile("""
                class Init implements org.springframework.modulith.ApplicationModuleInitializer {
                    org.springframework.jdbc.core.JdbcTemplate jdbc;
                    public void initialize() { jdbc.update("insert into tasks values (1)"); }
                }
                """);
        var failure = assertThrows(MojoFailureException.class, () -> verify(job, graph));
        assertTrue(failure.getMessage().contains("SK002: Init.initialize"), failure.getMessage());

        var unknown = compile("""
                class View {
                    void run(org.springframework.context.ApplicationContext context) { context.getBean("other"); }
                }
                """);
        var dispatch = assertThrows(MojoFailureException.class, () -> verify(unknown, graph));
        assertTrue(dispatch.getMessage().contains("unresolved dependency"), dispatch.getMessage());

        var replacement = work.resolve("spring-boot-autoconfigure-4.1.4.jar");
        try (var jar = new JarOutputStream(Files.newOutputStream(replacement))) {
            jar.putNextEntry(new JarEntry("META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports"));
            jar.write("example.AddedJob\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        assertTrue(graph.values().remove(replacement.getFileName().toString()));
        graph.put(replacement, replacement.getFileName().toString());
        var changed = assertThrows(MojoFailureException.class, () -> verify(view, graph));
        assertTrue(changed.getMessage().contains("unbounded automatic registration"), changed.getMessage());
    }

    private ApplicationChecks verify(Path classes, Map<Path, String> graph) throws Exception {
        var checks = new ApplicationChecks(new Properties(), "bindings");
        checks.verify(classes, null, new Properties(), graph);
        return checks;
    }

    private Path compile(String source) throws Exception {
        var classes = Files.createTempDirectory(work, "classes");
        var file = Files.writeString(work.resolve("Fixture.java"), source);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "-d", classes.toString(), file.toString()));
        return classes;
    }
}
