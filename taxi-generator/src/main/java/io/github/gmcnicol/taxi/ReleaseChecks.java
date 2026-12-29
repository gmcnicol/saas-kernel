package io.github.gmcnicol.taxi;

import static io.github.gmcnicol.taxi.ApplicationChecks.Role;
import static io.github.gmcnicol.taxi.OperationInventory.*;
import static org.objectweb.asm.Opcodes.*;

import java.util.*;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;

/** Finite method summaries: results depend on specific formal inputs and/or observed sources.
 * Substitute only the actual arguments of this call; a shared formatter must not mix callers. */
final class ReleaseChecks {
    private enum Kind { PARAMETER, RAW, AUTHORISED, STATE, ACTION, OFFER }
    private record Origin(Kind kind, Method method, AbstractInsnNode instruction) {}
    private final OperationInventory inventory;
    private final Persistence persistence;
    private final Map<String, String> roles;
    private final Map<Method, Set<Role>> exclusive;
    private final Map<AbstractInsnNode, Set<Origin>> values = new HashMap<>();
    private final Map<Method, Set<Origin>> results = new HashMap<>();
    private final Map<Call, Set<AbstractInsnNode>> elements = new HashMap<>();

    ReleaseChecks(OperationInventory inventory, Persistence persistence, Map<String, String> roles,
                  Map<Method, Set<Role>> exclusive) {
        this.inventory = inventory;
        this.persistence = persistence;
        this.roles = roles;
        this.exclusive = exclusive;
    }

    void verify() {
        inventory.flows.forEach(this::seed);
        boolean changed;
        do {
            changed = false;
            for (var entry : inventory.flows.entrySet()) {
                var method = entry.getKey();
                var flow = entry.getValue();
                for (var node : inventory.methods.get(method).instructions) {
                    if (!flow.operands.containsKey(node)) continue;
                    var output = values.computeIfAbsent(node, ignored -> new HashSet<>());
                    int size = output.size();
                    collect(output, flow.extra.getOrDefault(node, Set.of()));
                    var call = inventory.calls.get(node);
                    if (call != null && !call.implementations().isEmpty()) {
                        for (Method impl : call.implementations()) {
                            for (Origin origin : results.getOrDefault(impl, Set.of())) substitute(output, call, origin);
                        }
                    } else if (call == null || !boundary(call) && !persistence.effects.containsKey(node)) {
                        for (var input : flow.operands.get(node)) collect(output, input);
                    }
                    changed |= output.size() != size;
                    if (flow.returns.contains(node)) changed |= results.computeIfAbsent(method, ignored -> new HashSet<>()).addAll(output);
                }
            }
        } while (changed);

        for (Method method : inventory.flows.keySet()) {
            Set<Origin> result = results.getOrDefault(method, Set.of());
            if (inventory.routes.contains(method)) {
                boolean deferred = method.result().matches(".*/(Supplier|Callable|CompletionStage|CompletableFuture|StreamingResponseBody|Flux|Mono)");
                check(method, method.display() + " return", result, deferred);
            }
            eligibility(method, result);
            for (Call call : inventory.calls(method)) {
                if (!destination(call) && !unresolved(call)) continue;
                Set<Origin> inputs = new HashSet<>();
                for (var arg : call.inputs()) collect(inputs, arg);
                collect(inputs, elements.getOrDefault(call, Set.of()));
                collect(inputs, inventory.flows.get(method).extra.getOrDefault(call.instruction(), Set.of()));
                if (formatterOutput(call)) inputs.removeIf(input -> input.kind == Kind.AUTHORISED);
                check(method, call.site(), inputs, true);
            }
            for (var node : inventory.methods.get(method).instructions) {
                if (node instanceof FieldInsnNode field && (node.getOpcode() == PUTSTATIC
                        || node.getOpcode() == PUTFIELD && !method.name().equals("<init>"))) {
                    check(method, method.display() + " stores " + field.name, values.getOrDefault(node, Set.of()), true);
                }
            }
        }
    }

    private void seed(Method method, BytecodeFlow flow) {
        flow.parameters.forEach((node, position) -> {
            mark(node, Kind.PARAMETER, method);
            int index = position - ((inventory.methods.get(method).access & ACC_STATIC) == 0 ? 1 : 0);
            if (index < 0) return;
            String type = Type.getArgumentTypes(method.desc())[index].getInternalName();
            if (state(type)) mark(node, Kind.STATE, method);
            if (type.equals(APP + "TypedActionOffer")) mark(node, Kind.OFFER, method);
            if (type.equals(APP + "AuthorisedRecord")) mark(node, Kind.AUTHORISED, method);
        });
        for (var node : inventory.methods.get(method).instructions) {
            if (node instanceof FieldInsnNode field && node.getOpcode() == GETSTATIC && field.desc.equals("L" + APP + "ActionType;")) {
                mark(node, Kind.ACTION, method);
            }
        }
        for (var call : inventory.calls(method)) {
            var node = call.instruction();
            String owner = call.target().owner();
            String name = call.target().name();
            var effect = persistence.effects.get(node);
            if (effect != null && !effect.write() || owner.equals(APP + "ReadCandidate") && name.equals("value")
                    || owner.equals(APP + "ApplicationWorkflowData") && name.startsWith("read")) mark(node, Kind.RAW, method);
            if (owner.equals(APP + "AuthorisedReads") || owner.equals(APP + "AuthorisedRecord")) mark(node, Kind.AUTHORISED, method);
            if (state(owner) && !name.equals("<init>") || owner.equals(APP + "Kernel") && name.equals("evaluate")) {
                mark(node, Kind.STATE, method);
            }
            if (call.instance() && name.matches("forEach|forEachOrdered|ifPresent|map|flatMap|filter|peek|anyMatch|allMatch|noneMatch")) {
                for (var arg : call.argument(0)) {
                    var reference = inventory.calls.get(arg);
                    if (reference != null && reference.reference()) {
                        elements.computeIfAbsent(reference, ignored -> new HashSet<>()).addAll(call.inputs().getFirst());
                    }
                }
            }
            if (owner.equals(APP + "TypedActionOffer") || name.equals("actionOffers") && owner.startsWith(APP)) mark(node, Kind.OFFER, method);
            // Constructor, collection and builder writes modify the existing receiver (including aliases).
            if (call.instance() && (name.equals("<init>") || name.matches("add|addAll|put|putAll|append|set|offer"))) {
                for (var receiver : call.inputs().getFirst()) {
                    for (int i = 1; i < call.inputs().size(); i++) flow.depend(receiver, call.inputs().get(i));
                }
            }
        }
    }

    private boolean state(String type) {
        return "PROJECTION".equals(roles.get(type)) || "FACT".equals(roles.get(type)) || type.equals(APP + "FactSet")
                || type.equals(APP + "TypedProjectedState");
    }

    private void mark(AbstractInsnNode node, Kind kind, Method method) {
        values.computeIfAbsent(node, ignored -> new HashSet<>()).add(new Origin(kind, method, node));
    }

    private static boolean boundary(Call call) {
        String owner = call.target().owner();
        return owner.equals(APP + "ActionType") && call.target().name().startsWith("bind")
                || owner.equals(APP + "AuthorisedReads") || owner.equals(APP + "AuthorisedDisclosures")
                || owner.equals(APP + "TypedEvaluationSnapshot") && call.target().name().equals("id");
    }

    private void collect(Set<Origin> output, Set<AbstractInsnNode> sources) {
        for (var source : sources) output.addAll(values.getOrDefault(source, Set.of()));
    }

    private void substitute(Set<Origin> output, Call call, Origin origin) {
        if (origin.kind != Kind.PARAMETER) output.add(origin);
        else {
            int index = inventory.flows.get(origin.method).parameters.get(origin.instruction);
            if (index < call.inputs().size()) collect(output, call.inputs().get(index));
            else collect(output, elements.getOrDefault(call, Set.of()));
        }
    }

    private void check(Method method, String sink, Set<Origin> inputs, boolean release) {
        var pending = new ArrayDeque<>(inputs);
        var seen = new HashSet<Origin>();
        while (!pending.isEmpty()) {
            Origin origin = pending.remove();
            if (!seen.add(origin)) continue;
            if (origin.kind == Kind.PARAMETER) {
                for (var edge : inventory.callers(origin.method)) {
                    Set<Origin> actual = new HashSet<>();
                    substitute(actual, edge, origin);
                    pending.addAll(actual);
                }
            } else if (origin.kind == Kind.RAW || origin.kind == Kind.STATE || release && origin.kind == Kind.AUTHORISED) {
                Call source = inventory.calls.get(origin.instruction);
                String location = source == null ? origin.method.display() : source.site();
                inventory.violations.add("SK003: " + location + " reaches " + sink + inventory.path(method)
                        + (release ? " without a fresh release fence; use AuthorisedDisclosures for each send"
                                : " without a verified read; return only AuthorisedReads results or Kernel presentation"));
            }
        }
    }

    private void eligibility(Method method, Set<Origin> result) {
        if (exclusive.containsKey(method)) return;
        boolean decision = method.desc().endsWith(")Z") || method.result().equals("java/lang/Boolean");
        boolean action = result.stream().anyMatch(o -> o.kind == Kind.ACTION);
        boolean state = result.stream().anyMatch(o -> o.kind == Kind.STATE || o.kind == Kind.RAW);
        boolean offer = result.stream().anyMatch(o -> o.kind == Kind.OFFER);
        var signature = inventory.methods.get(method).signature;
        boolean suppliesAction = method.result().equals(APP + "ActionType") || signature != null && signature.contains("L" + APP + "ActionType<");
        if (decision && (result.stream().anyMatch(o -> o.kind == Kind.STATE) || action && !offer)
                || action && (state || !offer && (suppliesAction || inventory.routes.contains(method)))) {
            inventory.violations.add("SK004: " + method.display() + inventory.path(method)
                    + " decides eligibility outside a bound applicability policy; display supplied Action Offers");
        }
    }

    /** Only the supplied formatter buffer is pre-release. Other destinations still need their own fence. */
    private boolean formatterOutput(Call call) {
        if (!call.instance() || !call.target().owner().equals("java/io/OutputStream")) return false;
        var method = call.caller();
        var params = inventory.flows.get(method).parameters;
        if (call.inputs().getFirst().stream().anyMatch(n -> !Objects.equals(params.get(n), params.size() - 1))) return false;
        if (!inventory.privateMethod(method) || inventory.callers(method).isEmpty()) return false;
        for (Call edge : inventory.callers(method)) {
            if (!edge.reference() || inventory.calls(edge.caller()).stream().noneMatch(c -> c.target().owner().equals(APP + "AuthorisedDisclosures")
                    && Set.of("send", "derive").contains(c.target().name()) && c.argument(4).contains(edge.instruction()))) return false;
        }
        return true;
    }

    private static boolean destination(Call call) {
        var name = call.target().name();
        var owner = call.target().owner();
        if (owner.equals(APP + "AuthorisedDisclosures")) return false;
        return name.matches("send|sendAsync|sendMessage|publish|publishEvent|convertAndSend|exchange|export|upload|deliver|dispatch|emit|accept|sendMail|writeTo")
                && !owner.equals(APP + "Kernel") || name.startsWith("write") && (owner.startsWith("java/")
                || owner.startsWith("jakarta/") || owner.startsWith("javax/") || owner.contains("OutputStream")
                || name.equals("write") || name.equals("writeValue"))
                || name.startsWith("print") || owner.startsWith("org/slf4j/") && name.matches("info|warn|error|debug|trace");
    }

    private boolean unresolved(Call call) {
        return !call.reference() && call.implementations().isEmpty() && inventory.methods.containsKey(call.target())
                && (inventory.methods.get(call.target()).access & ACC_ABSTRACT) != 0
                && !persistence.effects.containsKey(call.instruction());
    }
}
