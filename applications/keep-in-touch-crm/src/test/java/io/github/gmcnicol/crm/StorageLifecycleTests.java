package io.github.gmcnicol.crm;

import io.github.gmcnicol.crm.bindings.io.github.gmcnicol.crm.*;
import io.github.gmcnicol.kernel.application.*;
import io.github.gmcnicol.kernel.contract.HttpRouteContract.Registration;
import io.github.gmcnicol.kernel.contract.StorageLifecycleContract;
import io.github.gmcnicol.kernel.contract.WorkflowTestDatabase;
import io.github.gmcnicol.kernel.semanticpack.SemanticBindings;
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
@SpringBootTest(classes = KeepInTouchCrmApplication.class, useMainMethod = SpringBootTest.UseMainMethod.ALWAYS,
        properties = "management.otlp.metrics.export.enabled=false")
class StorageLifecycleTests implements StorageLifecycleContract {
    @Container static final PostgreSQLContainer postgres = cluster();
    @Autowired Kernel kernel;
    @Autowired SemanticBindings bindings;
    @Autowired RequestMappingHandlerMapping requestMappingHandlerMapping;
    @Autowired CrmContactQueries contacts;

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

    public Class<?> application() { return KeepInTouchCrmApplication.class; }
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
        // V1 contact grants describe storage access, not permission to bypass Kernel execution.
        return new Scope("crm_contact_engagement_projection", "crm_interaction", "contact_id", "recorded_at IS NOT NULL",
                Map.of("crm_contact", Access.WORKER_INSERT), List.of(1022854130, -1391602199, 965147498, 1809068366));
    }

    public List<Sample> samples() {
        String note = "private-note-" + UUID.randomUUID();
        return List.of(new Sample(TypedCrmActions.RECORD_INTERACTION.candidate(new RecordInteractionCandidateV1(note)),
                "notes", note, "note", note, scope().history()));
    }

    public void seed(JdbcTemplate db, Sample sample, String tenant, String subject) {
        db.update("""
                INSERT INTO crm_contact_engagement_projection (tenant_id, contact_id, display_name,
                    next_contact_due_at, open_follow_up_id) VALUES (?, ?, ?, '2020-08-15 09:00:00Z', ?)
                """, tenant, subject, UUID.randomUUID().toString(), UUID.randomUUID());
    }

    public UUID offer(Sample sample, String tenant, String subject) {
        var contact = contacts.projection(tenant, subject);
        var snapshot = kernel.evaluate(new TypedProjectedState<>(tenant,
                new TypedSubject<>(ContactId.TYPE, contact.contactId()), 1, FollowUpProjection.TYPE, contact), Instant.now());
        return kernel.authorise(tenant, snapshot.id(), new Principal("Owner", "storage"), Instant.now(),
                FollowUpProjection.TYPE).actionOffers().stream().filter(o -> o.actionType() == sample.payload().actionType())
                .findFirst().orElseThrow().id();
    }
}
