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

    private static final String DECODER = """
            import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
            class Sample {
                static NimbusJwtDecoder decoder(String uri) {
                    return NimbusJwtDecoder.withJwkSetUri(uri).build();
                }
            }
            """;

    @Test void onlyTheStockDecoderConstructionHasBoundCallbacks() throws Exception {
        var graph = runtimeGraph();
        var sample = compile(DECODER);
        verify(sample, graph);
        var jose = library(org.springframework.security.oauth2.jwt.NimbusJwtDecoder.class);
        var partial = assertThrows(MojoFailureException.class, () -> verify(sample, jose));
        assertTrue(partial.getMessage().contains("SK006: Sample.decoder")
                && partial.getMessage().contains("decoder dependencies"), partial.getMessage());

        String factory = "NimbusJwtDecoder.withJwkSetUri(uri)";
        for (String receiver : java.util.List.of("supplied", factory + ".jwtProcessorCustomizer(processor -> {})",
                factory + ".discoverJwsAlgorithms()", "(uri.isBlank() ? supplied : " + factory + ")")) {
            var changed = compile(DECODER.replace(factory, receiver)
                    .replace("class Sample {", "class Sample { static NimbusJwtDecoder.JwkSetUriJwtDecoderBuilder supplied;"));
            var failure = assertThrows(MojoFailureException.class, () -> verify(changed, graph));
            assertTrue(failure.getMessage().contains("SK006: Sample.decoder")
                    && failure.getMessage().contains("stock decoder builder"), failure.getMessage());
        }
        var write = compile("""
                import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
                class Sample {
                    static NimbusJwtDecoder decoder(String uri, org.springframework.jdbc.core.JdbcTemplate jdbc) {
                        var decoder = NimbusJwtDecoder.withJwkSetUri(uri)
                                .build();
                        jdbc.update("insert into history values (1)");
                        return decoder;
                    }
                }
                """);
        var failure = assertThrows(MojoFailureException.class, () -> verify(write, graph));
        assertTrue(failure.getMessage().contains("SK002: Sample.decoder")
                && failure.getMessage().contains("writes history"), failure.getMessage());
    }

    private static final String JWT = """
            import org.springframework.security.oauth2.jwt.*;
            import org.springframework.security.oauth2.core.*;
            import org.springframework.context.annotation.Bean;
            """;
    private static final String INJECTED = JWT + """
            @org.springframework.context.annotation.Configuration(proxyBeanMethods = false)
            class Wiring {
                static final class Reader {
                    private final JwtDecoder decoder;
                    private Reader(JwtDecoder decoder) { this.decoder = decoder; }
                    Jwt read(String token) { return decoder.decode(token); }
                }
                @Bean static Reader reader(String uri, String issuer) {
                    var decoder = NimbusJwtDecoder.withJwkSetUri(uri).build();
                    decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                            JwtValidators.createDefaultWithIssuer(issuer), new Check()));
                    return new Reader(decoder);
                }
            }
            final class Check implements OAuth2TokenValidator<Jwt> {
                public OAuth2TokenValidatorResult validate(Jwt jwt) {
                    return OAuth2TokenValidatorResult.success();
                }
            }
            """;

    @Test void freshDecoderUsesOnlyTheBoundImplementation() throws Exception {
        var graph = runtimeGraph();
        verify(compile(JWT + """
                class Sample {
                    static Jwt viaInterface(String uri, String token) {
                        JwtDecoder decoder = NimbusJwtDecoder.withJwkSetUri(uri).build();
                        return decoder.decode(token);
                    }
                    static Jwt direct(String uri, String token) {
                        return NimbusJwtDecoder.withJwkSetUri(uri).build().decode(token);
                    }
                    static JwtDecoder withIssuer(String uri, String issuer) {
                        var decoder = NimbusJwtDecoder.withJwkSetUri(uri).build();
                        decoder.setJwtValidator(JwtValidators.createDefaultWithIssuer(issuer));
                        return decoder;
                    }
                }
                """), graph);
        var injected = compile(INJECTED);
        verify(injected, graph);
        var partial = new LinkedHashMap<>(graph);
        assertTrue(partial.values().remove("spring-web-7.0.12.jar"));
        var missing = assertThrows(MojoFailureException.class, () -> verify(injected, partial));
        assertTrue(missing.getMessage().contains("decoder dependencies"), missing.getMessage());
        var write = compile(INJECTED.replace("return OAuth2TokenValidatorResult.success();", """
                new org.springframework.jdbc.core.JdbcTemplate().update("insert into history values (1)");
                return OAuth2TokenValidatorResult.success();"""));
        var failure = assertThrows(MojoFailureException.class, () -> verify(write, graph));
        assertTrue(failure.getMessage().contains("SK002: Check.validate")
                && failure.getMessage().contains("writes history"), failure.getMessage());
    }

    @Test void unboundDecodersAndValidatorDelegatesAreNotStockCalls() throws Exception {
        var graph = runtimeGraph();
        for (String source : java.util.List.of(
                JWT + "class Sample { Jwt read(JwtDecoder d, String t) { return d.decode(t); } }",
                JWT + "class Sample { Jwt read(JwtDecoder other, String uri, String token) { "
                        + "JwtDecoder d = uri.isEmpty() ? other : NimbusJwtDecoder.withJwkSetUri(uri).build(); return d.decode(token); } }",
                INJECTED.replace("private Reader(", "public Reader("),
                INJECTED.replace("@Bean static Reader", "static Reader"),
                INJECTED.replace("@Bean static Reader", "static Reader other(JwtDecoder d) { return new Reader(d); } @Bean static Reader"),
                INJECTED.replace("new Reader(decoder)", "new Reader(token -> null)"),
                INJECTED.replace("new Check()", "unknown").replace("String issuer)", "String issuer, OAuth2TokenValidator<Jwt> unknown)"),
                INJECTED.replace("return OAuth2TokenValidatorResult.success();", "return delegate.validate(jwt);")
                        .replace("public OAuth2TokenValidatorResult", "OAuth2TokenValidator<Jwt> delegate; public OAuth2TokenValidatorResult"))) {
            var sample = compile(source);
            var failure = assertThrows(MojoFailureException.class, () -> verify(sample, graph));
            assertTrue(failure.getMessage().contains("SK006:") && failure.getMessage().contains("unbound JWT"), failure.getMessage());
        }
    }

    @Test void decoderConstructionRequiresTheReviewedImplementationsWithoutShadows() throws Exception {
        var graph = runtimeGraph();
        var samples = java.util.List.of(compile(DECODER), compile(INJECTED));
        var substituted = work.resolve("nimbus-jose-jwt-10.9.1.jar");
        var shadow = compile("package com.nimbusds.jwt.proc; class DefaultJWTProcessor {}");
        String entry = "com/nimbusds/jwt/proc/DefaultJWTProcessor.class";
        try (var jar = new JarOutputStream(Files.newOutputStream(substituted))) {
            jar.putNextEntry(new JarEntry(entry));
            Files.copy(shadow.resolve(entry), jar);
        }
        var replacement = new LinkedHashMap<>(graph);
        assertTrue(replacement.values().remove(substituted.getFileName().toString()));
        replacement.put(substituted, substituted.getFileName().toString());
        graph.put(substituted, "shadow");
        for (var input : java.util.List.of(replacement, graph)) {
            for (var sample : samples) {
                var failure = assertThrows(MojoFailureException.class, () -> verify(sample, input));
                assertTrue(failure.getMessage().contains("SK006:")
                        && failure.getMessage().contains("decoder dependencies"), failure.getMessage());
            }
        }
    }

    @Test void oneTelemetryCallIsARefusedDestinationNotAnExhaustedGraph() throws Exception {
        var graph = library(io.sentry.Sentry.class);
        var sample = compile("""
                class Sample {
                    static void report(Throwable failure) { io.sentry.Sentry.captureException(failure); }
                }
                """);
        var failure = assertThrows(MojoFailureException.class, () -> verify(sample, graph));
        assertTrue(failure.getMessage().contains("SK003: Sample.report")
                && failure.getMessage().contains("Sentry.captureException")
                && !failure.getMessage().contains("budget"), failure.getMessage());
    }

    @Test void predicateFactoryDoesNotPullInEveryArchUnitRule() throws Exception {
        var graph = library(com.tngtech.archunit.base.DescribedPredicate.class);
        var sample = compile("""
                class Sample {
                    static Object rule() {
                        return com.tngtech.archunit.base.DescribedPredicate.describe("example", x -> true);
                    }
                }
                """);
        var failure = assertThrows(MojoFailureException.class, () -> verify(sample, graph));
        assertTrue(failure.getMessage().contains("SK006: com.tngtech.archunit.base.DescribedPredicate$DescribePredicate.test")
                && failure.getMessage().contains("java.util.function.Predicate.test")
                && failure.getMessage().contains("unresolved stored callback")
                && !failure.getMessage().contains("budget"), failure.getMessage());
    }

    private Map<Path, String> library(Class<?> type) throws Exception {
        var jar = Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI());
        var graph = Map.of(jar, jar.getFileName().toString());
        assertTrue(new OperationInventory(Files.createTempDirectory(work, "empty"), Set.of(), graph)
                .dependencies.isEmpty());
        return graph;
    }

    private Map<Path, String> runtimeGraph() throws Exception {
        var graph = new LinkedHashMap<Path, String>();
        for (String item : Files.readString(Path.of("target/runtime.txt")).strip().split(File.pathSeparator)) {
            var path = Path.of(item);
            graph.put(path, path.getFileName().toString());
        }
        return graph;
    }

    @Test void reviewedGraphDoesNotGrantAuthorityToApplicationCallbacksOrReplacementJars() throws Exception {
        var graph = runtimeGraph();
        assertTrue(graph.containsValue("spring-modulith-runtime-2.1.1.jar"));
        assertTrue(graph.containsValue("spring-web-7.0.12.jar"));
        assertTrue(graph.containsValue("spring-messaging-7.0.12.jar"));
        assertTrue(graph.containsValue("spring-context-support-7.0.12.jar"));
        assertTrue(graph.containsValue("jackson-databind-2.21.9.jar"));
        assertFalse(graph.containsValue("aopalliance-1.0.jar"));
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

        for (String source : new String[]{
                "class Use { org.springframework.messaging.MessageChannel channel; }",
                "class Use { Class<?> type() { return org.springframework.messaging.Message.class; } }",
                "@org.springframework.cache.annotation.EnableCaching class Use {}"}) {
            var active = compile(source);
            var refusal = assertThrows(MojoFailureException.class, () -> verify(active, graph));
            assertTrue(refusal.getMessage().contains("SK006: org.springframework.messaging.")
                    && refusal.getMessage().contains("AbstractMethodMessageHandler.initHandlerMethods")
                    && refusal.getMessage().contains("Predicate.test through an unresolved stored callback"),
                    refusal.getMessage());
        }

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

    @Test void unreviewedReplacementCannotDeferTheSameCallback() throws Exception {
        var changed = work.resolve("spring-messaging-7.0.12.jar");
        var graph = runtimeGraph();
        assertTrue(graph.values().remove(changed.getFileName().toString()));
        graph.put(changed, changed.getFileName().toString());
        var empty = Files.createDirectory(work.resolve("empty"));
        callback(changed, "");
        assertTrue(verify(empty, graph).inventory().dependencies.containsKey(
                "org/springframework/messaging/core/CachingDestinationResolverProxy"));
        callback(changed, "jdbc.update(\"insert into tasks values (1)\");");
        var failure = assertThrows(MojoFailureException.class, () -> verify(empty, graph));
        assertTrue(failure.getMessage().contains("SK002: org.springframework.messaging.core."
                + "CachingDestinationResolverProxy.afterPropertiesSet"), failure.getMessage());
    }

    private void callback(Path changed, String body) throws Exception {
        var classes = compile("""
                package org.springframework.messaging.core;
                class CachingDestinationResolverProxy implements org.springframework.beans.factory.InitializingBean {
                    org.springframework.jdbc.core.JdbcTemplate jdbc;
                    public void afterPropertiesSet() { %s }
                }
                """.formatted(body));
        String entry = "org/springframework/messaging/core/CachingDestinationResolverProxy.class";
        try (var jar = new JarOutputStream(Files.newOutputStream(changed))) {
            jar.putNextEntry(new JarEntry(entry));
            Files.copy(classes.resolve(entry), jar);
        }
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
