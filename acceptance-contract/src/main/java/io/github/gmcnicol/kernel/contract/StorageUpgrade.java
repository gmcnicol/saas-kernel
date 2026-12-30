package io.github.gmcnicol.kernel.contract;

import static org.junit.jupiter.api.Assertions.*;

import io.github.gmcnicol.kernel.contract.StorageLifecycleContract.Sample;
import java.util.HashMap;
import java.util.UUID;
import java.util.function.Consumer;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** ADR 0002 cutover: upgrade Application-owned records before dropping the old Kernel payloads. */
final class StorageUpgrade {
    private StorageUpgrade() {}

    static void kernel(JdbcTemplate db, String target) {
        Flyway.configure().dataSource(db.getDataSource()).locations("classpath:db/kernel/migration")
                .schemas("kernel").defaultSchema("kernel").table("flyway_kernel_schema_history")
                .target(target).load().migrate();
    }

    static void application(JdbcTemplate db, String target) {
        var flyway = Flyway.configure().dataSource(db.getDataSource()).locations("classpath:db/application/migration")
                .table("flyway_application_schema_history").target(target).load();
        flyway.migrate();
        if (!target.equals("latest")) assertEquals(target, flyway.info().current().getVersion().toString(),
                "SK007 missing Application predecessor V" + target);
    }

    static void restart(JdbcTemplate db, StorageLifecycleContract adapter, Consumer<StorageLifecycleContract> test) {
        var admin = (DriverManagerDataSource) db.getDataSource();
        var properties = new HashMap<String, Object>();
        WorkflowTestDatabase.register((name, value) -> properties.put(name, value.get()),
                admin::getUrl, admin::getUsername, admin::getPassword);
        try (var context = new SpringApplicationBuilder(adapter.application()).properties(properties)
                .run("--server.port=-1", "--management.server.port=-1", "--management.otlp.metrics.export.enabled=false")) {
            test.accept(context.getAutowireCapableBeanFactory().createBean(adapter.getClass()));
        }
    }

    static void requireDrain(JdbcTemplate db, Sample sample) {
        UUID id = legacy(db, sample, "unfinished", "pending", "PENDING");
        var failure = assertThrows(FlywayException.class, () -> kernel(db, "latest"),
                "SK007 kernel V6 must reject unfinished work; drain before cutover");
        assertTrue(failure.getMessage().contains("Drain pending Intents"), "SK007 expected pending drain guard at kernel V6");
        assertEquals(1, db.update("UPDATE kernel.typed_intent SET status = 'STALE', completed_at = now() "
                + "WHERE id = ? AND status = 'PENDING' AND payload_content IS NOT NULL", id),
                "SK007 kernel V6 must retain pending input on failed cutover");
    }

    static UUID legacy(JdbcTemplate db, Sample sample, String tenant, String subject, String status) {
        var action = sample.payload().actionType();
        var projection = action.projectionType();
        UUID snapshot = UUID.randomUUID(), offer = UUID.randomUUID(), intent = UUID.randomUUID();
        db.update("""
                INSERT INTO kernel.typed_projected_state VALUES
                    (?, ?, ?, 1, ?, 1, 1, '{}', repeat('a', 64))
                """, tenant, projection.subjectType().qualifiedName(), subject, projection.qualifiedName());
        db.update("""
                INSERT INTO kernel.typed_evaluation_snapshot
                    (id, tenant_id, subject_type, subject_id, state_version, projection_type, projection_contract_version,
                     state_checksum, evaluated_at, application_id, application_version, kernel_version, semantic_pack_id, semantic_pack_checksum)
                SELECT ?, tenant_id, subject_type, subject_id, 1, projection_type, 1, repeat('a', 64), now(),
                       'app', '1', '1', 'pack', repeat('a', 64) FROM kernel.typed_projected_state WHERE tenant_id = ?
                """, snapshot, tenant);
        db.update("""
                INSERT INTO kernel.typed_action_offer
                SELECT ?, tenant_id, id, 'User', 'user', subject_type, subject_id, ?, 'policy', 1, state_checksum,
                       ?, 1, 'pack', repeat('a', 64), 'bundle', repeat('a', 64), now(), gen_random_uuid()
                FROM kernel.typed_evaluation_snapshot WHERE id = ?
                """, offer, action.qualifiedName(), action.candidateType().qualifiedName(), snapshot);
        db.update("""
                INSERT INTO kernel.typed_intent
                    (id, tenant_id, action_offer_id, subject_type, subject_id, action_id, policy_id, expected_state_version,
                     expected_state_checksum, projection_type, projection_contract_version, payload_type, payload_contract_version,
                     payload_format_version, payload_content, payload_checksum, request_checksum, accepted_at, status, completed_at)
                SELECT ?, tenant_id, id, subject_type, subject_id, action_id, policy_id, 1, state_checksum, ?, 1,
                       payload_type, 1, 1, jsonb_build_object(?::text, ?)::text, repeat('a', 64), repeat('a', 64), now(), ?,
                       CASE WHEN ? = 'SUCCEEDED' THEN now() END
                FROM kernel.typed_action_offer WHERE id = ?
                """, intent, projection.qualifiedName(), sample.legacyKey(), sample.value(), status, status, offer);
        if (status.equals("SUCCEEDED")) db.update("""
                INSERT INTO kernel.typed_event
                SELECT gen_random_uuid(), id, tenant_id, 1, ?, 1, 1, payload_content, repeat('a', 64),
                       2, projection_type, 1, 1, payload_content, repeat('a', 64), completed_at
                FROM kernel.typed_intent WHERE id = ?
                """, action.eventTypes().getFirst().qualifiedName(), intent);
        return intent;
    }

    static void references(JdbcTemplate db, UUID id, Sample sample, String tenant, String version) {
        assertEquals(1, db.queryForObject("""
                SELECT count(*) FROM kernel.typed_intent i
                JOIN kernel.typed_action_offer o ON (o.id, o.tenant_id) = (i.action_offer_id, i.tenant_id)
                JOIN kernel.typed_evaluation_snapshot s ON (s.id, s.tenant_id) = (o.evaluation_snapshot_id, o.tenant_id)
                JOIN kernel.typed_event e ON (e.intent_id, e.tenant_id) = (i.id, i.tenant_id)
                WHERE i.id = ? AND i.tenant_id = ? AND i.status = 'SUCCEEDED' AND i.action_id = ?
                    AND e.sequence = 1 AND e.event_type = ? AND i.subject_id = s.subject_id
                """, Integer.class, id, tenant, sample.payload().actionType().qualifiedName(),
                sample.payload().actionType().eventTypes().getFirst().qualifiedName()),
                "SK007 broken reference at kernel.typed_event; retain the Intent chain after V" + version);
    }
}
