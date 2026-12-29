package io.github.gmcnicol.kernel.contract;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.gmcnicol.kernel.contract.StorageLifecycleContract.Sample;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;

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

    static UUID succeeded(JdbcTemplate db, Sample sample, String tenant, String subject) {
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
                       payload_type, 1, 1, jsonb_build_object(?::text, ?)::text, repeat('a', 64), repeat('a', 64), now(), 'SUCCEEDED', now()
                FROM kernel.typed_action_offer WHERE id = ?
                """, intent, projection.qualifiedName(), sample.legacyKey(), sample.value(), offer);
        return intent;
    }
}
