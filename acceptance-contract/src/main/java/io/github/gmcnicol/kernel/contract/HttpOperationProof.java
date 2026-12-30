package io.github.gmcnicol.kernel.contract;

import static io.github.gmcnicol.kernel.contract.HttpRouteContract.identity;
import static org.junit.jupiter.api.Assertions.*;

import io.github.gmcnicol.kernel.application.ActionType;
import io.github.gmcnicol.kernel.application.IntentStatus;
import io.github.gmcnicol.kernel.application.Kernel;
import io.github.gmcnicol.kernel.contract.HttpRouteContract.Scenario;
import io.github.gmcnicol.kernel.semanticpack.TypedApplicabilityPolicy;
import io.github.gmcnicol.kernel.semanticpack.TypedEventProjector;
import io.github.gmcnicol.kernel.semanticpack.TypedIntentHandler;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Predicate;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.jdbc.core.JdbcTemplate;

/** One real MVC dispatch per variant. Evidence is emitted only after every effect has been checked. */
final class HttpOperationProof {
    static final class Violation extends AssertionError {
        private Violation(String detail) { super("SK009: " + detail); }
    }

    private final HttpRouteContract app;
    private final JdbcTemplate db;
    private java.lang.reflect.Method expectedHandler;
    private final Kernel kernel;
    private final HttpClient client = HttpClient.newHttpClient();

    HttpOperationProof(HttpRouteContract app, JdbcTemplate db, Kernel kernel) {
        this.app = app;
        this.db = db;
        this.kernel = kernel;
    }

    String exercise(String route, ActionType<?, ?, ?> action, Scenario s, boolean enabled) throws Exception {
        var request = s.request();
        var uri = request.uri();
        assertTrue(Set.of("localhost", "127.0.0.1", "::1", "[::1]").contains(uri.getHost())
                && uri.getPort() == app.applicationPort() && "http".equals(uri.getScheme()),
                "SK009: probe the running Application");
        boolean worker = request.method().equals("POST");
        String actual = request.method() + " " + uri.getRawPath();
        assertEquals(worker ? route.replaceFirst("\\{\\w+}", s.offer().toString()) : route, actual,
                "SK009: wrong request path");
        var credentials = request.headers().allValues("Authorization");
        assertTrue(credentials.size() == 1 && !credentials.getFirst().isBlank());
        var unchanged = new OperationState(db);
        var handlers = app.registeredRoutes().stream()
                .filter(r -> route.equals(r.verb() + " " + r.pattern())).toList();
        assertEquals(1, handlers.size(), "SK009: ambiguous dispatch");
        expectedHandler = handlers.getFirst().handler();
        deny(request, null, unchanged, enabled);
        if (enabled) {
            String tenant = app.otherTenantAuthorization();
            String actor = app.otherActorAuthorization();
            assertTrue(!tenant.isBlank() && !actor.isBlank() && !tenant.equals(actor)
                    && !credentials.contains(tenant) && !credentials.contains(actor), "SK009: use distinct test identities");
            deny(request, tenant, unchanged, true);
            if (worker) {
                deny(request, actor, unchanged, true);
                String checksum = db.queryForObject("select authorisation_bundle_checksum from kernel.typed_action_offer where id=?",
                        String.class, s.offer());
                changeBundle(s, "0".repeat(64));
                deny(request, credentials.getFirst(), new OperationState(db), true);
                changeBundle(s, checksum);
            } else {
                // Another permitted actor must receive a distinct offer bound to that actor.
                assertNotEquals(app.otherActorId(), s.actor().id());
                allowed(withCredentials(request, actor), s, action, app.otherActorId(), true);
            }
            s.staleSource().accept(true);
            deny(request, credentials.getFirst(), new OperationState(db), true);
            s.staleSource().accept(false);
        }

        var observation = allowed(request, s, action, s.actor().id(), enabled);
        if (!enabled) return "";
        var targets = new TreeSet<>(Set.of(s.projectionTable()));
        if (worker) {
            targets.add(s.candidateTable());
            var replay = new OperationState(db);
            var response = send(request);
            var dispatch = app.takeDispatch();
            assertTrue(expectedHandler.equals(dispatch.handler()) && s.actor().id().equals(dispatch.actor()));
            headers(response, false);
            checkBody(response.body(), s, s.offer());
            replay.expect(Map.of());
            worker(s, action);
        }
        var event = action.eventTypes().getFirst();
        return String.join("|", route, observation.handler(), worker ? "accept-worker" : "present", action.qualifiedName(),
                action.projectionType().qualifiedName() + "@" + action.projectionType().contractVersion(),
                action.candidateType().qualifiedName() + "@" + action.candidateType().contractVersion(),
                event.qualifiedName() + "@" + event.contractVersion(),
                factory(TypedApplicabilityPolicy.class, bean -> bean.actionType() == action),
                factory(TypedIntentHandler.class, bean -> bean.actionType() == action),
                factory(TypedEventProjector.class, bean -> bean.eventType() == event),
                observation.pack(), observation.bundle(), targets.toString());
    }

    private <T> String factory(Class<T> type, Predicate<T> matches) {
        var context = app.application();
        var names = context.getBeansOfType(type).entrySet().stream().filter(e -> matches.test(e.getValue())).toList();
        assertEquals(1, names.size(), "SK009: require one registered implementation");
        var definition = (RootBeanDefinition) context.getBeanFactory().getMergedBeanDefinition(names.getFirst().getKey());
        return identity(definition.getResolvedFactoryMethod());
    }

    private void changeBundle(Scenario s, String checksum) {
        assertEquals(1, db.update("update kernel.typed_action_offer set authorisation_bundle_checksum=? where id=?",
                checksum, s.offer()));
    }

    private record Observation(String handler, String pack, String bundle) {}

    private Observation allowed(HttpRequest request, Scenario s, ActionType<?, ?, ?> action, String actor, boolean enabled)
            throws Exception {
        boolean worker = request.method().equals("POST");
        var before = new OperationState(db);
        var response = send(request);
        var dispatch = app.takeDispatch();
        if (!actor.equals(dispatch.actor())) throw new Violation("wrong authenticated actor");
        if (!expectedHandler.equals(dispatch.handler())) throw new Violation("wrong HTTP handler");
        before.expect(worker ? Map.of("kernel.typed_intent", 1, "kernel.typed_intent_audit", 1, "public." + s.candidateTable(), 1)
                : Map.of("kernel.typed_action_offer", 1));
        var rows = db.queryForList("""
                select id, semantic_pack_checksum, authorisation_bundle_checksum from kernel.typed_action_offer
                where tenant_id=? and evaluation_snapshot_id=? and principal_type=? and principal_id=? and subject_id=?
                and action_id=? and policy_id=? and payload_type=? and payload_contract_version=?
                order by authorised_at desc limit 1
                """, s.tenant(), s.snapshot(), s.actor().type(), actor, s.subject(), action.qualifiedName(),
                action.qualifiedName() + ".applicability", action.candidateType().qualifiedName(), action.candidateType().contractVersion());
        assertEquals(1, rows.size(), "SK009: wrong Action Offer or actor/tenant binding");
        var row = rows.getFirst();
        var offer = (UUID) row.get("id");
        if (worker) {
            assertEquals(s.offer(), offer);
            assertEquals(1, db.queryForObject("""
                    select count(*) from kernel.typed_intent where id=? and tenant_id=? and action_offer_id=?
                    and subject_id=? and action_id=? and status='PENDING'
                    """, Integer.class, s.intent(), s.tenant(), offer, s.subject(), action.qualifiedName()),
                    "SK009: wrong pending intent");
            s.checkState().accept(false);
        }
        checkBody(response.body(), s, offer);
        if (enabled) headers(response, false);
        return new Observation(identity(dispatch.handler()), (String) row.get("semantic_pack_checksum"),
                (String) row.get("authorisation_bundle_checksum"));
    }

    private static void checkBody(String body, Scenario scenario, UUID offer) {
        UUID expected = scenario.intent() == null ? offer : scenario.intent();
        if (!body.contains(expected.toString())) throw new Violation("wrong response identity");
        for (String template : scenario.expectedBodies().apply(offer)) {
            String pattern = java.util.regex.Pattern.quote(template).replace("{uuid}",
                    "\\E[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}\\Q");
            if (body.matches(pattern)) return;
        }
        throw new Violation("unexpected disclosure");
    }

    private HttpResponse<String> send(HttpRequest request) throws Exception {
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), "SK009: expected successful request");
        return response;
    }

    private void worker(Scenario s, ActionType<?, ?, ?> action) {
        var now = Instant.now().plusSeconds(1);
        UUID token = UUID.randomUUID();
        assertEquals(s.intent(), db.queryForObject("""
                select intent_id from kernel.claim_due_typed_intent(?,now()+interval '1 second',now(),now()+interval '1 minute')
                """, UUID.class, token));
        var leased = new OperationState(db);
        assertTrue(kernel.processNext(now).isEmpty(), "SK009: live worker lease stolen");
        leased.expect(Map.of());
        assertEquals(1, db.update("update kernel.typed_intent set lease_until=now()-interval '1 second' where id=? and lease_token=?",
                s.intent(), token));
        s.failOnce().run();
        var retry = new OperationState(db);
        var failed = kernel.processNext(now).orElseThrow();
        assertEquals(s.intent(), failed.id());
        assertEquals(IntentStatus.RETRY_WAIT, failed.status(), "SK009: retry the reclaimed intent");
        retry.expect(Map.of("kernel.typed_intent_audit", 2), "kernel.typed_intent");
        var pending = new OperationState(db);
        assertTrue(kernel.processNext(now).isEmpty(), "SK009: premature retry");
        pending.expect(Map.of());
        var completed = kernel.processNext(now.plusSeconds(61)).orElseThrow();
        assertEquals(s.intent(), completed.id());
        assertEquals(IntentStatus.SUCCEEDED, completed.status(), "SK009: recover the same intent");
        pending.expect(Map.of("kernel.typed_intent_audit", 2, "kernel.typed_event", 1, "kernel.typed_projected_state", 1),
                "kernel.typed_intent", "public." + s.candidateTable(), "public." + s.projectionTable());
        var events = kernel.findIntentEvents(s.tenant(), s.intent());
        assertEquals(1, events.size(), "SK009: expected one event");
        var event = action.eventTypes().getFirst();
        assertTrue(events.getFirst().eventType().equals(event.qualifiedName())
                && events.getFirst().contractVersion() == event.contractVersion(), "SK009: wrong event");
        s.checkState().accept(true);
        var committed = new OperationState(db);
        assertTrue(kernel.processNext(now.plusSeconds(120)).isEmpty(), "SK009: duplicate worker execution");
        committed.expect(Map.of());
    }

    private static HttpRequest withCredentials(HttpRequest request, String credentials) {
        var builder = HttpRequest.newBuilder(request, (name, value) -> !name.equalsIgnoreCase("Authorization"));
        if (credentials != null) builder.header("Authorization", credentials);
        return builder.build();
    }

    private void deny(HttpRequest request, String credentials, OperationState before, boolean enabled) throws Exception {
        var response = client.send(withCredentials(request, credentials), HttpResponse.BodyHandlers.ofByteArray());
        assertTrue(response.statusCode() == 403 || credentials == null && response.statusCode() == 401,
                "SK009: expected denied HTTP request");
        if (enabled) {
            if (response.body().length != 0) throw new Violation("non-empty denial body");
            headers(response, true);
            if (credentials != null && !expectedHandler.equals(app.takeDispatch().handler())) {
                throw new Violation("wrong denied HTTP handler");
            }
        }
        before.expect(Map.of());
    }

    static void headers(HttpResponse<?> response, boolean denial) {
        response.headers().map().forEach((name, values) -> {
            String value = values.getFirst();
            boolean valid = switch (name) {
                case "date" -> value.matches("[A-Z][a-z]{2}, \\d{1,2} [A-Z][a-z]{2} \\d{4} \\d\\d:\\d\\d:\\d\\d GMT");
                case "content-length" -> denial ? value.equals("0") : value.matches("\\d+");
                case "content-type" -> !denial && value.matches("text/(html|event-stream)(;charset=UTF-8)?");
                case "transfer-encoding" -> !denial && value.equals("chunked");
                case "cache-control" -> value.equals("no-cache, no-store, max-age=0, must-revalidate");
                case "expires", "x-xss-protection" -> value.equals("0");
                case "pragma" -> value.equals("no-cache");
                case "x-content-type-options" -> value.equals("nosniff");
                case "x-frame-options" -> value.equals("DENY");
                case "www-authenticate" -> response.statusCode() == 401 && value.equals("Basic realm=\"Realm\", charset=\"UTF-8\"");
                case "set-cookie" -> response.statusCode() == 401 && value.matches("JSESSIONID=[A-F0-9]{32}; Path=/; HttpOnly");
                default -> false;
            };
            if (values.size() != 1 || !valid) throw new Violation("unexpected response header");
        });
    }
}
