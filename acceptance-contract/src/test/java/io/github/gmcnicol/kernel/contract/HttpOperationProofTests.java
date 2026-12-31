package io.github.gmcnicol.kernel.contract;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import io.github.gmcnicol.kernel.contract.HttpOperationProof.Violation;
import io.github.gmcnicol.kernel.contract.HttpRouteContract.Scenario;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class HttpOperationProofTests {
    @Test void aForbiddenStatusCannotHideEitherOutputChannel() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                if (path.equals("/header")) exchange.getResponseHeaders().add("X-Extra", "synthetic-canary");
                byte[] body = "synthetic-canary".getBytes(UTF_8);
                boolean leak = path.equals("/body");
                exchange.sendResponseHeaders(403, leak ? body.length : -1);
                if (leak) exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try (var client = HttpClient.newHttpClient()) {
            for (String path : List.of("/empty", "/body", "/header")) {
                var uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path);
                var response = client.send(HttpRequest.newBuilder(uri).build(), HttpResponse.BodyHandlers.ofByteArray());
                assertEquals(403, response.statusCode());
                if (path.equals("/empty")) HttpOperationProof.checkDenial(response);
                else {
                    var error = assertThrows(Violation.class, () -> HttpOperationProof.checkDenial(response));
                    assertTrue(error.getMessage().contains(path.substring(1)));
                    assertFalse(error.getMessage().contains("synthetic-canary"));
                }
            }
        } finally {
            server.stop(0);
        }
    }

    @Test void aMatchingStatusOrIdentityCannotReplaceTheExpectedActorAndExactBody() {
        var offer = UUID.randomUUID();
        var scenario = new Scenario(null, null, null, null, null, null, null, null, null,
                id -> List.of("offer:" + id), null, null, null, null);
        HttpOperationProof.checkActor("owner", "owner");
        assertThrows(Violation.class, () -> HttpOperationProof.checkActor("owner", "other"));
        HttpOperationProof.checkBody(("offer:" + offer).getBytes(UTF_8), scenario, offer);
        for (String body : List.of("offer:" + UUID.randomUUID(), "offer:" + offer + "synthetic-canary")) {
            var error = assertThrows(Violation.class, () -> HttpOperationProof.checkBody(body.getBytes(UTF_8), scenario, offer));
            assertFalse(error.getMessage().contains("synthetic-canary"));
        }
        assertThrows(Violation.class, () -> HttpOperationProof.checkBody(new byte[]{(byte) 0xff}, scenario, offer));
    }
}
