package io.github.gmcnicol.taxi;

import static io.github.gmcnicol.taxi.OperationInventory.*;
import static org.objectweb.asm.Opcodes.*;

import java.util.*;
import java.util.regex.Pattern;
import org.objectweb.asm.tree.*;

/** Recognised execution sites, not permission by repository, package or transaction. */
final class Persistence {
    private static final Pattern MUTATION = Pattern.compile("\\b(insert\\s+into|update|delete\\s+from|merge\\s+into|truncate|call|alter|drop|create|copy)\\b");
    private static final Pattern TABLE = Pattern.compile("\\b(?:from|update|into)\\s+([a-z_][a-z_0-9]*(?:\\.[a-z_][a-z_0-9]*)?)\\b");
    private static final Pattern FUNCTION = Pattern.compile("\\b([a-z_][a-z_0-9.]*) *\\(");
    private static final Set<String> READ_FUNCTIONS = Set.of("count", "min", "max", "sum", "avg", "lower", "upper", "length",
            "cast", "coalesce", "nullif", "trim", "substring", "concat", "now", "gen_random_uuid", "date_trunc", "round", "abs", "distinct",
            "exists", "in", "as", "select", "where", "and", "or", "not", "from", "on", "values", "over", "filter");
    private static final String DATA = SPRING + "data/";
    private final Set<AbstractInsnNode> managed = new HashSet<>();
    private final Map<String, List<Value>> assigned = new HashMap<>();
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
            boolean repository = parents.stream().anyMatch(p -> p.startsWith(DATA) && p.endsWith("Repository")
                    || inventory.classes.containsKey(p) && inventory.annotations(inventory.classes.get(p).visibleAnnotations)
                            .contains("L" + DATA + "repository/RepositoryDefinition;"));
            boolean jpa = parents.stream().anyMatch(p -> p.startsWith("jakarta/persistence/")
                    || p.startsWith("javax/persistence/") || p.startsWith("org/hibernate/"));
            if (jdbc) jdbc(call);
            else if (repository || jpa || target.owner().startsWith(DATA)) {
                var annotations = new HashSet<String>();
                for (String parent : parents) {
                    var method = inventory.methods.get(new Method(parent, name, target.desc()));
                    if (method == null || method.visibleAnnotations == null) continue;
                    annotations.addAll(inventory.annotations(method.visibleAnnotations));
                    for (var annotation : method.visibleAnnotations) {
                        if (!annotation.desc.endsWith("/Query;") && !annotation.desc.endsWith("/NativeQuery;")) continue;
                        if (annotation.values == null || !annotation.values.contains("value")) {
                            unresolved(call);
                            continue;
                        }
                        for (int i = 0; i < annotation.values.size(); i += 2) {
                            if (Set.of("value", "countQuery").contains(annotation.values.get(i))
                                    && annotation.values.get(i + 1) instanceof String sql && !readStatement(normalise(sql))) unresolved(call);
                        }
                    }
                }
                boolean procedure = annotations.stream().anyMatch(a -> a.endsWith("/Procedure;"))
                        || jpa && name.matches("execute|create(Named)?StoredProcedureQuery|createStoredProcedureCall|getOutputs");
                if (procedure || annotations.stream().anyMatch(a -> a.endsWith("/Modifying;"))
                        || name.matches("(save|delete|remove|persist|merge|executeUpdate|executeBatch|insert|update|upsert|flush|replicate).*")) {
                    if (procedure) unresolved(call);
                    record(call, true, name, "", false, false);
                } else if (jpa && name.matches("create(Native|Mutation|Selection)?Query")) {
                    String sql = literal(call.argument(0));
                    if (sql == null || !readStatement(normalise(sql))) unresolved(call);
                } else if (jpa && name.matches("doWork|doReturningWork|unwrap|createNamed.*Query")) {
                    unresolved(call);
                } else if (name.matches("(find|get|read|search|count|exists|stream|query|list|scroll|load|uniqueResult).*")) {
                    record(call, false, name, "", false, false);
                    if ((repository || jpa) && !name.startsWith("count") && !name.startsWith("exists")) managed.add(call.instruction());
                } else if (repository && call.implementations().isEmpty()) unresolved(call);
            }
        }
        if (!managed.isEmpty()) dirtyState();
    }

    /** Only receivers linked to a managed load, not all entity constructors, setters or transactional code. */
    private void dirtyState() {
        inventory.flows.forEach((method, flow) -> flow.operands.forEach((node, inputs) -> {
            if (node instanceof FieldInsnNode field && (node.getOpcode() == PUTFIELD || node.getOpcode() == PUTSTATIC)) {
                var stores = assigned.computeIfAbsent(field.owner + "." + field.name, ignored -> new ArrayList<>());
                inputs.getLast().forEach(n -> stores.add(new Value(method, n)));
            }
        }));
        inventory.flows.forEach((method, flow) -> {
            int line = 0;
            for (var node : inventory.methods.get(method).instructions) {
                if (node instanceof LineNumberNode number) line = number.line;
                var inputs = flow.operands.get(node);
                if (inputs == null || inputs.isEmpty()) continue;
                var call = inventory.calls.get(node);
                if (node.getOpcode() == PUTFIELD || BytecodeFlow.arrayStore(node)) {
                    if (node instanceof FieldInsnNode field && transientField(field)) continue;
                    var target = node instanceof FieldInsnNode field ? new Method(field.owner, field.name, "()V")
                            : new Method(method.owner(), "arrayStore", "()V");
                    call = new Call(method, line, node, target, inputs, List.of());
                } else {
                    if (call == null || !call.instance() || !call.implementations().isEmpty()) continue;
                    // The result list is not an entity-owned collection. Filtering a page for display is local.
                    boolean memberMutation = call.target().owner().startsWith("java/util/")
                            && call.target().name().matches("add|addAll|set|put|putAll|remove|removeIf|clear|replace|replaceAll")
                            && !managed.containsAll(inputs.getFirst());
                    if (!memberMutation && !inventory.unresolved(call)) continue;
                }
                if (managedReceiver(method, inputs.getFirst())) record(call, true, "dirty", "", false, false);
            }
        });
    }

    private boolean transientField(FieldInsnNode field) {
        var type = inventory.classes.get(field.owner);
        return type != null && type.fields.stream().anyMatch(f -> f.name.equals(field.name)
                && ((f.access & ACC_TRANSIENT) != 0 || inventory.annotations(f.visibleAnnotations).stream().anyMatch(a ->
                a.equals("Ljakarta/persistence/Transient;") || a.equals("Ljavax/persistence/Transient;"))));
    }

    private record Value(Method method, AbstractInsnNode node) {}

    private boolean managedReceiver(Method method, Set<AbstractInsnNode> receiver) {
        var queue = new ArrayDeque<Value>();
        var seen = new HashSet<Value>();
        receiver.forEach(n -> queue.add(new Value(method, n)));
        while (!queue.isEmpty()) {
            var value = queue.remove();
            if (!seen.add(value)) continue;
            var node = value.node;
            if (managed.contains(node)) return true;
            var flow = inventory.flows.get(value.method);
            Integer position = flow.parameters.get(node);
            if (position != null) {
                for (var edge : inventory.callers(value.method)) {
                    var actual = position < edge.inputs().size() ? edge.inputs().get(position) : inventory.elements.getOrDefault(edge, Set.of());
                    actual.forEach(n -> queue.add(new Value(edge.caller(), n)));
                }
            } else if (node instanceof FieldInsnNode field) {
                queue.addAll(assigned.getOrDefault(field.owner + "." + field.name, List.of()));
                if (node.getOpcode() == GETFIELD && !transientField(field)) {
                    flow.operands.get(node).getFirst().forEach(n -> queue.add(new Value(value.method, n)));
                }
            } else if (node.getOpcode() == AALOAD) {
                flow.operands.get(node).getFirst().forEach(n -> queue.add(new Value(value.method, n)));
            } else if (inventory.calls.containsKey(node)) {
                var call = inventory.calls.get(node);
                for (var impl : call.implementations()) {
                    var callee = inventory.flows.get(impl);
                    if (callee != null) for (var result : callee.returns) {
                        callee.operands.get(result).getFirst().forEach(n -> queue.add(new Value(impl, n)));
                    }
                }
                if (call.target().owner().startsWith("java/util/") && !call.reference()
                        && call.target().name().matches("get|orElse.*|iterator|next|getFirst|getLast|stream|findFirst|findAny|filter|of|ofNullable|requireNonNull")) {
                    for (var input : call.inputs()) input.forEach(n -> queue.add(new Value(value.method, n)));
                }
            }
        }
        return false;
    }

    private void jdbc(Call call) {
        String name = call.target().name();
        String owner = call.target().owner();
        if (name.equals("unwrap")) {
            unresolved(call);
            return;
        }
        boolean client = owner.contains("/JdbcClient$");
        boolean query = name.startsWith("query") || name.equals("executeQuery") || client && name.matches("list|single|optional|stream|set");
        boolean execute = name.startsWith("execute") || name.matches("batchUpdate|update.*|insertRow|deleteRow|addBatch|call|prepareCall")
                || owner.matches("java/sql/(Blob|Clob|NClob|SQLXML)") && (name.startsWith("set") || name.equals("truncate"));
        if (!query && !execute) {
            if (call.target().owner().equals("java/sql/ResultSet") && (name.startsWith("get") || name.equals("next"))) {
                record(call, false, name, "", false, false);
            }
            return;
        }
        String sql = client ? null : literal(call.argument(0));
        var cursor = call;
        var visited = new HashSet<Call>();
        while (sql == null && cursor.instance() && visited.add(cursor)) {
            cursor = inventory.calls.get(single(cursor.inputs().getFirst()));
            if (cursor == null) break;
            if (cursor.target().name().matches("prepareStatement|prepareCall|sql")) {
                sql = literal(cursor.argument(0));
                break;
            }
            if (!client || !cursor.target().owner().contains("/JdbcClient$")) break;
        }
        if (sql == null) {
            unresolved(call);
            record(call, !query, name, "", false, false);
            return;
        }
        if (name.equals("execute") && Set.of("SET LOCAL ROLE kernel_runtime", "SET LOCAL ROLE kernel_worker").contains(sql)
                || name.equals("queryForObject") && sql.equals("SELECT set_config('kernel.tenant_id', ?, true)")) return;
        String text = normalise(sql);
        var mutation = MUTATION.matcher(text);
        boolean write = !query || mutation.find();
        var table = TABLE.matcher(text);
        String target = table.find() ? table.group(1) : "";
        String verb = text.split(" ", 2)[0];
        if (text.contains(";") || text.contains("--") || text.contains("/*") || text.contains("\"") || text.contains("$")
                || write && (!Set.of("insert", "update", "delete").contains(verb) || target.isEmpty()
                        || !knownExpressions(text.substring(table.end())))
                || !write && !readStatement(text) || name.equals("prepareCall") || name.equals("call")) {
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

    private static String normalise(String sql) {
        return sql.strip().toLowerCase(Locale.ROOT).replaceFirst(";$", "").replaceAll("\\s+", " ");
    }

    // SELECT can invoke an arbitrary routine. Only recognise known expressions; never infer purity from the verb.
    private static boolean readStatement(String sql) {
        if (!sql.matches("(select|with|from) .+") || MUTATION.matcher(sql).find() || sql.contains(" into ") || sql.contains("$")
                || sql.contains(";") || sql.contains("--") || sql.contains("/*") || sql.contains("\"")) return false;
        return knownExpressions(sql);
    }

    private static boolean knownExpressions(String sql) {
        var function = FUNCTION.matcher(sql);
        while (function.find()) if (!READ_FUNCTIONS.contains(function.group(1))) return false;
        return true;
    }

    private static boolean keyed(String sql, String column, boolean insert) {
        if (insert) {
            int start = sql.indexOf('('), end = sql.indexOf(')');
            return start >= 0 && end > start && sql.substring(end + 1).stripLeading().startsWith("values")
                    && Arrays.stream(sql.substring(start + 1, end).split(",")).map(String::strip).anyMatch(column::equals);
        }
        return !sql.matches(".*\\bor\\b.*") && sql.matches(".*\\bwhere\\b.*\\b" + column + " *= *\\?.*");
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
