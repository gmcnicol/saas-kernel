package io.github.gmcnicol.kernel.contract;

import static org.junit.jupiter.api.Assertions.*;

import io.github.gmcnicol.kernel.application.IntentStatus;
import io.github.gmcnicol.kernel.application.Kernel;
import io.github.gmcnicol.kernel.application.TypedCandidatePayload;
import io.github.gmcnicol.kernel.semanticpack.SemanticBindings;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Test-only PostgreSQL contract for Application-owned pending input promoted in place (ADR 0002). */
public interface StorageLifecycleContract {
    enum Access { PRIVATE, WORKER_INSERT }
    record Scope(String projection, String history, String subject, String applied,
                 Map<String, Access> additional, List<Integer> migrationChecksums) {}
    // For low-cardinality inputs (e.g. a boolean), track a unique projection value as well.
    record Sample(TypedCandidatePayload<?> payload, String column, Object value, String legacyKey,
                  String marker, String markerOwner) {}

    Scope scope();
    List<Sample> samples();
    Kernel kernel();
    SemanticBindings bindings();
    JdbcTemplate database(); // administrator of the clean Spring test container
    void isolated(Consumer<JdbcTemplate> test); // fresh cluster, including roles, per invocation
    void seed(JdbcTemplate db, Sample sample, String tenant, String subject);
    UUID offer(Sample sample, String tenant, String subject);

    @Test
    default void cleanInstallAndSupportedPredecessorsMatchReviewedStorage() {
        var clean = database();
        isolated(reference -> {
            StorageUpgrade.kernel(reference, "latest");
            StorageSchema.verifyClean(reference, clean, scope());
        });
        var schema = StorageSchema.observe(clean);
        var required = StorageSchema.predecessors(clean, scope().migrationChecksums());
        var completed = new HashSet<String>();
        for (var version : required) isolated(db -> {
            StorageUpgrade.kernel(db, "5");
            StorageUpgrade.application(db, version);
            // Before projected storage exists no live subject can own a recovered record.
            boolean live = db.queryForObject("SELECT to_regclass(?) IS NOT NULL", Boolean.class, scope().projection());
            var samples = samples();
            var intents = samples.stream().map(sample -> {
                String tenant = sample.column();
                if (live) seed(db, sample, tenant, "prior");
                return StorageUpgrade.succeeded(db, sample, tenant, "prior");
            }).toList();
            StorageUpgrade.application(db, "latest");
            StorageUpgrade.kernel(db, "latest");
            StorageSchema.verify(schema, StorageSchema.observe(db));
            for (int i = 0; i < samples.size(); i++) {
                var sample = samples.get(i);
                assertEquals("SUCCEEDED", db.queryForObject("SELECT status FROM kernel.typed_intent WHERE id = ?",
                        String.class, intents.get(i)), "SK007 retain legacy Intent reference after V" + version);
                history(db, sample, sample.column(), intents.get(i), live ? Boolean.TRUE : null);
                ownership(db, sample, live ? sample.markerOwner() : null);
            }
            completed.add(version);
        });
        StorageSchema.requireUpgrades(required, completed);
    }

    @Test
    default void promotesPendingInputAndRetainsOnlyReferencesAfterErasure() {
        exercise(false);
    }

    @Test
    default void staleInputIsRemovedWithoutHistory() {
        exercise(true);
    }

    private void exercise(boolean stale) {
        var db = database();
        var scope = scope();
        var samples = samples();
        assertFalse(samples.isEmpty(), "SK005 missing Application input");
        var actions = samples.stream().map(sample -> sample.payload().actionType().qualifiedName()).sorted().toList();
        assertEquals(bindings().actions().stream().map(action -> action.qualifiedName()).sorted().toList(), actions,
                "SK005 require a lifecycle case per bound Action");
        for (var sample : samples) {
            String tenant = UUID.randomUUID().toString(), subject = UUID.randomUUID().toString();
            seed(db, sample, tenant, subject);
            UUID offer = offer(sample, tenant, subject);
            UUID id = UUID.randomUUID();
            assertEquals(IntentStatus.PENDING, kernel().accept(offer, id, sample.payload()).status());
            history(db, sample, tenant, id, false);
            ownership(db, sample, sample.markerOwner());
            if (stale) assertEquals(1, db.update("UPDATE " + scope.projection()
                    + " SET state_version = state_version + 1 WHERE tenant_id = ?", tenant));
            var result = kernel().processNext(Instant.now()).orElseThrow();
            assertEquals(id, result.id());
            assertEquals(stale ? IntentStatus.STALE : IntentStatus.SUCCEEDED, result.status());
            assertEquals(2L, db.queryForObject("SELECT state_version FROM " + scope.projection()
                    + " WHERE tenant_id = ? AND " + scope.subject() + " = ?", Long.class, tenant, subject),
                    "SK007 Projected State at " + scope.projection());
            history(db, sample, tenant, id, stale ? null : Boolean.TRUE);
            ownership(db, sample, stale && sample.markerOwner().equals(scope.history()) ? null : sample.markerOwner());
            assertEquals(1, db.update("DELETE FROM " + scope.projection() + " WHERE tenant_id = ? AND "
                    + scope.subject() + " = ?", tenant, subject));
            history(db, sample, tenant, id, null);
            ownership(db, sample, null);
            var events = kernel().findIntentEvents(tenant, id);
            assertEquals(stale ? 0 : 1, events.size(), "SK005 reference-only Execution Receipt");
            if (!stale) assertEquals(sample.payload().actionType().eventTypes().getFirst().qualifiedName(),
                    events.getFirst().eventType());
        }
    }

    // Neither fixture exposes an Action-history export API. Check the runtime-visible extract separately
    // from the administrator's durable rows. Never include a value in diagnostics.
    private void history(JdbcTemplate db, Sample sample, String tenant, UUID id, Boolean applied) {
        String table = scope().history();
        var rows = db.query("SELECT " + sample.column() + ", " + scope().applied() + ", intent_id FROM " + table
                        + " WHERE tenant_id = ?",
                (row, n) -> sample.value().equals(row.getObject(1)) && row.getObject(2).equals(applied)
                        && id.equals(row.getObject(3)), tenant);
        assertEquals(applied == null ? List.of() : List.of(true), rows, "SK005 pending/applied ownership at " + table);
        new TransactionTemplate(new DataSourceTransactionManager(db.getDataSource())).executeWithoutResult(tx -> {
            db.execute("SET LOCAL ROLE kernel_runtime");
            db.queryForObject("SELECT set_config('kernel.tenant_id', ?, true)", String.class, tenant);
            var extract = db.query("SELECT " + sample.column() + " FROM " + table
                            + " WHERE tenant_id = ? AND (" + scope().applied() + ") LIMIT 2",
                    (row, n) -> sample.value().equals(row.getObject(1)), tenant);
            assertEquals(Boolean.TRUE.equals(applied) ? List.of(true) : List.of(), extract,
                    "SK007 applied history extract at " + table);
        });
    }

    private static void ownership(JdbcTemplate db, Sample sample, String owner) {
        // Hold a single admin connection for the scan, including uncommitted negative fixtures.
        new TransactionTemplate(new DataSourceTransactionManager(db.getDataSource())).executeWithoutResult(tx ->
                scan(db, sample, owner));
    }

    private static void scan(JdbcTemplate db, Sample sample, String owner) {
        var tables = db.queryForList("""
                SELECT format('%I.%I', schemaname, tablename) FROM pg_tables
                WHERE schemaname !~ '^pg_' AND schemaname <> 'information_schema'
                """, String.class);
        if (owner != null) assertTrue(tables.contains("public." + owner), "SK005 missing owner " + owner);
        for (String table : tables) {
            long copies = db.queryForObject("SELECT coalesce(sum(cardinality(string_to_array(to_jsonb(t)::text, ?)) - 1), 0) FROM "
                    + table + " t", Long.class, sample.marker());
            assertEquals(table.equals("public." + owner) ? 1L : 0L, copies,
                    "SK005 payload ownership at " + table + "; retain only references outside the Application owner");
        }
    }

    @Test
    default void rejectsParallelHistoryAndUnclassifiedStorage() {
        var db = database();
        var sample = samples().getFirst();
        String tenant = UUID.randomUUID().toString();
        seed(db, sample, tenant, "subject");
        var intent = kernel().accept(offer(sample, tenant, "subject"), UUID.randomUUID(), sample.payload());
        assertEquals(intent.id(), kernel().processNext(Instant.now()).orElseThrow().id());
        ownership(db, sample, sample.markerOwner());
        new TransactionTemplate(new DataSourceTransactionManager(db.getDataSource())).executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            unsupported(db, "public.parallel_history", "CREATE TABLE parallel_history (body jsonb)");
            unsupported(db, "copy_history", """
                    CREATE FUNCTION copy_history() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN INSERT INTO parallel_history VALUES (to_jsonb(NEW)); RETURN NEW; END $$
                    """);
            unsupported(db, "duplicate_payload", "CREATE TRIGGER duplicate_payload AFTER UPDATE ON "
                    + sample.markerOwner() + " FOR EACH ROW EXECUTE FUNCTION copy_history()");
            assertEquals(1, db.update("UPDATE " + sample.markerOwner() + " SET tenant_id = tenant_id WHERE tenant_id = ?", tenant));
            rejects("SK005", "public.parallel_history", () -> ownership(db, sample, sample.markerOwner()));
            unsupported(db, "public.raw_history", "CREATE VIEW raw_history AS SELECT * FROM " + scope().history());
            unsupported(db, "kernel_runtime", "GRANT UPDATE ON " + scope().history() + " TO kernel_runtime");
            unsupported(db, "role kernel_runtime", "ALTER ROLE kernel_runtime BYPASSRLS");
        });
        db.update("DELETE FROM " + scope().projection() + " WHERE tenant_id = ?", tenant);
    }

    @Test
    default void rejectsMissingUpgradeProof() {
        var required = StorageSchema.predecessors(database(), scope().migrationChecksums());
        var partial = new HashSet<>(required);
        partial.remove(required.getLast());
        rejects("SK007", "V" + required.getLast(), () -> StorageSchema.requireUpgrades(required, partial));
    }

    private static void unsupported(JdbcTemplate db, String location, String ddl) {
        var before = StorageSchema.observe(db);
        db.execute(ddl);
        rejects("SK007", location, () -> StorageSchema.verify(before, StorageSchema.observe(db)));
    }

    private static void rejects(String rule, String location, Runnable check) {
        var failure = assertThrows(AssertionError.class, check::run);
        assertTrue(failure.getMessage().contains(rule) && failure.getMessage().contains(location), failure::getMessage);
    }
}
