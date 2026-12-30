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
            try (var query = connection.createStatement(); var names = query.executeQuery("""
                    select format('%I.%I', schemaname, tablename) from pg_tables
                    where schemaname !~ '^pg_' and schemaname <> 'information_schema'
                    """); var rows = connection.createStatement()) {
                while (names.next()) {
                    String table = names.getString(1);
                    var values = new ArrayList<String>();
                    try (var data = rows.executeQuery("select to_jsonb(t)::text from " + table + " t")) {
                        while (data.next()) values.add(data.getString(1));
                    }
                    tables.put(table, values);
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
