package io.github.gmcnicol.kernel.contract;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.jdbc.core.JdbcTemplate;

/** Compare whole-database row multisets in the isolated acceptance database, never print their contents. */
final class OperationState {
    private final JdbcTemplate jdbc;
    private final Map<String, List<String>> before;

    OperationState(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        before = rows();
    }

    private Map<String, List<String>> rows() {
        return jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Map<String, List<String>>>) connection -> {
            var tables = new TreeMap<String, List<String>>();
            // Rediscover tables each time, then read all rows in one statement without collapsing duplicates.
            var selects = new java.util.StringJoiner(" UNION ALL ");
            try (var query = connection.createStatement(); var names = query.executeQuery("""
                    select format('%I.%I', schemaname, tablename),
                           format('select %L, to_jsonb(t)::text from %I.%I t',
                                  format('%I.%I', schemaname, tablename), schemaname, tablename)
                    from pg_tables where schemaname !~ '^pg_' and schemaname <> 'information_schema'
                    """)) {
                while (names.next()) {
                    tables.put(names.getString(1), new ArrayList<>());
                    selects.add(names.getString(2));
                }
            }
            if (!tables.isEmpty()) {
                try (var query = connection.createStatement(); var data = query.executeQuery(selects.toString())) {
                    while (data.next()) tables.get(data.getString(1)).add(data.getString(2));
                }
            }
            return tables;
        });
    }

    void expect(Map<String, Integer> inserts, String... updates) {
        expectChanges(inserts, "", updates);
    }

    void expectDiscard(String candidate) {
        expectChanges(Map.of("kernel.typed_intent_audit", 2), "public." + candidate, "kernel.typed_intent");
    }

    private void expectChanges(Map<String, Integer> inserts, String deleted, String... updates) {
        var after = rows();
        assertTrue(deleted.isEmpty() || before.containsKey(deleted), "SK009: missing discard target");
        assertTrue(before.keySet().equals(after.keySet()) && after.keySet().containsAll(inserts.keySet())
                && after.keySet().containsAll(List.of(updates)), "SK009: unexpected storage targets");
        for (var entry : before.entrySet()) {
            String table = entry.getKey();
            var added = new ArrayList<>(after.get(table));
            int removed = 0;
            for (var row : entry.getValue()) if (!added.remove(row)) removed++;
            int replacements = List.of(updates).contains(table) ? 1 : 0;
            assertTrue(removed == replacements + (deleted.equals(table) ? 1 : 0)
                    && added.size() == replacements + inserts.getOrDefault(table, 0), "SK009: unexpected durable effects");
        }
    }
}
