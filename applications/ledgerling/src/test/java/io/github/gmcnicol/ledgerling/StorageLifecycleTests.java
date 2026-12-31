package io.github.gmcnicol.ledgerling;

import io.github.gmcnicol.kernel.application.*;
import io.github.gmcnicol.kernel.contract.HttpRouteContract.Registration;
import io.github.gmcnicol.kernel.contract.StorageLifecycleContract;
import io.github.gmcnicol.kernel.contract.WorkflowTestDatabase;
import io.github.gmcnicol.kernel.semanticpack.SemanticBindings;
import io.github.gmcnicol.ledgerling.bindings.io.github.gmcnicol.ledgerling.*;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@EnabledIfSystemProperty(named = "kernel.conformance", matches = "(?i)true")
@Testcontainers
@SpringBootTest(classes = LedgerlingApplication.class, useMainMethod = SpringBootTest.UseMainMethod.ALWAYS,
        properties = "management.otlp.metrics.export.enabled=false")
class StorageLifecycleTests implements StorageLifecycleContract {
    @Container static final PostgreSQLContainer postgres = cluster();
    @Autowired Kernel kernel;
    @Autowired SemanticBindings bindings;
    @Autowired RequestMappingHandlerMapping requestMappingHandlerMapping;
    @Autowired LedgerlingFilingQueries filings;

    private static PostgreSQLContainer cluster() {
        return new PostgreSQLContainer("postgres:18-alpine").withInitScript("postgres-init.sql");
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry properties) {
        WorkflowTestDatabase.register(properties::add, postgres::getJdbcUrl, postgres::getUsername, postgres::getPassword);
    }

    private static JdbcTemplate admin(PostgreSQLContainer db) {
        return new JdbcTemplate(new DriverManagerDataSource(db.getJdbcUrl(), db.getUsername(), db.getPassword()));
    }

    public Class<?> application() { return LedgerlingApplication.class; }
    public Kernel kernel() { return kernel; }
    public SemanticBindings bindings() { return bindings; }
    public JdbcTemplate database() { return admin(postgres); }
    public void isolated(Consumer<JdbcTemplate> test) {
        try (var db = cluster()) {
            db.start();
            test.accept(admin(db));
        }
    }

    public List<Registration> storageRoutes() {
        var routes = new java.util.ArrayList<Registration>();
        requestMappingHandlerMapping.getHandlerMethods().forEach((mapping, handler) -> {
            for (var verb : mapping.getMethodsCondition().getMethods())
                for (String path : mapping.getPatternValues())
                    routes.add(new Registration(verb.name(), path, handler.getMethod()));
        });
        return routes;
    }

    public Scope scope() {
        // V1 ledger_record carries no runtime/worker grant. Filing changes are the sole Action history.
        return new Scope("ledger_filing_projection", "ledger_filing_change", "filing_id", "applied",
                Map.of("ledger_record", Access.PRIVATE), List.of(15843507, 373994361, 1011613812, 1887364429));
    }

    public List<Sample> samples() {
        Instant received = Instant.parse("2020-01-02T03:04:05.123456789Z");
        return List.of(new Sample(LedgerlingActions.RECORD_RECORDS_RECEIVED.candidate(
                        new RecordRecordsReceivedCandidateV1(received)), "received_at", received.toString(),
                        "receivedAt", received.toString(), scope().history()),
                new Sample(LedgerlingActions.START_PREPARATION.candidate(new StartPreparationCandidateV1(true)),
                        "confirmed", true, "confirmed", UUID.randomUUID().toString(), scope().projection()));
    }

    public void seed(JdbcTemplate db, Sample sample, String tenant, String subject) {
        boolean outstanding = sample.payload().actionType() == LedgerlingActions.RECORD_RECORDS_RECEIVED;
        db.update("""
                INSERT INTO ledger_filing_projection (tenant_id, filing_id, request_id, client_reference,
                    filing_due_at, records_outstanding, preparation_started)
                VALUES (?, ?, ?, ?, '2020-08-15 09:00:00Z', ?, false)
                """, tenant, subject, UUID.randomUUID().toString(), outstanding ? UUID.randomUUID().toString() : sample.marker(), outstanding);
    }

    public UUID offer(Sample sample, String tenant, String subject) {
        var filing = filings.projection(tenant, subject);
        var snapshot = kernel.evaluate(new TypedProjectedState<>(tenant,
                new TypedSubject<>(FilingId.TYPE, filing.filingId()), 1, FilingProjection.TYPE, filing), Instant.now());
        return kernel.authorise(tenant, snapshot.id(), new Principal("Staff", "storage"), Instant.now(),
                FilingProjection.TYPE).actionOffers().stream().filter(o -> o.actionType() == sample.payload().actionType())
                .findFirst().orElseThrow().id();
    }
}
