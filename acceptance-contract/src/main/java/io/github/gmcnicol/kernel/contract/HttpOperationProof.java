package io.github.gmcnicol.kernel.contract;

import static io.github.gmcnicol.kernel.contract.HttpRouteContract.identity;
import static org.junit.jupiter.api.Assertions.*;

import io.github.gmcnicol.kernel.application.ActionType;
import io.github.gmcnicol.kernel.application.IntentFailureReason;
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
        if (enabled && ContractListener.review().scoped()) scope(s, action);
        var request = s.request();
        var uri = request.uri();
        assertTrue(Set.of("localhost", "127.0.0.1", "::1", "[::1]").contains(uri.getHost())
                && uri.getPort() == app.applicationPort() && "http".equals(uri.getScheme()),
                "SK009: probe the running Application");
        boolean worker = request.method().equals("POST");

        var credentials = request.headers().allValues("Authorization");
        assertTrue(credentials.size() == 1 && !credentials.getFirst().isBlank());
        var unchanged = new OperationState(db);
        var handlers = app.registeredRoutes().stream()
                .filter(r -> route.equals(r.key())).toList();
        assertEquals(1, handlers.size(), "SK009: ambiguous dispatch");
        var registration = handlers.getFirst();
        expectedHandler = registration.handler();
        assertEquals(registration.verb(), request.method(), "SK009: wrong request method");
        String pattern = registration.pattern();
        assertEquals(worker ? pattern.replaceFirst("\\{\\w+}", s.offer().toString()) : pattern, uri.getRawPath(),
                "SK009: wrong request path");
        MvcRoutes.checkRequest(registration, request);
        var results = new java.util.StringJoiner(",");
        deny(request, null, unchanged, enabled);
        results.add("anonymous");
        Observation alternate = null;
        if (enabled) {
            String tenant = app.otherTenantAuthorization();
            String actor = app.otherActorAuthorization();
            assertTrue(!tenant.isBlank() && !actor.isBlank() && !tenant.equals(actor)
                    && !credentials.contains(tenant) && !credentials.contains(actor), "SK009: use distinct test identities");
            assertNotEquals(app.otherActorId(), s.actor().id());
            var tenantActor = deny(request, tenant, unchanged, true);
            if (tenantActor == null || tenantActor.isBlank() || tenantActor.equals(s.actor().id())
                    || tenantActor.equals(app.otherActorId())) throw new Violation("wrong cross-tenant actor");
            results.add("tenant");
            if (worker) {
                checkActor(app.otherActorId(), deny(request, actor, unchanged, true));
                // Isolate tenant denial: a mismatched actor alone would also reject the original request.
                String bind = "update kernel.typed_action_offer set principal_id=? where id=? and principal_id=?";
                assertEquals(1, db.update(bind, tenantActor, s.offer(), s.actor().id()));
                try {
                    checkActor(tenantActor, deny(request, tenant, new OperationState(db), true));
                } finally {
                    assertEquals(1, db.update(bind, s.actor().id(), s.offer(), tenantActor));
                }
                results.add("actor").add("tenant-only");
                String checksum = db.queryForObject("select authorisation_bundle_checksum from kernel.typed_action_offer where id=?",
                        String.class, s.offer());
                changeBundle(s, "0".repeat(64));
                try {
                    checkActor(s.actor().id(), deny(request, credentials.getFirst(), new OperationState(db), true));
                } finally {
                    changeBundle(s, checksum);
                }
                results.add("changed-authority");
            } else {
                // Another permitted actor must receive a distinct offer bound to that actor.
                alternate = allowed(withCredentials(request, actor), s, action, app.otherActorId(), true);
                results.add("actor");
                String pack = "update kernel.typed_evaluation_snapshot set semantic_pack_checksum=? where id=?";
                assertEquals(1, db.update(pack, "0".repeat(64), s.snapshot()));
                try {
                    checkActor(s.actor().id(), deny(request, credentials.getFirst(), new OperationState(db), true));
                } finally {
                    assertEquals(1, db.update(pack, alternate.pack(), s.snapshot()));
                }
                results.add("stale-pack");
            }
            s.staleSource().accept(true);
            try {
                checkActor(s.actor().id(), deny(request, credentials.getFirst(), new OperationState(db), true));
            } finally {
                s.staleSource().accept(false);
            }
            results.add("stale-source");
            if (worker) {
                deniedRetry(route, s, action, false);
                results.add("stale-retry");
                deniedRetry(route, s, action, true);
                results.add("obsolete-authority-retry");
            }
        }

        var observation = allowed(request, s, action, s.actor().id(), enabled);
        if (!enabled) return "";
        if (alternate != null && !observation.equals(alternate)) throw new Violation("inconsistent offer authority");
        results.add("exact-output").add("no-extra-effects");
        var targets = new TreeSet<>(Set.of(s.projectionTable()));
        if (worker) {
            targets.add(s.candidateTable());
            var replay = new OperationState(db);
            var response = send(request);
            var dispatch = app.takeDispatch();
            checkActor(s.actor().id(), dispatch.actor());
            if (!expectedHandler.equals(dispatch.handler())) throw new Violation("wrong replay handler");
            headers(response, false);
            checkBody(response.body(), s, s.offer());
            replay.expect(Map.of());
            results.add("replay");
            // Trace context is part of Kernel request identity. Change it, not the authenticated principal.
            var conflicting = HttpRequest.newBuilder(request, (name, value) -> !name.equalsIgnoreCase("traceparent"))
                    .header("traceparent", "00-0123456789abcdef0123456789abcdef-0123456789abcdef-01").build();
            var conflict = client.send(conflicting, HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(409, conflict.statusCode(), "SK009: conflicting Intent must not be accepted");
            checkDenial(conflict);
            var rejected = app.takeDispatch();
            checkActor(s.actor().id(), rejected.actor());
            assertEquals(expectedHandler, rejected.handler());
            replay.expect(Map.of());
            results.add("conflict");
            worker(s, action, results);
        } else results.add("fresh-bound-offer");
        var events = ContractListener.review().events(action);
        var eventTypes = events.stream().map(name -> action.eventTypes().stream()
                .filter(event -> event.qualifiedName().equals(name)).findFirst().orElseThrow()).toList();
        return String.join("|", route, observation.handler(), worker ? "accept-worker" : "present", action.qualifiedName(),
                action.projectionType().qualifiedName() + "@" + action.projectionType().contractVersion(),
                action.candidateType().qualifiedName() + "@" + action.candidateType().contractVersion(),
                String.join(",", eventTypes.stream().map(e -> e.qualifiedName() + "@" + e.contractVersion()).toList()),
                factory(TypedApplicabilityPolicy.class, bean -> bean.actionType() == action),
                factory(TypedIntentHandler.class, bean -> bean.actionType() == action),
                String.join(",", eventTypes.stream().map(event ->
                        factory(TypedEventProjector.class, bean -> bean.eventType() == event)).toList()),
                observation.pack(), observation.bundle(), targets.toString(), results.toString());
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

    static void checkActor(String expected, String actual) {
        if (!expected.equals(actual)) throw new Violation("wrong authenticated actor");
    }

    private Observation allowed(HttpRequest request, Scenario s, ActionType<?, ?, ?> action, String actor, boolean enabled)
            throws Exception {
        boolean worker = request.method().equals("POST");
        var before = new OperationState(db);
        var previous = worker ? List.<UUID>of() : db.queryForList(
                "select id from kernel.typed_action_offer where evaluation_snapshot_id=?", UUID.class, s.snapshot());
        if (worker && db.queryForObject("select count(*) from kernel.typed_intent where id=?", Integer.class, s.intent()) != 0) {
            throw new Violation("pre-existing intent");
        }
        var response = send(request);
        var dispatch = app.takeDispatch();
        checkActor(actor, dispatch.actor());
        if (!expectedHandler.equals(dispatch.handler())) throw new Violation("wrong HTTP handler");
        before.expect(worker ? Map.of("kernel.typed_intent", 1, "kernel.typed_intent_audit", 1, "public." + s.candidateTable(), 1)
                : Map.of("kernel.typed_action_offer", 1));
        var rows = db.queryForList("""
                select o.id, o.semantic_pack_checksum, o.authorisation_bundle_checksum from kernel.typed_action_offer o
                join kernel.typed_evaluation_snapshot e on e.id=o.evaluation_snapshot_id and e.tenant_id=o.tenant_id
                  and e.subject_type=o.subject_type and e.subject_id=o.subject_id and e.state_version=o.state_version
                  and e.state_checksum=o.state_checksum and e.semantic_pack_checksum=o.semantic_pack_checksum
                where o.tenant_id=? and e.id=? and o.principal_type=? and o.principal_id=? and o.subject_id=?
                  and o.action_id=? and o.policy_id=? and o.payload_type=? and o.payload_contract_version=?
                  and e.projection_type=? and e.projection_contract_version=?
                """, s.tenant(), s.snapshot(), s.actor().type(), actor, s.subject(), action.qualifiedName(),
                action.qualifiedName() + ".applicability", action.candidateType().qualifiedName(), action.candidateType().contractVersion(),
                action.projectionType().qualifiedName(), action.projectionType().contractVersion()).stream()
                .filter(row -> worker ? s.offer().equals(row.get("id")) : !previous.contains(row.get("id"))).toList();
        assertEquals(1, rows.size(), "SK009: wrong Action Offer or actor/tenant binding");
        var row = rows.getFirst();
        var offer = (UUID) row.get("id");
        if (worker) {
            assertEquals(s.offer(), offer);
            assertEquals(1, db.queryForObject("""
                    select count(*) from kernel.typed_intent where id=? and tenant_id=? and action_offer_id=?
                    and subject_id=? and action_id=? and status='PENDING' and attempt_count=0
                    and projection_type=? and projection_contract_version=? and payload_type=? and payload_contract_version=?
                    """, Integer.class, s.intent(), s.tenant(), offer, s.subject(), action.qualifiedName(),
                    action.projectionType().qualifiedName(), action.projectionType().contractVersion(),
                    action.candidateType().qualifiedName(), action.candidateType().contractVersion()),
                    "SK009: wrong pending intent");
            if (enabled) candidate(s, action, false);
            s.checkState().accept(false);
        }
        checkBody(response.body(), s, offer);
        if (enabled) headers(response, false);
        return new Observation(identity(dispatch.handler()), (String) row.get("semantic_pack_checksum"),
                (String) row.get("authorisation_bundle_checksum"));
    }

    static void checkBody(byte[] bytes, Scenario scenario, UUID offer) {
        String body = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
        if (!java.util.Arrays.equals(bytes, body.getBytes(java.nio.charset.StandardCharsets.UTF_8))) {
            throw new Violation("invalid response encoding");
        }
        UUID expected = scenario.intent() == null ? offer : scenario.intent();
        if (!body.contains(expected.toString())) throw new Violation("wrong response identity");
        for (String template : scenario.expectedBodies().apply(offer)) {
            String pattern = java.util.regex.Pattern.quote(template).replace("{uuid}",
                    "\\E[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}\\Q");
            if (body.matches(pattern)) return;
        }
        throw new Violation("unexpected disclosure");
    }

    private HttpResponse<byte[]> send(HttpRequest request) throws Exception {
        var response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, response.statusCode(), "SK009: expected successful request");
        return response;
    }

    private void deniedRetry(String route, Scenario original, ActionType<?, ?, ?> action, boolean obsolete) throws Exception {
        var s = app.prepare(route, action);
        assertTrue(original.request().uri().equals(s.request().uri()) && "POST".equals(s.request().method())
                && original.tenant().equals(s.tenant()) && original.actor().equals(s.actor())
                && original.offer().equals(s.offer()) && !original.intent().equals(s.intent()));
        assertEquals(original.request().headers().allValues("Content-Type"), s.request().headers().allValues("Content-Type"));
        var accepted = allowed(s.request(), s, action, s.actor().id(), true);
        s.failOnce().run();
        var before = new OperationState(db);
        var now = Instant.now().plusSeconds(1);
        var failed = kernel.processNext(now).orElseThrow();
        assertEquals(s.intent(), failed.id());
        assertEquals(IntentStatus.RETRY_WAIT, failed.status());
        before.expect(Map.of("kernel.typed_intent_audit", 2), "kernel.typed_intent");
        if (obsolete) changeBundle(s, "0".repeat(64));
        else s.staleSource().accept(true);
        try {
            var pending = new OperationState(db);
            var terminal = kernel.processNext(now.plusSeconds(61)).orElseThrow();
            assertEquals(s.intent(), terminal.id());
            assertEquals(s.offer(), terminal.actionOfferId());
            assertEquals(obsolete ? IntentStatus.FAILED : IntentStatus.STALE, terminal.status());
            assertEquals(obsolete ? IntentFailureReason.AUTHORISATION_DENIED : IntentFailureReason.STATE_OR_SEMANTIC_STALE,
                    terminal.failureReason().orElseThrow());
            pending.expectDiscard(s.candidateTable());
            assertEquals(0, db.queryForObject("select count(*) from " + s.candidateTable()
                    + " where tenant_id=? and intent_id=?", Integer.class, s.tenant(), s.intent()));
            var done = new OperationState(db);
            assertTrue(kernel.processNext(now.plusSeconds(120)).isEmpty());
            done.expect(Map.of());
        } finally {
            if (obsolete) changeBundle(s, accepted.bundle());
            else s.staleSource().accept(false);
        }
    }

    private void worker(Scenario s, ActionType<?, ?, ?> action, java.util.StringJoiner results) {
        var expectedEvents = ContractListener.review().events(action);
        var expected = projection(s, action);
        long initialVersion = (Long) expected.get("state_version");
        var changes = s.expectedState().projectionChanges();
        assertFalse(changes.isEmpty() || !expected.keySet().containsAll(changes.keySet())
                || changes.containsKey("state_version") || changes.containsKey("tenant_id") || changes.containsKey(scope(s, action)[2]));
        for (var change : changes.entrySet()) {
            assertFalse(java.util.Objects.equals(expected.put(change.getKey(), change.getValue()), change.getValue()));
        }
        expected.put("state_version", Math.addExact(initialVersion, expectedEvents.size()));
        var now = Instant.now().plusSeconds(1);
        UUID token = UUID.randomUUID();
        assertEquals(s.intent(), db.queryForObject("""
                select intent_id from kernel.claim_due_typed_intent(?,now()+interval '1 second',now(),now()+interval '1 minute')
                """, UUID.class, token));
        var leased = new OperationState(db);
        assertTrue(kernel.processNext(now).isEmpty(), "SK009: live worker lease stolen");
        leased.expect(Map.of());
        results.add("live-lease");
        assertEquals(1, db.update("update kernel.typed_intent set lease_until=now()-interval '1 second' where id=? and lease_token=?",
                s.intent(), token));
        var projected = app.failAfterProjection(action);
        var retry = new OperationState(db);
        var failed = kernel.processNext(now).orElseThrow();
        assertEquals(s.intent(), failed.id());
        assertEquals(s.offer(), failed.actionOfferId());
        assertEquals(IntentStatus.RETRY_WAIT, failed.status(), "SK009: retry the reclaimed intent");
        projected.run();
        retry.expect(Map.of("kernel.typed_intent_audit", 2), "kernel.typed_intent");
        s.checkState().accept(false);
        results.add("reclaim").add("projection-rollback");
        var pending = new OperationState(db);
        assertTrue(kernel.processNext(now).isEmpty(), "SK009: premature retry");
        pending.expect(Map.of());
        var completed = kernel.processNext(now.plusSeconds(61)).orElseThrow();
        assertEquals(s.intent(), completed.id());
        assertEquals(s.offer(), completed.actionOfferId());
        assertEquals(IntentStatus.SUCCEEDED, completed.status(), "SK009: recover the same intent");
        pending.expect(Map.of("kernel.typed_intent_audit", 2, "kernel.typed_event", expectedEvents.size(),
                        "kernel.typed_projected_state", expectedEvents.size()),
                "kernel.typed_intent", "public." + s.candidateTable(), "public." + s.projectionTable());
        results.add("retry");
        var events = kernel.findIntentEvents(s.tenant(), s.intent());
        assertEquals(expectedEvents, events.stream().map(event -> event.eventType()).toList(), "SK009: wrong Event sequence");
        for (int i = 0; i < events.size(); i++) {
            var receipt = events.get(i);
            assertTrue(receipt.sequence() == i + 1 && receipt.resultingStateVersion() == initialVersion + i + 1
                    && action.eventTypes().stream().anyMatch(event -> event.qualifiedName().equals(receipt.eventType())
                    && event.contractVersion() == receipt.contractVersion()), "SK009: wrong Event receipt");
        }
        assertEquals(List.of("PENDING", "CLAIMED", "CLAIMED", "RETRY_WAIT", "CLAIMED", "SUCCEEDED"),
                db.queryForList("select to_status from kernel.typed_intent_audit where tenant_id=? and intent_id=? order by sequence",
                        String.class, s.tenant(), s.intent()), "SK009: wrong worker history");
        assertEquals(1, db.queryForObject("""
                select count(*) from kernel.typed_intent where tenant_id=? and id=? and action_offer_id=?
                and status='SUCCEEDED' and attempt_count=3 and lease_token is null and lease_until is null
                and next_attempt_at is null and completed_at is not null
                """, Integer.class, s.tenant(), s.intent(), s.offer()), "SK009: wrong committed intent");
        if (!expected.equals(projection(s, action))) throw new Violation("wrong projected row");
        candidate(s, action, true);
        s.checkState().accept(true);
        var committed = new OperationState(db);
        assertTrue(kernel.processNext(now.plusSeconds(120)).isEmpty(), "SK009: duplicate worker execution");
        committed.expect(Map.of());
        results.add("commit").add("audit").add("idempotent");
    }

    private String[] scope(Scenario s, ActionType<?, ?, ?> action) {
        String[] fields = ContractListener.review().scope(action.projectionType().qualifiedName());
        assertTrue(fields[0].equals(s.projectionTable()) && fields[1].equals(s.candidateTable())
                && java.util.Arrays.stream(fields, 0, 4).allMatch(name -> name.matches("[a-z][a-z0-9_]*")),
                "SK009: unsupported operation storage");
        return fields;
    }

    private Map<String, Object> projection(Scenario s, ActionType<?, ?, ?> action) {
        var fields = scope(s, action);
        return new java.util.HashMap<>(db.queryForMap("select * from public." + fields[0]
                + " where tenant_id=? and " + fields[2] + "=?", s.tenant(), s.subject()));
    }

    private void candidate(Scenario s, ActionType<?, ?, ?> action, boolean applied) {
        var fields = scope(s, action);
        var expected = new java.util.HashMap<>(s.expectedState().candidate());
        expected.put("tenant_id", s.tenant());
        expected.put("intent_id", s.intent());
        expected.put(fields[2], s.subject());
        expected.put(fields[3], applied);
        var row = db.queryForMap("select * from public." + fields[1] + " where tenant_id=? and intent_id=?", s.tenant(), s.intent());
        assertTrue(expected.equals(row), "SK009: wrong candidate row");
    }

    private static HttpRequest withCredentials(HttpRequest request, String credentials) {
        var builder = HttpRequest.newBuilder(request, (name, value) -> !name.equalsIgnoreCase("Authorization"));
        if (credentials != null) builder.header("Authorization", credentials);
        return builder.build();
    }

    private String deny(HttpRequest request, String credentials, OperationState before, boolean enabled) throws Exception {
        var response = client.send(withCredentials(request, credentials), HttpResponse.BodyHandlers.ofByteArray());
        assertTrue(response.statusCode() == 403 || credentials == null && response.statusCode() == 401,
                "SK009: expected denied HTTP request");
        if (enabled) checkDenial(response);
        before.expect(Map.of());
        if (!enabled || credentials == null) return null;
        var dispatch = app.takeDispatch();
        if (!expectedHandler.equals(dispatch.handler())) throw new Violation("wrong denied HTTP handler");
        return dispatch.actor();
    }

    static void checkDenial(HttpResponse<byte[]> response) {
        if (response.body().length != 0) throw new Violation("non-empty denial body");
        headers(response, true);
    }

    static void headers(HttpResponse<?> response, boolean denial) {
        if (!denial) {
            String media = response.request().method().equals("POST") ? "text/event-stream" : "text/html";
            String type = response.headers().firstValue("content-type").orElse("");
            if (!type.equals(media) && !type.equals(media + ";charset=UTF-8")) throw new Violation("wrong response media");
        }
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
