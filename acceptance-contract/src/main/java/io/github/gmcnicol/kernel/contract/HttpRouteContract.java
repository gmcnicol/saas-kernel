package io.github.gmcnicol.kernel.contract;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.lang.reflect.Method;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.HashSet;
import java.util.List;
import java.util.TreeMap;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Pair an unauthenticated denial with a real authenticated request for every declared route. */
public interface HttpRouteContract {
    @Target(ElementType.TYPE)
    @Retention(RetentionPolicy.RUNTIME)
    @interface Covers { String[] value(); }

    record Registration(String verb, String pattern, Method handler) {}

    List<Registration> registeredRoutes();
    int applicationPort();
    String otherTenantAuthorization();
    String otherActorAuthorization();
    void exerciseRoutes(Probe probe) throws Exception;

    @Test default void checksEveryProtectedRoute() throws Exception {
        var probe = new Probe(this, getClass().getAnnotation(Covers.class).value());
        var before = registrations();
        exerciseRoutes(probe);
        assertTrue(probe.remaining.isEmpty(), () -> "SK009: exercise missing routes " + probe.remaining);
        if (Boolean.getBoolean("kernel.conformance")) {
            assertEquals(before, registrations(), "SK006: HTTP registrations changed during the route checks");
            ContractListener.observedMappings(before);
        }
    }

    private String registrations() {
        if (!Boolean.getBoolean("kernel.conformance")) return "";
        var methods = new TreeMap<String, String>();
        for (var mapping : registeredRoutes()) {
            var handler = mapping.handler();
            String route = mapping.verb() + " " + mapping.pattern();
            String id = handler.getDeclaringClass().getName() + "." + handler.getName()
                    + java.lang.invoke.MethodType.methodType(handler.getReturnType(), handler.getParameterTypes()).descriptorString();
            assertNull(methods.put(route, id), "SK006: ambiguous HTTP registration");
        }
        return methods.toString();
    }

    final class Probe {
        private final HttpClient client = HttpClient.newHttpClient();
        private final Set<String> remaining;

        private final HttpRouteContract application;

        private Probe(HttpRouteContract application, String[] routes) {
            this.application = application;
            remaining = new HashSet<>(Set.of(routes));
            assertFalse(remaining.isEmpty());
        }

        public HttpResponse<String> send(HttpRequest request, Runnable assertNoEffects) throws Exception {
            var uri = request.uri();
            assertTrue(Set.of("localhost", "127.0.0.1", "::1", "[::1]").contains(uri.getHost()));
            assertEquals(application.applicationPort(), uri.getPort(), "SK009: probe the running Application");
            assertTrue(request.headers().firstValue("Authorization").isPresent());
            var anonymous = HttpRequest.newBuilder(request, (name, value) -> !name.equalsIgnoreCase("Authorization")).build();
            int status = client.send(anonymous, HttpResponse.BodyHandlers.discarding()).statusCode();
            assertTrue(status == 401 || status == 403, "SK009: expected denied HTTP request");
            assertNoEffects.run();
            if (Boolean.getBoolean("kernel.conformance")) {
                String otherTenant = application.otherTenantAuthorization();
                String otherActor = application.otherActorAuthorization();
                assertTrue(!otherTenant.equals(otherActor), "SK009: use distinct test identities");
                deny(request, otherTenant, assertNoEffects);
                if (!request.method().equals("GET")) deny(request, otherActor, assertNoEffects);
            }
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(2, response.statusCode() / 100, "SK009: expected successful HTTP request");
            var matches = remaining.stream().filter(route -> matches(route, request.method() + " " + uri.getRawPath())).toList();
            assertEquals(1, matches.size(), "SK009: expected one unambiguous route for request");
            remaining.remove(matches.getFirst());
            return response;
        }

        private void deny(HttpRequest request, String credentials, Runnable assertNoEffects) throws Exception {
            assertTrue(!credentials.isBlank() && !credentials.equals(request.headers().firstValue("Authorization").orElseThrow()),
                    "SK009: use a different authenticated caller");
            var denied = HttpRequest.newBuilder(request, (name, value) -> !name.equalsIgnoreCase("Authorization"))
                    .header("Authorization", credentials).build();
            int status = client.send(denied, HttpResponse.BodyHandlers.discarding()).statusCode();
            assertEquals(403, status, "SK009: expected a forbidden request from another tenant or actor");
            assertNoEffects.run();
        }

        private static boolean matches(String template, String actual) {
            String[] parts = template.split("/", -1);
            String[] path = actual.split("/", -1);
            if (parts.length != path.length) return false;
            for (int i = 0; i < parts.length; i++) {
                if (parts[i].matches("\\{\\w+}")) {
                    if (path[i].isEmpty()) return false;
                } else if (!parts[i].equals(path[i])) return false;
            }
            return true;
        }
    }
}
