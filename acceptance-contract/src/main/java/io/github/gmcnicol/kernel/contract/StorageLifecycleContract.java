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
    Class<?> application();
    List<HttpRouteContract.Registration> storageRoutes();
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
        var review = StorageReview.reviewed(this, samples());
        review.migrations(clean, scope().migrationChecksums());
        isolated(reference -> {
            StorageUpgrade.kernel(reference, "5");
            StorageSchema.verifyClean(reference, clean, scope());
        });
        var schema = StorageSchema.observe(clean);
        var required = review.predecessors();
        var completed = new HashSet<String>();
        for (var version : required) isolated(db -> {
            StorageUpgrade.kernel(db, "5");
            String seedVersion = review.legacySeed(version);
            StorageUpgrade.application(db, seedVersion);
            // Before projected storage exists no live subject can own a recovered record.
            boolean live = db.queryForObject("SELECT to_regclass(?) IS NOT NULL", Boolean.class, scope().projection());
            var samples = samples();
            StorageReview.reviewed(this, samples);
            StorageUpgrade.requireDrain(db, samples.getFirst());
            var intents = samples.stream().map(sample -> {
                String tenant = sample.column();
                if (live) seed(db, sample, tenant, "prior");
                return StorageUpgrade.legacy(db, sample, tenant, "prior", "SUCCEEDED");
            }).toList();
            UUID historical = StorageUpgrade.legacy(db, samples.getFirst(), "erased", "prior", "SUCCEEDED");
            if (!seedVersion.equals(version)) {
                // Establish a populated post-cutover predecessor before the new migration runs.
                StorageUpgrade.application(db, version);
                StorageUpgrade.kernel(db, "latest");
                for (int i = 0; i < samples.size(); i++) {
                    var sample = samples.get(i);
                    StorageUpgrade.references(db, intents.get(i), sample, sample.column(), version);
                    history(db, sample, sample.column(), intents.get(i), true);
                }
            }
            StorageUpgrade.application(db, "latest");
            StorageUpgrade.kernel(db, "latest");
            review.migrations(db, scope().migrationChecksums());
            StorageSchema.verify(schema, StorageSchema.observe(db));
            for (int i = 0; i < samples.size(); i++) {
                var sample = samples.get(i);
                String tenant = sample.column();
                StorageUpgrade.references(db, intents.get(i), sample, tenant, version);
                history(db, sample, tenant, intents.get(i), live ? Boolean.TRUE : null);
                if (live) {
                    var owners = new StorageOwnership(db, scope(), sample, tenant);
                    owners.verify(db, true, true);
                    erase(db, tenant, "prior");
                    history(db, sample, tenant, intents.get(i), null);
                    owners.verify(db, false, false);
                    StorageUpgrade.references(db, intents.get(i), sample, tenant, version);
                }
            }
            StorageUpgrade.references(db, historical, samples.getFirst(), "erased", version);
            history(db, samples.getFirst(), "erased", historical, null);
            history(db, samples.getFirst(), "unfinished", null, null);
            assertEquals(1, db.queryForObject("""
                    SELECT count(*) FROM kernel.typed_intent WHERE tenant_id = 'unfinished' AND status = 'STALE'
                    """, Integer.class), "SK007 kernel.typed_intent; preserve drained references");
            assertEquals(0, db.queryForObject("SELECT count(*) FROM " + scope().history(), Integer.class),
                    "SK005 residual history at public." + scope().history() + "; remove erased and discarded inputs");
            StorageUpgrade.restart(db, this, application -> {
                review.storageOnly(application.storageRoutes());
                StorageSchema.verify(schema, StorageSchema.observe(db));
                application.exercise(db, false);
                application.exercise(db, true);
                StorageUpgrade.references(db, historical, samples.getFirst(), "erased", version);
                StorageSchema.verify(schema, StorageSchema.observe(db));
            });
            completed.add(version);
        });
        StorageSchema.requireUpgrades(required, completed);
    }

    @Test
    default void promotesPendingInputAndRetainsOnlyReferencesAfterErasure() {
        var db = database();
        exercise(db, false);
        sharedHistory(db);
    }

    @Test
    default void staleInputIsRemovedWithoutHistory() {
        exercise(database(), true);
    }

    @Test
    default void storageOnlyLifecycleHasNoUnverifiedEndpoint() {
        StorageReview.reviewed(this, samples()).storageOnly(storageRoutes());
    }

    private void exercise(JdbcTemplate db, boolean stale) {
        var scope = scope();
        var samples = samples();
        StorageReview.reviewed(this, samples);
        for (var sample : samples) {
            String tenant = UUID.randomUUID().toString(), subject = UUID.randomUUID().toString();
            seed(db, sample, tenant, subject);
            var owners = new StorageOwnership(db, scope, sample, tenant);
            UUID offer = offer(sample, tenant, subject);
            UUID id = UUID.randomUUID();
            assertEquals(IntentStatus.PENDING, kernel().accept(offer, id, sample.payload()).status());
            history(db, sample, tenant, id, false);
            owners.verify(db, true, true);
            if (stale) assertEquals(1, db.update("UPDATE " + scope.projection()
                    + " SET state_version = state_version + 1 WHERE tenant_id = ?", tenant));
            var result = kernel().processNext(Instant.now()).orElseThrow();
            assertEquals(id, result.id());
            assertEquals(stale ? IntentStatus.STALE : IntentStatus.SUCCEEDED, result.status());
            assertEquals(2L, db.queryForObject("SELECT state_version FROM " + scope.projection()
                    + " WHERE tenant_id = ? AND " + scope.subject() + " = ?", Long.class, tenant, subject),
                    "SK007 Projected State at " + scope.projection());
            assertEquals(result.status(), kernel().accept(offer, id, sample.payload()).status(),
                    "SK005 replay at kernel.typed_intent; reconcile without duplicating input");
            history(db, sample, tenant, id, stale ? null : Boolean.TRUE);
            owners.verify(db, true, !stale);
            var receipts = kernel().findIntentEvents(tenant, id);
            erase(db, tenant, subject);
            assertEquals(result.status(), kernel().accept(offer, id, sample.payload()).status(),
                    "SK005 replay after erasure at kernel.typed_intent; never resurrect discarded input");
            history(db, sample, tenant, id, null);
            owners.verify(db, false, false);
            var events = kernel().findIntentEvents(tenant, id);
            assertTrue(receipts.equals(events) && events.size() == (stale ? 0 : 1),
                    "SK005 reference-only Execution Receipt at kernel.typed_event; preserve references after erasure");
            if (!stale) {
                assertEquals(sample.payload().actionType().eventTypes().getFirst().qualifiedName(), events.getFirst().eventType());
                StorageUpgrade.references(db, id, sample, tenant, "erasure", subject);
            }
        }
    }

    // Two subjects in the same tenant, plus the same subject key under another tenant.
    private void sharedHistory(JdbcTemplate db) {
        var sample = samples().getFirst();
        String tenant = UUID.randomUUID().toString(), other = UUID.randomUUID().toString();
        var tenants = List.of(tenant, tenant, other);
        String first = UUID.randomUUID().toString();
        var subjects = List.of(first, UUID.randomUUID().toString(), first);
        var ids = new java.util.ArrayList<UUID>();
        for (int i = 0; i < tenants.size(); i++) {
            String owner = tenants.get(i), subject = subjects.get(i);
            seed(db, sample, owner, subject);
            var id = kernel().accept(offer(sample, owner, subject), UUID.randomUUID(), sample.payload()).id();
            assertEquals(id, kernel().processNext(Instant.now()).orElseThrow().id());
            ids.add(id);
        }
        var remaining = new java.util.ArrayList<>(ids.subList(0, 2));
        appliedRows(db, tenant, sample, remaining);
        for (int i = 0; i < tenants.size(); i++) {
            erase(db, tenants.get(i), subjects.get(i));
            remaining.remove(ids.get(i));
            appliedRows(db, tenant, sample, remaining);
            appliedRows(db, other, sample, i < 2 ? List.of(ids.getLast()) : List.of());
            StorageUpgrade.references(db, ids.get(i), sample, tenants.get(i), "selective erasure", subjects.get(i));
        }
    }

    private void appliedRows(JdbcTemplate db, String tenant, Sample sample, List<UUID> ids) {
        new TransactionTemplate(new DataSourceTransactionManager(db.getDataSource())).executeWithoutResult(tx -> {
            db.execute("SET LOCAL ROLE kernel_runtime");
            db.queryForObject("SELECT set_config('kernel.tenant_id', ?, true)", String.class, tenant);
            var actual = db.query("SELECT tenant_id, intent_id, " + sample.column() + ", " + scope().applied()
                            + " FROM " + scope().history(),
                    (row, n) -> tenant.equals(row.getString(1)) && sample.value().equals(row.getObject(3))
                            && row.getBoolean(4) ? row.getObject(2) : null);
            assertTrue(actual.size() == ids.size() && actual.containsAll(ids),
                    "SK007 incomplete or residual history at public." + scope().history() + "; isolate tenants and erase only the selected subject");
        });
    }

    private void erase(JdbcTemplate db, String tenant, String subject) {
        assertEquals(1, db.update("DELETE FROM " + scope().projection() + " WHERE tenant_id = ? AND "
                + scope().subject() + " = ?", tenant, subject),
                "SK007 erasure at public." + scope().projection() + "; delete only the selected subject");
    }

    // Storage-level proof only. Never include a value in diagnostics.
    private void history(JdbcTemplate db, Sample sample, String tenant, UUID id, Boolean applied) {
        String table = scope().history();
        var rows = db.query("SELECT " + sample.column() + ", " + scope().applied() + ", intent_id FROM " + table
                        + " WHERE tenant_id = ?",
                (row, n) -> applied != null && sample.value().equals(row.getObject(1))
                        && applied.equals(row.getObject(2)) && id.equals(row.getObject(3)), tenant);
        assertEquals(applied == null ? List.of() : List.of(true), rows,
                "SK005 pending/applied ownership at public." + table + "." + sample.column() + "; retain one row per Intent");
        extract(db, sample, tenant, id, applied);
    }

    private void extract(JdbcTemplate db, Sample sample, String tenant, UUID id, Boolean applied) {
        String table = scope().history();
        new TransactionTemplate(new DataSourceTransactionManager(db.getDataSource())).executeWithoutResult(tx -> {
            db.execute("SET LOCAL ROLE kernel_runtime");
            db.queryForObject("SELECT set_config('kernel.tenant_id', ?, true)", String.class, tenant);
            // No WHERE tenant_id: independently exercise RLS, including a real other-tenant canary.
            var extract = db.query("SELECT tenant_id, intent_id, " + sample.column() + " FROM " + table
                            + " WHERE (" + scope().applied() + ") LIMIT 2",
                    (row, n) -> tenant.equals(row.getString(1)) && id.equals(row.getObject(2))
                            && sample.value().equals(row.getObject(3)));
            assertEquals(Boolean.TRUE.equals(applied) ? List.of(true) : List.of(), extract,
                    "SK007 applied history extract at public." + table + "; enforce tenant isolation and omit pending input");
            for (String role : List.of("kernel_runtime", "kernel_worker")) {
                db.execute("SET LOCAL ROLE " + role);
                for (String relation : List.of(table, scope().projection())) {
                    assertFalse(db.queryForObject("SELECT EXISTS(SELECT FROM " + relation
                                    + " WHERE tenant_id IS DISTINCT FROM ?)", Boolean.class, tenant),
                            "SK007 tenant leak at public." + relation + " for " + role + "; enforce RLS for all rows");
                }
            }
        });
    }

    @Test
    default void rejectsParallelHistoryAndUnclassifiedStorage() {
        var db = database();
        var sample = samples().getFirst();
        String tenant = UUID.randomUUID().toString();
        seed(db, sample, tenant, "subject");
        var owners = new StorageOwnership(db, scope(), sample, tenant);
        var intent = kernel().accept(offer(sample, tenant, "subject"), UUID.randomUUID(), sample.payload());
        assertEquals(intent.id(), kernel().processNext(Instant.now()).orElseThrow().id());
        owners.verify(db, true, true);
        new TransactionTemplate(new DataSourceTransactionManager(db.getDataSource())).executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            String history = scope().history();
            assertEquals(1, db.update("UPDATE kernel.typed_intent SET failure_reason = upper(encode(convert_to(?::text,"
                    + " 'UTF8'), 'hex')) WHERE id = ?", sample.marker(), intent.id()));
            rejects("SK005", "kernel.typed_intent.failure_reason", () -> owners.verify(db, true, true));
            assertEquals(1, db.update("UPDATE kernel.typed_intent SET failure_reason = NULL WHERE id = ?", intent.id()));
            assertEquals(1, db.update("INSERT INTO " + history + " SELECT (jsonb_populate_record(NULL::" + history
                    + ", to_jsonb(h) || jsonb_build_object('intent_id', gen_random_uuid()))).* FROM "
                    + history + " h WHERE tenant_id = ?", tenant));
            rejects("SK005", "duplicate or missing history at public." + history, () -> owners.verify(db, true, true));
            assertEquals(1, db.update("DELETE FROM " + history + " WHERE tenant_id = ? AND intent_id <> ?", tenant, intent.id()));
            owners.verify(db, true, true);
            unsupported(db, "type public.unknown_data", "CREATE DOMAIN unknown_data AS text");
            unsupported(db, "public.parallel_history", "CREATE TABLE parallel_history (body jsonb)");
            unsupported(db, "copy_history", """
                    CREATE FUNCTION copy_history() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN INSERT INTO parallel_history VALUES (to_jsonb(NEW)); RETURN NEW; END $$
                    """);
            unsupported(db, "duplicate_payload", "CREATE TRIGGER duplicate_payload AFTER UPDATE ON "
                    + sample.markerOwner() + " FOR EACH ROW EXECUTE FUNCTION copy_history()");
            assertEquals(1, db.update("UPDATE " + sample.markerOwner() + " SET tenant_id = tenant_id WHERE tenant_id = ?", tenant));
            rejects("SK005", "public.parallel_history.body", () -> owners.verify(db, true, true));
            unsupported(db, "column public." + scope().history() + ".hidden", "ALTER TABLE " + scope().history() + " ADD COLUMN hidden text");
            unsupported(db, "constraint public." + scope().history() + " extra_check",
                    "ALTER TABLE " + scope().history() + " ADD CONSTRAINT extra_check CHECK (true)");
            unsupported(db, "index public." + scope().history() + " extra_index",
                    "CREATE INDEX extra_index ON " + scope().history() + " (intent_id)");
            unsupported(db, "public.raw_history", "CREATE VIEW raw_history AS SELECT * FROM " + scope().history());
            unsupported(db, "kernel_runtime", "GRANT UPDATE ON " + scope().history() + " TO kernel_runtime");
            unsupported(db, "disabled internal trigger public." + history, "ALTER TABLE " + history + " DISABLE TRIGGER ALL");
            unsupported(db, "role kernel_runtime", "ALTER ROLE kernel_runtime BYPASSRLS");
        });
        db.update("DELETE FROM " + scope().projection() + " WHERE tenant_id = ?", tenant);
    }

    @Test
    default void rejectsLeakedExtractAndIncompleteErasure() {
        var db = database();
        var sample = samples().getFirst();
        String tenant = UUID.randomUUID().toString();
        seed(db, sample, tenant, "subject");
        var owners = new StorageOwnership(db, scope(), sample, tenant);
        UUID id = UUID.randomUUID();
        kernel().accept(offer(sample, tenant, "subject"), id, sample.payload());
        assertEquals(id, kernel().processNext(Instant.now()).orElseThrow().id());
        extract(db, sample, "other", id, null);
        new TransactionTemplate(new DataSourceTransactionManager(db.getDataSource())).executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            db.execute("ALTER TABLE " + scope().history() + " DISABLE ROW LEVEL SECURITY");
            rejects("SK007", "applied history extract at public." + scope().history(),
                    () -> extract(db, sample, "other", id, null));
            db.execute("RESET ROLE");
            db.execute("ALTER TABLE " + scope().history() + " ENABLE ROW LEVEL SECURITY");
            db.execute("ALTER TABLE " + scope().projection() + " DISABLE ROW LEVEL SECURITY");
            rejects("SK007", "tenant leak at public." + scope().projection(),
                    () -> extract(db, sample, "other", id, null));
            db.execute("RESET ROLE");
            db.execute("CREATE TABLE hidden_copy AS SELECT encode(convert_to(" + sample.column()
                    + "::text, 'UTF8'), 'base64') AS encoded FROM " + scope().history());
            rejects("SK005", "public.hidden_copy.encoded", () -> owners.verify(db, true, true));
            erase(db, tenant, "subject");
            rejects("SK005", "public.hidden_copy.encoded", () -> owners.verify(db, false, false));
        });
        erase(db, tenant, "subject");
        owners.verify(db, false, false);
    }

    @Test
    default void rejectsMissingUpgradeProof() {
        var review = StorageReview.reviewed(this, samples());
        var required = review.predecessors();
        var partial = new HashSet<>(required);
        partial.remove(required.getLast());
        rejects("SK007", "V" + required.getLast(), () -> StorageSchema.requireUpgrades(required, partial));
        partial.add("0");
        rejects("SK007", "unsupported predecessor Application V0", () -> StorageSchema.requireUpgrades(required, partial));
        var checksums = new java.util.ArrayList<>(scope().migrationChecksums());
        checksums.set(0, 0);
        var db = database();
        rejects("SK007", "changed Application migration V1__", () -> review.migrations(db, checksums));
        new TransactionTemplate(new DataSourceTransactionManager(db.getDataSource())).executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            assertEquals(1, db.update("UPDATE public.flyway_application_schema_history SET checksum = ? WHERE version = '1'",
                    checksums.getFirst()));
            rejects("SK007", "changed Application migration V1__", () -> review.migrations(db, checksums));
        });
    }

    private static void unsupported(JdbcTemplate db, String location, String ddl) {
        var before = StorageSchema.observe(db);
        db.execute(ddl);
        rejects("SK007", location, () -> StorageSchema.verify(before, StorageSchema.observe(db)));
    }

    private static void rejects(String rule, String location, Runnable check) {
        var failure = assertThrows(AssertionError.class, check::run);
        assertTrue(failure.getMessage().startsWith(rule + " ") && failure.getMessage().contains(location)
                && failure.getMessage().contains("; "), failure::getMessage);
    }
}
