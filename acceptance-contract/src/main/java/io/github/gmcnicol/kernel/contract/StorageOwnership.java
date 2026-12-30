package io.github.gmcnicol.kernel.contract;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import io.github.gmcnicol.kernel.contract.StorageLifecycleContract.Sample;
import io.github.gmcnicol.kernel.contract.StorageLifecycleContract.Scope;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Match the owner down to a column, not just the number of rows in an expected table. */
final class StorageOwnership {
    private final Map<String, Set<String>> values = new HashMap<>();
    private final Map<String, String> otherRelations = new HashMap<>();
    private final Scope scope;
    private final String tenant;

    StorageOwnership(JdbcTemplate db, Scope scope, Sample sample, String tenant, java.util.List<Scope> scopes) {
        this.scope = scope;
        this.tenant = tenant;
        for (var field : sample.components()) {
            if (!(field.value() instanceof Boolean)) track(scope.history(), field.column(), field.value().toString());
        }
        // Low-cardinality fields require structural checks (typed history, reviewed schema and unchanged other owners).
        var row = projection(db);
        row.forEach((column, value) -> {
            if (!column.equals("tenant_id") && !column.equals(scope.subject()) && value != null
                    && value.toString().length() >= 16 && (value instanceof String || value instanceof java.util.UUID))
                track(scope.projection(), column, value.toString());
        });
        if (scope.projection().equals(sample.markerOwner()))
            assertTrue(row.containsValue(sample.marker()), "SK005 missing probe at public." + scope.projection() + "; seed a unique value");
        for (var reviewed : scopes) {
            for (String table : reviewed.additional().keySet()) otherRelations.put(table, contents(db, table));
            if (!reviewed.equals(scope)) {
                otherRelations.put(reviewed.projection(), contents(db, reviewed.projection()));
                otherRelations.put(reviewed.history(), contents(db, reviewed.history()));
            }
        }
        // A low-cardinality or transformed value cannot identify the tenant that lost or gained a row.
        for (String table : Set.of(scope.projection(), scope.history())) otherRelations.put(table, contents(db, table));
    }

    private Map<String, Object> projection(JdbcTemplate db) {
        var rows = db.queryForList("SELECT * FROM " + scope.projection() + " WHERE tenant_id = ?", tenant);
        assertTrue(rows.size() <= 1, "SK005 duplicate projection at public." + scope.projection() + "; retain one subject");
        return rows.isEmpty() ? Map.of() : rows.getFirst();
    }

    private String contents(JdbcTemplate db, String table) {
        String sql = "SELECT coalesce(jsonb_agg(t ORDER BY to_jsonb(t))::text, '[]') FROM " + table + " t";
        return !scope.projection().equals(table) && !scope.history().equals(table) ? db.queryForObject(sql, String.class)
                : db.queryForObject(sql + " WHERE tenant_id IS DISTINCT FROM ?", String.class, tenant);
    }

    private void track(String table, String column, String value) {
        var representations = new HashSet<String>();
        representations.add(value);
        representations.add(value.toUpperCase(java.util.Locale.ROOT));
        representations.add(value.toLowerCase(java.util.Locale.ROOT));
        String compact = value.replace("-", "");
        if (!compact.isEmpty()) representations.add(compact);
        representations.add(java.net.URLEncoder.encode(value, UTF_8));
        if (value.matches("\\d{4}-\\d{2}-\\d{2}T.*Z")) {
            var instant = Instant.parse(value);
            representations.add(Long.toString(instant.toEpochMilli()));
            representations.add(Long.toString(instant.getEpochSecond()));
        }
        for (String text : Set.copyOf(representations)) {
            byte[] bytes = text.getBytes(UTF_8);
            representations.add(HexFormat.of().formatHex(bytes));
            representations.add(HexFormat.of().withUpperCase().formatHex(bytes));
            representations.add(Base64.getEncoder().withoutPadding().encodeToString(bytes));
            representations.add(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes));
            representations.add(new StringBuilder(text).reverse().toString());
        }
        values.put("public." + table + "." + column, representations);
    }

    void verify(JdbcTemplate db, boolean projection, boolean history) {
        new TransactionTemplate(new DataSourceTransactionManager(db.getDataSource())).executeWithoutResult(tx -> {
            var current = projection(db);
            assertEquals(projection, !current.isEmpty(), "SK007 erasure at public." + scope.projection() + "; verify physical deletion");
            otherRelations.forEach((table, before) -> assertTrue(before.equals(contents(db, table)),
                    "SK005 second owner at public." + table + "; remove writes outside the bound projection and history"));
            assertEquals(history ? 1 : 0, db.queryForObject("SELECT count(*) FROM " + scope.history()
                    + " WHERE tenant_id = ?", Integer.class, tenant),
                    "SK005 duplicate or missing history at public." + scope.history() + "; retain one row per Intent");
            var tables = db.queryForList("""
                    SELECT format('%I.%I', nspname, relname) FROM pg_class JOIN pg_namespace ON relnamespace = pg_namespace.oid
                    WHERE nspname !~ '^pg_' AND nspname <> 'information_schema' AND relkind IN ('r','m')
                    """, String.class);
            var counts = new HashMap<String, Integer>();
            for (String table : tables) {
                boolean unreviewed = !table.startsWith("kernel.") && !table.equals("public.flyway_application_schema_history")
                        && !(table.startsWith("public.") && otherRelations.containsKey(table.substring("public.".length())));
                db.query("SELECT field.key, field.value FROM " + table + " t CROSS JOIN LATERAL jsonb_each_text(to_jsonb(t)) AS field(key,value) "
                        + "WHERE field.value IS NOT NULL", row -> {
                    String location = table + "." + row.getString(1);
                    if (unreviewed) duplicate(location);
                    String text = row.getString(2);
                    values.forEach((owner, encodings) -> {
                        for (String encoding : encodings) {
                            int index = text.indexOf(encoding);
                            if (index < 0) continue;
                            if (!location.equals(owner) || !text.equals(encoding)) duplicate(location);
                            counts.merge(owner, 1, Integer::sum);
                            break;
                        }
                    });
                });
            }
            values.forEach((owner, encodings) -> {
                boolean expected = owner.startsWith("public." + scope.history() + ".") ? history
                        : current.get(owner.substring(owner.lastIndexOf('.') + 1)) != null;
                if (counts.getOrDefault(owner, 0) != (expected ? 1 : 0)) duplicate(owner);
            });
        });
    }

    private static void duplicate(String location) {
        fail("SK005 payload ownership at " + location + "; retain one canonical value and only references elsewhere");
    }
}
