package io.github.gmcnicol.kernel.contract;

import static org.junit.jupiter.api.Assertions.*;

import io.github.gmcnicol.kernel.contract.StorageLifecycleContract.Sample;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/** Restore reviewed synthetic rows, never SQL from a fixture. Compare actual rows without logging them. */
final class HistoricalStorage {
    private HistoricalStorage() {}

    record Chain(Sample sample, UUID id, String tenant, String status) {}

    static List<Chain> restore(JdbcTemplate db, StorageLifecycleContract app, String version) {
        var pins = ContractListener.review().pins().getProperty("history." + version).split(" ");
        var tables = new HashSet<>(Set.of("kernel.typed_projected_state", "kernel.typed_evaluation_snapshot",
                "kernel.typed_action_offer", "kernel.typed_intent", "kernel.typed_intent_audit", "kernel.typed_event"));
        var previous = app.samples().stream().filter(sample -> db.queryForObject(
                "SELECT to_regclass(?) IS NOT NULL", Boolean.class, "public." + app.scope(sample).projection())).toList();
        assertFalse(previous.isEmpty(), "SK007 missing predecessor scopes");
        for (var sample : previous) {
            tables.add("public." + app.scope(sample).projection());
            tables.add("public." + app.scope(sample).history());
        }
        var path = Path.of("target/test-classes/history-v" + version + ".tsv");
        String failure = "SK007 invalid historical rows for V" + version + "; restore the pinned synthetic predecessor";
        try {
            assertTrue(Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS) && Files.size(path) <= 1048576, failure);
            byte[] bytes = Files.readAllBytes(path);
            assertTrue(pins[0].equals(ConformanceProfile.hash(bytes)), failure);
            for (String line : new String(bytes, java.nio.charset.StandardCharsets.UTF_8).lines().toList()) {
                var row = line.split("\t", 2);
                assertTrue(row.length == 2 && tables.remove(row[0]), failure);
                assertTrue(db.update("INSERT INTO " + row[0] + " SELECT * FROM jsonb_populate_recordset(NULL::"
                        + row[0] + ", ?::jsonb)", row[1]) > 0, failure);
            }
        } catch (IOException | org.springframework.dao.DataAccessException malformed) {
            fail(failure);
        }
        assertTrue(tables.isEmpty(), failure);
        assertEquals(1, db.update("""
                INSERT INTO kernel.application_semantic_deployment
                SELECT DISTINCT application_id, semantic_pack_checksum FROM kernel.typed_evaluation_snapshot
                """), failure);
        var chains = new java.util.ArrayList<Chain>();
        for (var sample : previous) {
            var action = sample.payload().actionType();
            for (String status : List.of("SUCCEEDED", "STALE", "PENDING")) {
                var rows = db.query("""
                        SELECT i.id, i.tenant_id FROM kernel.typed_intent i
                        JOIN kernel.typed_action_offer o ON (o.id,o.tenant_id)=(i.action_offer_id,i.tenant_id)
                        JOIN kernel.typed_evaluation_snapshot s ON (s.id,s.tenant_id)=(o.evaluation_snapshot_id,o.tenant_id)
                        WHERE i.action_id=? AND i.status=? AND i.subject_id='prior'
                          AND i.subject_type=o.subject_type AND i.subject_type=s.subject_type
                          AND i.subject_id=o.subject_id AND i.subject_id=s.subject_id
                          AND i.action_id=o.action_id AND i.payload_type=o.payload_type AND i.payload_type=?
                          AND i.projection_type=s.projection_type AND i.projection_type=?
                          AND i.expected_state_version=s.state_version AND o.state_version=s.state_version
                          AND i.expected_state_checksum=s.state_checksum AND o.state_checksum=s.state_checksum
                          AND s.semantic_pack_checksum=o.semantic_pack_checksum AND o.semantic_pack_checksum=?
                          AND o.authorisation_bundle_checksum=?
                        """, (row, n) -> new Chain(sample, row.getObject(1, UUID.class), row.getString(2), status),
                        action.qualifiedName(), status, action.candidateType().qualifiedName(),
                        action.projectionType().qualifiedName(), pins[1], pins[2]);
                assertEquals(1, rows.size(), failure);
                var chain = rows.getFirst();
                chains.add(chain);
                var audit = db.queryForList("SELECT to_status FROM kernel.typed_intent_audit WHERE intent_id=? ORDER BY sequence",
                        String.class, chain.id());
                assertEquals(status.equals("PENDING") ? List.of(status) : List.of("PENDING", "CLAIMED", status), audit, failure);
                if (status.equals("SUCCEEDED")) StorageUpgrade.references(db, chain.id(), sample, chain.tenant(), version);
                else assertEquals(0, db.queryForObject("SELECT count(*) FROM kernel.typed_event WHERE intent_id=?", Integer.class, chain.id()), failure);
            }
        }
        assertEquals(chains.size(), db.queryForObject("SELECT count(*) FROM kernel.typed_intent", Integer.class), failure);
        return chains;
    }

    static String deployment(JdbcTemplate db) {
        return db.queryForObject("SELECT jsonb_build_array(t)::text FROM kernel.application_semantic_deployment t", String.class);
    }

    static void verify(JdbcTemplate db, Map<String, String> previous, String step) {
        var current = contents(db);
        var changed = new HashSet<>(current.keySet());
        changed.addAll(previous.keySet());
        changed.removeIf(table -> java.util.Objects.equals(previous.get(table), current.get(table)));
        assertTrue(changed.isEmpty(), "SK007 changed historical state " + step + " in " + changed);
    }

    static Map<String, String> contents(JdbcTemplate db) {
        var rows = new HashMap<String, String>();
        for (String table : db.queryForList("""
                SELECT format('%I.%I', schemaname, tablename) FROM pg_tables
                WHERE schemaname IN ('kernel','public') AND tablename NOT IN
                    ('flyway_kernel_schema_history', 'flyway_application_schema_history')
                """, String.class)) {
            String data = db.queryForObject("SELECT jsonb_agg(t ORDER BY to_jsonb(t))::text FROM " + table + " t", String.class);
            if (data != null) rows.put(table, data);
        }
        return rows;
    }
}
