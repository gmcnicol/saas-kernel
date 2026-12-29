package io.github.gmcnicol.kernel.contract;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Pair an unauthenticated denial with a real authenticated request for every declared route. */
public interface HttpRouteContract {
    @Target(ElementType.TYPE)
    @Retention(RetentionPolicy.RUNTIME)
    @interface Covers { String[] value(); }

    void exerciseRoutes(Probe probe) throws Exception;

    @Test default void checksEveryProtectedRoute() throws Exception {
        var probe = new Probe(getClass().getAnnotation(Covers.class).value());
        exerciseRoutes(probe);
        assertTrue(probe.remaining.isEmpty(), () -> "SK009: exercise missing routes " + probe.remaining);
    }

    final class Probe {
        private final HttpClient client = HttpClient.newHttpClient();
        private final Set<String> remaining;

        private Probe(String[] routes) {
            remaining = new HashSet<>(Set.of(routes));
            assertFalse(remaining.isEmpty());
        }

        public HttpResponse<String> send(HttpRequest request, Runnable assertNoEffects) throws Exception {
            var uri = request.uri();
            assertTrue(Set.of("localhost", "127.0.0.1", "::1", "[::1]").contains(uri.getHost()));
            assertTrue(request.headers().firstValue("Authorization").isPresent());
            var anonymous = HttpRequest.newBuilder(request, (name, value) -> !name.equalsIgnoreCase("Authorization")).build();
            int status = client.send(anonymous, HttpResponse.BodyHandlers.discarding()).statusCode();
            assertTrue(status == 401 || status == 403, "SK009: expected denied HTTP request");
            assertNoEffects.run();
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(2, response.statusCode() / 100, "SK009: expected successful HTTP request");
            var matches = remaining.stream().filter(route -> matches(route, request.method() + " " + uri.getRawPath())).toList();
            assertEquals(1, matches.size(), "SK009: expected one unambiguous route for request");
            remaining.remove(matches.getFirst());
            return response;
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
