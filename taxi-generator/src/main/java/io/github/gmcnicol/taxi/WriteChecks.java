package io.github.gmcnicol.taxi;

import static io.github.gmcnicol.taxi.ApplicationChecks.Role;
import static io.github.gmcnicol.taxi.OperationInventory.Method;
import static io.github.gmcnicol.taxi.Persistence.Effect;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** A callback authorises a particular effect, not all statements in its transaction. */
final class WriteChecks {
    private final OperationInventory inventory;
    private final Persistence persistence;
    private final Map<Method, Set<Role>> exclusive;
    private final Set<String> projection = new HashSet<>();
    private final Map<String, Set<String>> pending = new HashMap<>();
    private final Map<Role, Set<String>> consumed = new HashMap<>();
    private final boolean workflowStorage;
    private final Set<String> histories = new HashSet<>();
    private final Map<String, Set<String>> projectorTargets = new HashMap<>();

    WriteChecks(OperationInventory inventory, Persistence persistence, Map<Method, Set<Role>> exclusive) {
        this.inventory = inventory;
        this.persistence = persistence;
        this.exclusive = exclusive;
        workflowStorage = exclusive.values().stream().flatMap(Set::stream).anyMatch(role -> role.kind().equals("readState"));
    }

    /** External review file, never discovered in Application resources. One line per exact reviewed effect:
     * v2|LEASE or OUTBOX_REFERENCE|binary.Class.method(JVM descriptor)|relation|class SHA-256|owner|expiry (UTC).
     * A changed class, additional call site, different target or different registration needs fresh review. */
    void verify(Path classes, Path review, Properties report, List<ApplicationChecks.Action> actions) throws IOException {
        Set<String> declarations = new HashSet<>();
        if (review != null) {
            for (String line : Files.readAllLines(review)) {
                String[] fields = line.split("\\|", -1);
                try {
                    if (fields.length != 7 || !fields[0].equals("v2") || fields[5].isBlank()
                            || !java.time.Instant.parse(fields[6]).isAfter(java.time.Instant.now())) {
                        inventory.violations.add("SK006: require a named owner and unexpired v2 technical operation review");
                    } else if (!declarations.add(String.join("|", Arrays.copyOf(fields, 5)))) {
                        inventory.violations.add("SK006: remove duplicate technical operation review");
                    }
                } catch (java.time.format.DateTimeParseException invalid) {
                    inventory.violations.add("SK006: supply an ISO-8601 expiry for the technical operation review");
                }
            }
        }
        for (Effect effect : persistence.effects.values()) {
            if (effect.write() || effect.table().isEmpty() || !effect.scoped()) continue;
            for (Role role : roles(effect)) {
                if (role.kind().equals("readState")) projection.add(effect.table());
                if (role.kind().equals("readCandidate") && effect.intent()) {
                    pending.computeIfAbsent(role.identity(), ignored -> new HashSet<>()).add(effect.table());
                }
            }
        }
        if ("2".equals(report.getProperty("profile.schema"))) checkScopes(report, actions);
        for (Effect effect : persistence.effects.values()) {
            if (!effect.write()) continue;
            var call = effect.call();
            var roles = roles(effect);
            var purpose = persistence.technicalShapes.get(call);
            if (purpose != null) {
                var method = call.caller();
                boolean worker = inventory.jobs.contains(method) && !inventory.routes.contains(method)
                        && inventory.callers(method).isEmpty();
                boolean projector = !roles.isEmpty() && roles.stream().allMatch(r -> r.kind().equals("PROJECTOR"));
                if (!inventory.dependencies.containsKey(method.owner())
                        && (purpose.equals("LEASE") ? worker : projector) && !projection.contains(effect.table())
                        && pending.values().stream().noneMatch(set -> set.contains(effect.table()))) {
                    String key = "v2|" + purpose + "|" + method.display() + method.desc() + "|" + effect.table() + "|"
                            + PackageCheck.sha256(classes.resolve(method.owner() + ".class"));
                    if (declarations.remove(key)) continue;
                }
            }
            if (purpose != null || roles.isEmpty() || !roles.stream().allMatch(role -> matches(effect, role))) {
                String reason = effect.verb().equals("dirty") ? "managed state by dirty checking without a verified storage target"
                        : purpose != null ? "without matching role and independent technical review"
                        : roles.isEmpty() ? "outside a bound Event projector or workflow callback"
                        : "not a unique scoped effect for " + roles.iterator().next().kind();
                inventory.violations.add("SK002: " + call.site() + inventory.path(call.caller()) + " writes "
                        + (effect.table().isEmpty() ? "" : effect.table() + " ") + reason
                        + "; use Kernel execution and isolate the canonical mutation");
            }
        }
        if (!histories.isEmpty()) {
            for (String kind : List.of("saveCandidate", "discardCandidate")) {
                var writers = consumed.entrySet().stream().filter(entry -> entry.getKey().kind().equals(kind)).toList();
                if (writers.size() != 1 || !writers.get(0).getValue().equals(histories))
                    inventory.violations.add("SK002: require one scoped " + kind + " per reviewed history");
            }
        }
        if (!declarations.isEmpty()) inventory.violations.add("SK006: stale or unsupported technical operation review; "
                + "match each v2 declaration to one worker lease or bound reference-only outbox insert");
    }

    private void checkScopes(Properties report, List<ApplicationChecks.Action> actions) {
        var scopes = new HashSet<String>();
        var projections = new HashSet<String>();
        for (var action : actions) {
            String[] fields = report.getProperty("profile.scope." + action.projection(), "").split(",", -1);
            if (fields.length < 4 || fields[0].equals(fields[1])) {
                inventory.violations.add("SK007: missing or overlapping scope for " + action.projection());
                continue;
            }
            if (scopes.add(action.projection()) && (!projections.add(fields[0]) || !histories.add(fields[1])))
                inventory.violations.add("SK005: competing storage owners for " + action.projection());
            var targets = Set.of(fields[0], fields[1]);
            for (String event : action.events()) {
                var previous = projectorTargets.putIfAbsent(event, targets);
                if (previous != null && !previous.equals(targets))
                    inventory.violations.add("SK005: ambiguous projector scope for " + event);
            }
        }
        if (!Collections.disjoint(projections, histories) || !projection.equals(projections)
                || pending.size() != 1 || !pending.values().iterator().next().equals(histories))
            inventory.violations.add("SK005: reconcile every state and pending read with its reviewed workflow scope");
    }

    private Set<Role> roles(Effect effect) {
        return exclusive.getOrDefault(effect.call().caller(), Set.of());
    }

    private boolean matches(Effect effect, Role role) {
        if (effect.table().isEmpty()) return false;
        var used = consumed.computeIfAbsent(role, ignored -> new HashSet<>());
        boolean candidate = effect.scoped() && effect.intent()
                && (histories.isEmpty() ? pending.getOrDefault(role.identity(), Set.of()).equals(Set.of(effect.table()))
                        : histories.contains(effect.table()) && histories.equals(pending.get(role.identity())));
        return switch (role.kind()) {
            case "saveCandidate" -> candidate && effect.verb().equals("insert") && used.add(effect.table())
                    && counterpart(role, effect.table(), "discardCandidate", "delete");
            case "discardCandidate" -> candidate && effect.verb().equals("delete") && used.add(effect.table())
                    && counterpart(role, effect.table(), "saveCandidate", "insert");
            case "PROJECTOR" -> {
                // Without workflow storage only one concrete, exclusive projection statement can be inferred.
                if (!workflowStorage && pending.isEmpty()) yield used.add("projection");
                if (!effect.scoped() || !effect.verb().equals("update")) yield false;
                if (!projectorTargets.isEmpty() && !projectorTargets.getOrDefault(role.identity(), Set.of()).contains(effect.table()))
                    yield false;
                if (projection.contains(effect.table())) yield used.add("projection");
                yield effect.intent() && pending.values().stream().anyMatch(t -> t.contains(effect.table()))
                        && used.add("promotion");
            }
            default -> false;
        };
    }

    private boolean counterpart(Role role, String table, String kind, String verb) {
        return persistence.effects.values().stream().anyMatch(other -> other.write() && other.scoped() && other.intent()
                && other.table().equals(table) && other.verb().equals(verb)
                && roles(other).stream().anyMatch(r -> r.kind().equals(kind) && r.identity().equals(role.identity())));
    }
}
