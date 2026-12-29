package io.github.gmcnicol.taxi;

import static io.github.gmcnicol.taxi.OperationInventory.*;

import java.util.*;
import java.util.regex.Pattern;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;

/** Recognised execution sites, not permission by repository, package or transaction. */
final class Persistence {
    private static final Pattern MUTATION = Pattern.compile("\\b(insert\\s+into|update|delete\\s+from|merge\\s+into|truncate|call|alter|drop|create|copy)\\b");
    private static final Pattern TABLE = Pattern.compile("\\b(?:from|update|into)\\s+([a-z_][a-z_0-9]*(?:\\.[a-z_][a-z_0-9]*)?)\\b");
    private static final String DATA = SPRING + "data/";
    record Effect(Call call, boolean write, String verb, String table, boolean scoped, boolean intent) {}
    final Map<AbstractInsnNode, Effect> effects = new LinkedHashMap<>();
    final Map<Call, String> technicalShapes = new HashMap<>();
    private final OperationInventory inventory;

    Persistence(OperationInventory inventory) {
        this.inventory = inventory;
        for (Call call : inventory.calls.values()) {
            var target = call.target();
            var parents = inventory.ancestors(target.owner());
            String name = target.name();
            boolean jdbc = parents.stream().anyMatch(p -> p.startsWith("java/sql/") || p.startsWith(SPRING + "jdbc/"));
            boolean repository = parents.stream().anyMatch(p -> p.startsWith(DATA) && p.endsWith("Repository"));
            boolean jpa = parents.stream().anyMatch(p -> p.startsWith("jakarta/persistence/")
                    || p.startsWith("javax/persistence/") || p.startsWith("org/hibernate/"));
            if (jdbc) jdbc(call);
            else if (repository || jpa || target.owner().startsWith(DATA)) {
                var method = inventory.methods.get(target);
                boolean modifying = method != null && inventory.annotations(method.visibleAnnotations).stream()
                        .anyMatch(a -> a.endsWith("/Modifying;"));
                if (modifying || name.matches("(save|delete|remove|persist|merge|executeUpdate|executeBatch|insert|update|upsert|flush).*")) {
                    record(call, true, name, "", false, false);
                } else if (name.matches("(find|get|read|search|count|exists|stream|query|list|scroll|load|uniqueResult).*")) {
                    record(call, false, name, "", false, false);
                } else if (repository && call.implementations().isEmpty() || jpa && name.matches("(execute|doWork|unwrap)")) {
                    unresolved(call);
                }
            }
        }
    }

    private void jdbc(Call call) {
        String name = call.target().name();
        boolean query = name.startsWith("query") || name.equals("executeQuery");
        boolean execute = name.startsWith("execute") || name.matches("(batchUpdate|update.*|insertRow|deleteRow|addBatch|call)");
        if (!query && !execute) {
            if (call.target().owner().equals("java/sql/ResultSet") && (name.startsWith("get") || name.equals("next"))) {
                record(call, false, name, "", false, false);
            }
            if (call.target().owner().contains("/JdbcClient$") && name.matches("list|single|optional|stream")) {
                record(call, false, name, "", false, false);
            }
            return;
        }
        String sql = literal(call.argument(0));
        if (sql == null && call.instance()) {
            var prepared = inventory.calls.get(single(call.inputs().getFirst()));
            if (prepared != null && prepared.target().name().matches("prepareStatement|prepareCall|sql")) {
                sql = literal(prepared.argument(0));
            }
        }
        if (sql == null) {
            unresolved(call);
            record(call, !query, name, "", false, false);
            return;
        }
        if (name.equals("execute") && Set.of("SET LOCAL ROLE kernel_runtime", "SET LOCAL ROLE kernel_worker").contains(sql)
                || name.equals("queryForObject") && sql.equals("SELECT set_config('kernel.tenant_id', ?, true)")) return;
        String text = sql.strip().toLowerCase(Locale.ROOT).replaceFirst(";$", "").replaceAll("\\s+", " ");
        var mutation = MUTATION.matcher(text);
        boolean write = !query || mutation.find();
        var table = TABLE.matcher(text);
        String target = table.find() ? table.group(1) : "";
        String verb = text.split(" ", 2)[0];
        if (text.contains(";") || text.contains("--") || text.contains("/*")
                || write && !Set.of("insert", "update", "delete").contains(verb)
                || !write && !Set.of("select", "with").contains(verb)) {
            unresolved(call);
            target = "";
        }
        if (!target.isEmpty() && name.equals("update")) {
            // A declaration cannot broaden either statement shape or introduce a payload column.
            if (text.equals("update " + target + " set lease_owner = ?, lease_until = ? "
                    + "where tenant_id = ? and id = ? and lease_until < ?")) {
                technicalShapes.put(call, "LEASE");
            }
            if (text.equals("insert into " + target + " (tenant_id, intent_id, sequence) values (?, ?, ?)")) {
                technicalShapes.put(call, "OUTBOX_REFERENCE");
            }
        }
        boolean insert = verb.equals("insert");
        record(call, write, verb, target, keyed(text, "tenant_id", insert), keyed(text, "intent_id", insert));
    }

    private static boolean keyed(String sql, String column, boolean insert) {
        return insert ? sql.matches(".*\\b" + column + "\\b.*") || sql.contains(" values (") && !sql.contains(") values")
                : sql.matches(".*\\bwhere\\b.*\\b" + column + " *= *\\?.*");
    }

    private void record(Call call, boolean write, String verb, String table, boolean scoped, boolean intent) {
        effects.put(call.instruction(), new Effect(call, write, verb, table, scoped, intent));
    }

    private void unresolved(Call call) {
        inventory.violations.add("SK006: " + call.site() + inventory.path(call.caller())
                + " unresolved persistence operation; use one statically identifiable statement or repository operation");
    }

    private static AbstractInsnNode single(Set<AbstractInsnNode> values) {
        return values.size() == 1 ? values.iterator().next() : null;
    }

    private static String literal(Set<AbstractInsnNode> values) {
        return single(values) instanceof LdcInsnNode constant && constant.cst instanceof String sql ? sql : null;
    }
}
