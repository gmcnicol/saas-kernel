package io.github.gmcnicol.ledgerling;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import io.github.gmcnicol.kernel.application.ActionType;
import io.github.gmcnicol.kernel.application.Principal;
import io.github.gmcnicol.kernel.application.RetryableIntentException;
import io.github.gmcnicol.kernel.semanticpack.TypedIntentHandler;
import io.github.gmcnicol.kernel.semanticpack.TypedEventProjector;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import io.github.gmcnicol.kernel.contract.HttpRouteContract;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import io.github.gmcnicol.kernel.application.Kernel;
import io.github.gmcnicol.kernel.application.TypedProjectedState;
import io.github.gmcnicol.kernel.application.TypedSubject;
import io.github.gmcnicol.ledgerling.bindings.io.github.gmcnicol.ledgerling.FilingId;
import io.github.gmcnicol.ledgerling.bindings.io.github.gmcnicol.ledgerling.FilingProjection;
import io.github.gmcnicol.ledgerling.bindings.io.github.gmcnicol.ledgerling.LedgerlingActions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "management.server.port=0", "kernel.intent-worker.polling-interval=5m"})
@Import(ApplicationBootTests.TestUsers.class)
@HttpRouteContract.Covers({"GET /presentation/ledgerling", "POST /presentation/intents/{offerId}"})
class ApplicationBootTests implements HttpRouteContract {

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer(DockerImageName.parse("postgres:18-alpine"))
            .withInitScript("postgres-init.sql");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", postgres::getJdbcUrl);
        properties.add("spring.datasource.username", () -> "kernel_test_login");
        properties.add("spring.datasource.password", () -> "kernel-test");
        properties.add("spring.flyway.url", postgres::getJdbcUrl);
        properties.add("spring.flyway.user", postgres::getUsername);
        properties.add("spring.flyway.password", postgres::getPassword);
        properties.add("spring.security.user.password", () -> "test-password");
    }

    @LocalManagementPort int managementPort;
    @LocalServerPort int serverPort;
    @Autowired JdbcTemplate runtimeJdbc;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired LedgerlingFilingQueries filings;
    @Autowired Kernel kernel;

    @Autowired org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping requestMappingHandlerMapping;

    @Override public java.util.List<Registration> registeredRoutes() {
        var routes = new java.util.ArrayList<Registration>();
        var origin = LedgerlingPresentationController.class.getProtectionDomain().getCodeSource();
        requestMappingHandlerMapping.getHandlerMethods().forEach((mapping, handler) -> {
            if (!origin.equals(handler.getBeanType().getProtectionDomain().getCodeSource())) return;
            var verbs = mapping.getMethodsCondition().getMethods();
            assertThat(verbs).as("SK006: specify an HTTP method").isNotEmpty();
            for (var verb : verbs) {
                for (String pattern : mapping.getPatternValues()) {
                    routes.add(new Registration(verb.name(), pattern, handler.getMethod()));
                }
            }
        });
        return routes;
    }

    @Override public int applicationPort() { return serverPort; }
    @Override public String otherTenantAuthorization() { return basic("other-tenant"); }
    @Override public String otherActorAuthorization() { return basic("other-accountant"); }

    @Autowired ConfigurableApplicationContext context;
    @Autowired TestUsers users;
    @MockitoSpyBean(name = "recordRecordsReceivedHandler") TypedIntentHandler<?, ?, ?> recordsHandler;
    @MockitoSpyBean(name = "startPreparationHandler") TypedIntentHandler<?, ?, ?> preparationHandler;

    @MockitoSpyBean(name = "recordsReceivedProjector") TypedEventProjector<?, ?> recordsProjector;
    @MockitoSpyBean(name = "preparationStartedProjector") TypedEventProjector<?, ?> preparationProjector;

    @Override public Runnable failAfterProjection(ActionType<?, ?, ?> action) {
        var reached = new java.util.concurrent.atomic.AtomicBoolean();
        var projector = action == LedgerlingActions.RECORD_RECORDS_RECEIVED ? recordsProjector : preparationProjector;
        org.mockito.Mockito.doAnswer(call -> {
            call.callRealMethod();
            reached.set(true);
            throw new RetryableIntentException("after projection");
        }).doCallRealMethod().when(projector).project(org.mockito.ArgumentMatchers.any());
        return () -> assertThat(reached.get()).isTrue();
    }

    @Override public ConfigurableApplicationContext application() { return context; }
    @Override public Dispatch takeDispatch() { return users.dispatches.remove(); }
    @Override public String otherActorId() { return "other-accountant"; }
    @Override public JdbcTemplate owner() {
        return new JdbcTemplate(new DriverManagerDataSource(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()));
    }
    @Override public List<ActionType<?, ?, ?>> actions() {
        return List.of(LedgerlingActions.RECORD_RECORDS_RECEIVED, LedgerlingActions.START_PREPARATION);
    }

    private final Map<String, UUID> snapshots = new java.util.HashMap<>();

    @Override public Scenario prepare(String route, ActionType<?, ?, ?> action) {
        var owner = owner();
        boolean records = action == LedgerlingActions.RECORD_RECORDS_RECEIVED;
        boolean get = route.startsWith("GET ");
        String tenant = "tenant-http";
        String id = "http-" + action.qualifiedName();
        Instant dueAt = Instant.parse("2042-08-15T09:00:00Z");
        String received = dueAt.plusSeconds(1).toString();
        if (!snapshots.containsKey(id)) {
            owner.update("""
                    INSERT INTO ledger_filing_projection
                        (tenant_id, filing_id, request_id, client_reference, filing_due_at,
                         records_outstanding, preparation_started)
                    VALUES (?, ?, ?, 'HTTP Ltd', ?, ?, false)
                    """, tenant, id, UUID.randomUUID().toString(), java.sql.Timestamp.from(dueAt), records);
            FilingProjection projection = filings.projection(tenant, id);
            snapshots.put(id, kernel.evaluate(new TypedProjectedState<>(tenant,
                    new TypedSubject<>(FilingId.TYPE, projection.filingId()), 1,
                    FilingProjection.TYPE, projection), dueAt).id());
        }
        UUID snapshot = snapshots.get(id);
        UUID offer = get ? null : owner.queryForObject("""
                select id from kernel.typed_action_offer where evaluation_snapshot_id=? and principal_id='accountant'
                order by authorised_at desc limit 1
                """, UUID.class, snapshot);
        UUID intent = UUID.randomUUID();
        String path = get ? route.substring(4) + "?snapshotId=" + snapshot : route.substring(5).replace("{offerId}", offer.toString());
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + serverPort + path))
                .header("Authorization", basic("accountant"));
        if (!get) {
            var body = form(Map.of("intentId", intent.toString(), "actionType", action.qualifiedName(),
                    "payloadType", action.candidateType().qualifiedName(), "payloadVersion", "1",
                    records ? "receivedAt" : "confirmed", records ? received : "true"));
            request.header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(body));
        }
        var candidate = new java.util.HashMap<String, Object>();
        candidate.put("change_kind", records ? "RECORDS_RECEIVED" : "PREPARATION_STARTED");
        candidate.put("received_at", records ? received : null);
        candidate.put("confirmed", records ? null : true);
        return new Scenario(request.build(), tenant, new Principal("Staff", "accountant"), id, snapshot, offer, get ? null : intent,
                "ledger_filing_projection", "ledger_filing_change",
                offered -> get ? List.of(presentation(action, records, offered, "Open"),
                        presentation(action, records, offered, "Current")) : List.of("event: accepted\ndata: " + intent + "\n\n"),
                stale -> assertThat(owner.update("""
                        update ledger_filing_projection set state_version=? where tenant_id=? and filing_id=?
                        """, stale ? 2 : 1, tenant, id)).isOne(),
                () -> org.mockito.Mockito.doThrow(new RetryableIntentException("once")).doCallRealMethod()
                        .when(records ? recordsHandler : preparationHandler).handle(
                                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                                org.mockito.ArgumentMatchers.any()),
                applied -> {
                    assertThat(owner.queryForObject("""
                            select records_outstanding=? and preparation_started=? and state_version=?
                              and client_reference='HTTP Ltd' and filing_due_at=?
                            from ledger_filing_projection where tenant_id=? and filing_id=?
                            """, Boolean.class, records && !applied, !records && applied, applied ? 2 : 1,
                            java.sql.Timestamp.from(dueAt), tenant, id)).isTrue();
                    assertThat(owner.queryForObject("""
                            select count(*) from ledger_filing_change where tenant_id=? and filing_id=? and intent_id=?
                              and applied=? and change_kind=? and received_at is not distinct from ?
                              and confirmed is not distinct from ?
                            """, Integer.class, tenant, id, intent, applied,
                            records ? "RECORDS_RECEIVED" : "PREPARATION_STARTED",
                            records ? received : null, records ? null : true)).isOne();
                }, new ExpectedState(Map.of(records ? "records_outstanding" : "preparation_started", !records), candidate));
    }

    private static String presentation(ActionType<?, ?, ?> action, boolean records, UUID offer, String heading) {
        String control = records ? "<input name=\"receivedAt\" required><button type=\"submit\">Record records received"
                : "<input type=\"hidden\" name=\"confirmed\" value=\"true\"><button type=\"submit\">Start preparation";
        return "<main id=\"ledgerling-work-queue\"><h1>HTTP Ltd</h1><p>" + heading + " facts: " + (records ? 2 : 1)
                + "</p><form method=\"post\" action=\"/presentation/intents/" + offer + "\">"
                + "<input type=\"hidden\" name=\"intentId\" value=\"{uuid}\">"
                + "<input type=\"hidden\" name=\"actionType\" value=\"" + action.qualifiedName() + "\">"
                + "<input type=\"hidden\" name=\"payloadType\" value=\"" + action.candidateType().qualifiedName() + "\">"
                + "<input type=\"hidden\" name=\"payloadVersion\" value=\"1\">" + control + "</button></form></main>";
    }

    @Test
    void bootsKernelAndBothMigrationStreams() {
        var jdbc = new JdbcTemplate(new DriverManagerDataSource(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()));

        assertThat(jdbc.queryForObject("select count(*) from kernel.flyway_kernel_schema_history where version = '1'", Integer.class)).isOne();
        assertThat(jdbc.queryForObject("select count(*) from flyway_application_schema_history where version = '1'", Integer.class)).isOne();
        assertThat(jdbc.queryForObject("select count(*) from ledger_record", Integer.class)).isZero();
        assertThat(jdbc.queryForObject(
                "select count(*) from flyway_application_schema_history where version = '2'", Integer.class)).isOne();
    }

    @Test
    void servesOutstandingFilingsFromApplicationOwnedIndexedProjectionWithoutKernelEvaluation() {
        var admin = new JdbcTemplate(new DriverManagerDataSource(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()));
        int snapshotsBefore = admin.queryForObject("SELECT count(*) FROM kernel.typed_evaluation_snapshot", Integer.class);
        admin.update("""
                INSERT INTO ledger_filing_projection
                    (tenant_id, filing_id, request_id, client_reference, filing_due_at,
                     records_outstanding, preparation_started)
                VALUES
                    (?, ?, ?, ?, ?, true, false),
                    (?, ?, ?, ?, ?, true, false),
                    (?, ?, ?, ?, ?, true, false)
                """,
                "tenant-hot-query", "filing-a", "request-a", "ACME",
                java.sql.Timestamp.from(Instant.parse("2026-08-20T09:00:00Z")),
                "tenant-hot-query", "filing-b", "request-b", "Example Ltd",
                java.sql.Timestamp.from(Instant.parse("2026-08-20T09:30:00Z")),
                "tenant-other", "filing-hidden", "request-hidden", "Hidden Ltd",
                java.sql.Timestamp.from(Instant.parse("2026-08-20T08:00:00Z")));

        var firstPage = filings.outstandingBy(
                "tenant-hot-query", Instant.parse("2026-08-21T09:00:00Z"), Optional.empty(), 1);
        assertThat(firstPage)
                .singleElement().satisfies(filing -> {
                    assertThat(filing.filingId()).isEqualTo("filing-a");
                    assertThat(filing.clientReference()).isEqualTo("ACME");
                });
        assertThat(filings.outstandingBy(
                        "tenant-hot-query", Instant.parse("2026-08-21T09:00:00Z"),
                        Optional.of(firstPage.getFirst()), 1))
                .singleElement().satisfies(filing -> assertThat(filing.filingId()).isEqualTo("filing-b"));
        Integer crossTenantRows = new TransactionTemplate(transactionManager).execute(status -> {
            runtimeJdbc.execute("SET LOCAL ROLE kernel_runtime");
            runtimeJdbc.queryForObject(
                    "SELECT set_config('kernel.tenant_id', ?, true)", String.class, "tenant-hot-query");
            return runtimeJdbc.queryForObject(
                    "SELECT count(*) FROM ledger_filing_projection WHERE tenant_id = 'tenant-other'",
                    Integer.class);
        });
        assertThat(crossTenantRows).isZero();
        assertThat(admin.queryForObject("SELECT count(*) FROM kernel.typed_evaluation_snapshot", Integer.class))
                .isEqualTo(snapshotsBefore);
    }

    @Test
    void exposesOnlyHealthWithoutPrivateManagementAuthentication() throws Exception {
        var client = HttpClient.newHttpClient();
        var health = client.send(HttpRequest.newBuilder(
                        URI.create("http://localhost:" + managementPort + "/actuator/health")).build(),
                HttpResponse.BodyHandlers.ofString());
        var liveness = client.send(HttpRequest.newBuilder(
                        URI.create("http://localhost:" + managementPort + "/actuator/health/liveness")).build(),
                HttpResponse.BodyHandlers.ofString());
        var readiness = client.send(HttpRequest.newBuilder(
                        URI.create("http://localhost:" + managementPort + "/actuator/health/readiness")).build(),
                HttpResponse.BodyHandlers.ofString());
        var privateInfo = client.send(HttpRequest.newBuilder(
                        URI.create("http://localhost:" + managementPort + "/actuator/info")).build(),
                HttpResponse.BodyHandlers.ofString());
        String credentials = Base64.getEncoder().encodeToString(
                "accountant:test-password".getBytes(StandardCharsets.UTF_8));
        var authorisedInfo = client.send(HttpRequest.newBuilder(
                        URI.create("http://localhost:" + managementPort + "/actuator/info"))
                        .header("Authorization", "Basic " + credentials).build(),
                HttpResponse.BodyHandlers.ofString());
        var authorisedMetrics = client.send(HttpRequest.newBuilder(
                        URI.create("http://localhost:" + managementPort + "/actuator/metrics"))
                        .header("Authorization", "Basic " + credentials).build(),
                HttpResponse.BodyHandlers.ofString());
        var authorisedMigrations = client.send(HttpRequest.newBuilder(
                        URI.create("http://localhost:" + managementPort + "/actuator/flyway"))
                        .header("Authorization", "Basic " + credentials).build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(health.statusCode()).isEqualTo(200);
        assertThat(liveness.statusCode()).isEqualTo(200);
        assertThat(readiness.statusCode()).isEqualTo(200);
        assertThat(liveness.body()).contains("\"status\":\"UP\"");
        assertThat(readiness.body()).contains("\"status\":\"UP\"");
        assertThat(privateInfo.statusCode()).isEqualTo(401);
        assertThat(authorisedInfo.statusCode()).isEqualTo(200);
        assertThat(authorisedMetrics.statusCode()).isEqualTo(200);
        assertThat(authorisedMigrations.statusCode()).isEqualTo(200);
        assertThat(authorisedInfo.body()).contains("application", "kernel", "semanticPack", "checksum");
    }

    private static String basic(String user) {
        return "Basic " + Base64.getEncoder().encodeToString(
                (user + ":test-password").getBytes(StandardCharsets.UTF_8));
    }

    private static String form(java.util.Map<String, String> values) {
        return values.entrySet().stream().map(entry -> java.net.URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8)
                + "=" + java.net.URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8))
                .collect(java.util.stream.Collectors.joining("&"));
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TestUsers implements org.springframework.web.servlet.config.annotation.WebMvcConfigurer {
        final ConcurrentLinkedQueue<Dispatch> dispatches = new ConcurrentLinkedQueue<>();

        @Override public void addInterceptors(org.springframework.web.servlet.config.annotation.InterceptorRegistry registry) {
            registry.addInterceptor(new org.springframework.web.servlet.HandlerInterceptor() {
                @Override public boolean preHandle(jakarta.servlet.http.HttpServletRequest request,
                        jakarta.servlet.http.HttpServletResponse response, Object handler) {
                    if (handler instanceof org.springframework.web.method.HandlerMethod method
                            && method.getBeanType() == LedgerlingPresentationController.class) {
                        dispatches.add(new Dispatch(method.getMethod(), request.getUserPrincipal().getName()));
                    }
                    return true;
                }
            });
        }

        @Bean
        UserDetailsService users() {
            return new InMemoryUserDetailsManager(User.withUsername("accountant")
                    .password("{noop}test-password")
                    .roles("TENANT_tenant-http", "PRINCIPAL_Staff").build(),
                    User.withUsername("other-accountant").password("{noop}test-password")
                            .roles("TENANT_tenant-http", "PRINCIPAL_Staff").build(),
                    User.withUsername("other-tenant").password("{noop}test-password")
                            .roles("TENANT_other", "PRINCIPAL_Staff").build());
        }
    }
}
