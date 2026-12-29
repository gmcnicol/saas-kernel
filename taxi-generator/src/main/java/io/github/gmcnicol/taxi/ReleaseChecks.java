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
    private enum Kind { PARAMETER, RAW, AUTHORISED, FORMAT_INPUT, STATE, ACTION, OFFER }
    private record Origin(Kind kind, Method method, AbstractInsnNode instruction) {}
    private final OperationInventory inventory;
    private final Persistence persistence;
    private final Map<String, String> roles;
    private final Map<Method, Set<Role>> exclusive;
    private final Map<AbstractInsnNode, Set<Origin>> values = new HashMap<>();
    private final Map<Method, Set<Origin>> results = new HashMap<>();
    private final Map<Method, Map<Integer, Set<Origin>>> mutations = new HashMap<>();
    private final Map<String, Set<Origin>> fields = new HashMap<>();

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
                    if (node instanceof FieldInsnNode field && (node.getOpcode() == GETFIELD || node.getOpcode() == GETSTATIC)) {
                        output.addAll(fields.getOrDefault(field.owner + "." + field.name, Set.of()));
                    }
                    var call = inventory.calls.get(node);
                    changed |= trackStores(method, flow, node, call);
                    if (call != null && !call.implementations().isEmpty()) {
                        for (Method impl : call.implementations()) {
                            for (Origin origin : results.getOrDefault(impl, Set.of())) substitute(output, call, origin);
                            for (var mutation : List.copyOf(mutations.getOrDefault(impl, Map.of()).entrySet())) {
                                var actual = new HashSet<Origin>();
                                for (var origin : mutation.getValue()) substitute(actual, call, origin);
                                changed |= store(method, argument(call, mutation.getKey()), actual);
                            }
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
                if (!destination(call) && (!inventory.unresolved(call) || persistence.effects.containsKey(call.instruction()))) continue;
                if (sourceConsumer(call)) continue;
                Set<Origin> inputs = new HashSet<>();
                for (var arg : call.inputs()) collect(inputs, arg);
                collect(inputs, inventory.elements.getOrDefault(call, Set.of()));
                collect(inputs, inventory.flows.get(method).extra.getOrDefault(call.instruction(), Set.of()));
                if (formatterOutput(call)) inputs.removeIf(input -> input.kind == Kind.FORMAT_INPUT);
                check(method, call.site(), inputs, true);
            }
        }
    }

    // A store is not itself a release. Attach the value to its receiver, and summarise changes to
    // formal arguments so a void helper can populate an object owned by its caller.
    private boolean trackStores(Method method, BytecodeFlow flow, AbstractInsnNode node, Call call) {
        var inputs = flow.operands.get(node);
        boolean field = node.getOpcode() == PUTFIELD || node.getOpcode() == PUTSTATIC;
        if (!field && !BytecodeFlow.arrayStore(node) && (call == null || !mutator(call))) return false;
        var written = new HashSet<Origin>();
        if (field || BytecodeFlow.arrayStore(node)) collect(written, inputs.getLast());
        else {
            for (int i = 1; i < inputs.size(); i++) collect(written, inputs.get(i));
            collect(written, inventory.elements.getOrDefault(call, Set.of()));
        }
        collect(written, flow.extra.getOrDefault(node, Set.of()));
        boolean changed = field && remember(method, (FieldInsnNode) node, written);
        if (node.getOpcode() != PUTSTATIC && !inputs.isEmpty()) changed |= store(method, inputs.getFirst(), written);
        return changed;
    }

    private static boolean localBuffer(Call call) {
        return buffer(call.target().owner()) || call.instance() && call.inputs().getFirst().stream()
                .allMatch(n -> n instanceof TypeInsnNode type && type.getOpcode() == NEW && buffer(type.desc));
    }

    private static boolean mutator(Call call) {
        var owner = call.target().owner();
        var name = call.target().name();
        if (call.inputs().isEmpty() || !call.instance() && !call.reference() && !owner.equals("java/util/Collections")) return false;
        return name.equals("<init>") || owner.startsWith("java/util/") && name.matches("add|addAll|addFirst|addLast|push|put|putAll|"
                + "putIfAbsent|set|offer|merge|compute.*|replace.*|accumulateAndGet|getAndSet|fill|copy")
                || owner.startsWith("java/lang/String") && name.matches("append|insert|replace")
                || localBuffer(call) && name.matches("write.*|append|print.*");
    }

    private boolean store(Method method, Set<AbstractInsnNode> receivers, Set<Origin> written) {
        if (written.isEmpty()) return false;
        boolean changed = false;
        var flow = inventory.flows.get(method);
        var pending = new ArrayDeque<>(receivers);
        var seen = new HashSet<AbstractInsnNode>();
        while (!pending.isEmpty()) {
            var receiver = pending.remove();
            if (!seen.add(receiver)) continue;
            var position = flow.parameters.get(receiver);
            if (position != null) {
                changed |= mutations.computeIfAbsent(method, ignored -> new HashMap<>())
                        .computeIfAbsent(position, ignored -> new HashSet<>()).addAll(written);
                // Writing this.cache does not make every other field of the service a raw value.
                if (position == 0 && (inventory.methods.get(method).access & ACC_STATIC) == 0) continue;
            }
            if (receiver instanceof FieldInsnNode field) {
                changed |= remember(method, field, written);
                if (field.getOpcode() == GETFIELD) pending.addAll(flow.operands.get(field).getFirst());
            }
            changed |= values.computeIfAbsent(receiver, ignored -> new HashSet<>()).addAll(written);
        }
        return changed;
    }

    private boolean remember(Method method, FieldInsnNode field, Set<Origin> written) {
        // Constructors are tracked at each allocation, not by mixing all instances of the DTO.
        var flow = inventory.flows.get(method);
        if (field.getOpcode() == GETFIELD || field.getOpcode() == PUTFIELD) {
            if ((inventory.methods.get(method).access & ACC_STATIC) != 0 || flow.operands.get(field).getFirst().stream()
                    .noneMatch(n -> Objects.equals(flow.parameters.get(n), 0))) return false;
            var callers = inventory.callers(method);
            if (!callers.isEmpty() && (method.name().equals("<init>") || callers.stream().allMatch(c -> c.instance()
                    && c.inputs().getFirst().stream().allMatch(n -> n.getOpcode() == NEW)))) return false;
        }
        return fields.computeIfAbsent(field.owner + "." + field.name, ignored -> new HashSet<>()).addAll(written);
    }

    private void seed(Method method, BytecodeFlow flow) {
        flow.parameters.forEach((node, position) -> {
            mark(node, Kind.PARAMETER, method);
            int index = position - ((inventory.methods.get(method).access & ACC_STATIC) == 0 ? 1 : 0);
            if (index < 0) return;
            String type = Type.getArgumentTypes(method.desc())[index].getInternalName();
            if (state(type)) mark(node, Kind.STATE, method);
            if (type.equals(APP + "ReadCandidate")) mark(node, Kind.RAW, method);
            if (type.equals(APP + "TypedActionOffer")) mark(node, Kind.OFFER, method);
            if (type.equals(APP + "AuthorisedRecord") && inventory.callers(method).isEmpty()) mark(node, Kind.AUTHORISED, method);
            if (position == flow.parameters.size() - 2 && formatter(method)) mark(node, Kind.FORMAT_INPUT, method);
        });
        for (var node : inventory.methods.get(method).instructions) {
            if (!(node instanceof FieldInsnNode field) || node.getOpcode() != GETSTATIC && node.getOpcode() != GETFIELD) continue;
            if (field.desc.equals("L" + APP + "ActionType;")) mark(node, Kind.ACTION, method);
            if (field.desc.equals("L" + APP + "AuthorisedRecord;")) mark(node, Kind.AUTHORISED, method);
        }
        for (var call : inventory.calls(method)) {
            var node = call.instruction();
            String owner = call.target().owner();
            String name = call.target().name();
            var effect = persistence.effects.get(node);
            if (effect != null && !effect.write() || owner.equals(APP + "ReadCandidate") && name.equals("value")
                    || inventory.is(owner, APP + "ApplicationWorkflowData") && name.startsWith("read")) mark(node, Kind.RAW, method);
            if (inventory.is(owner, APP + "AuthorisedReads")) mark(node, Kind.AUTHORISED, method);
            if (state(owner) && !name.equals("<init>") || inventory.is(owner, APP + "Kernel") && name.equals("evaluate")) {
                mark(node, Kind.STATE, method);
            }
            if (owner.equals(APP + "TypedActionOffer") || name.equals("actionOffers") && owner.startsWith(APP)) mark(node, Kind.OFFER, method);
        }
    }

    private boolean state(String type) {
        return "PROJECTION".equals(roles.get(type)) || "FACT".equals(roles.get(type)) || type.equals(APP + "FactSet")
                || type.equals(APP + "TypedProjectedState");
    }

    private void mark(AbstractInsnNode node, Kind kind, Method method) {
        values.computeIfAbsent(node, ignored -> new HashSet<>()).add(new Origin(kind, method, node));
    }

    private boolean boundary(Call call) {
        String owner = call.target().owner();
        return owner.equals(APP + "ActionType") && call.target().name().startsWith("bind")
                || inventory.is(owner, APP + "AuthorisedReads") || inventory.is(owner, APP + "AuthorisedDisclosures")
                || owner.equals(APP + "TypedEvaluationSnapshot") && call.target().name().equals("id");
    }

    private void collect(Set<Origin> output, Set<AbstractInsnNode> sources) {
        for (var source : sources) output.addAll(values.getOrDefault(source, Set.of()));
    }

    private Set<AbstractInsnNode> argument(Call call, int index) {
        return index < call.inputs().size() ? call.inputs().get(index) : inventory.elements.getOrDefault(call, Set.of());
    }

    private void substitute(Set<Origin> output, Call call, Origin origin) {
        if (origin.kind != Kind.PARAMETER || !call.implementations().contains(origin.method)) output.add(origin);
        else collect(output, argument(call, inventory.flows.get(origin.method).parameters.get(origin.instruction)));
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
            } else if (origin.kind == Kind.RAW || origin.kind == Kind.STATE || origin.kind == Kind.FORMAT_INPUT
                    || release && origin.kind == Kind.AUTHORISED) {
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
        return formatter(method);
    }

    private boolean formatter(Method method) {
        if (!inventory.privateMethod(method) || inventory.callers(method).isEmpty()) return false;
        for (Call edge : inventory.callers(method)) {
            if (!edge.reference() || inventory.calls(edge.caller()).stream().noneMatch(c -> c.target().owner().equals(APP + "AuthorisedDisclosures")
                    && Set.of("send", "derive").contains(c.target().name()) && c.argument(4).contains(edge.instruction()))) return false;
        }
        return true;
    }

    private boolean sourceConsumer(Call call) {
        var method = call.caller();
        if (!call.instance() || !method.name().equals("select") || !inventory.callers(method).isEmpty()
                || !method.desc().endsWith("Ljava/util/function/Consumer;)V") || !call.target().owner().equals("java/util/function/Consumer")
                || !call.target().name().equals("accept") || !(inventory.is(method.owner(), APP + "ReadSource")
                || inventory.is(method.owner(), APP + "AuthorisedIndex"))) return false;
        var params = inventory.flows.get(method).parameters;
        return call.inputs().getFirst().stream().allMatch(n -> Objects.equals(params.get(n), params.size() - 1));
    }

    private static boolean buffer(String owner) {
        return owner.equals("java/io/ByteArrayOutputStream") || owner.equals("java/io/StringWriter") || owner.equals("java/io/CharArrayWriter");
    }

    private boolean destination(Call call) {
        var name = call.target().name();
        var owner = call.target().owner();
        if (inventory.is(owner, APP + "AuthorisedDisclosures") || localBuffer(call) && !name.equals("writeTo")) return false;
        if ((name.startsWith("print") || name.startsWith("write")) && call.target().result().equals("java/lang/String")
                && !call.implementations().isEmpty() && !inventory.unresolved(call)) {
            // Pure application renderers can be named print/write too. Inspect their actual calls and returned value.
            return false;
        }
        if (owner.matches("java/io/(PrintWriter|PrintStream|Writer)") && name.matches("format|append")
                || owner.matches("(javax|jakarta)/servlet/.*Response.*") && name.matches("setHeader|addHeader|sendError|sendRedirect|addCookie|setStatus")
                || owner.startsWith(SPRING + "ui/") && name.matches("addAttribute|addAllAttributes|mergeAttributes")
                || owner.startsWith(SPRING + "web/context/request/async/") && name.matches("setResult|setErrorResult")) return true;
        return name.matches("send|sendAsync|sendMessage|publish|publishEvent|convertAndSend|exchange|export|upload|deliver|dispatch|emit|accept|sendMail|writeTo")
                && !owner.equals(APP + "Kernel") || name.startsWith("write") && (owner.startsWith("java/")
                || owner.startsWith("jakarta/") || owner.startsWith("javax/") || owner.contains("OutputStream")
                || name.equals("write") || name.equals("writeValue"))
                || name.startsWith("print") || owner.startsWith("org/slf4j/") && name.matches("info|warn|error|debug|trace");
    }

}
