package io.github.gmcnicol.taxi;

import static io.github.gmcnicol.taxi.OperationInventory.*;
import static org.objectweb.asm.Opcodes.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.apache.maven.plugin.MojoFailureException;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;

/** Match the Semantic Index to actual factories, implementations and uses, never to source or bean names. */
final class ApplicationChecks {
    private static final String ACTION = APP + "ActionType";
    private static final String DATA = APP + "ApplicationWorkflowData";
    private static final String PAYLOAD = APP + "TypedCandidatePayload";
    private static final String OFFER = APP + "TypedActionOffer";
    private static final Set<String> BOUNDARIES = Set.of(APP + "Kernel", APP + "AuthorisedReads", APP + "AuthorisedDisclosures");
    private static final String FACTORY_BEAN = SPRING + "beans/factory/FactoryBean";
    private static final Map<String, String> FACTORIES = Map.of(
            "bindProjector", PACK + "TypedEventProjector", "bindHandler", PACK + "TypedIntentHandler",
            "bindApplicability", PACK + "TypedApplicabilityPolicy", "bind", PACK + "TypedFactDerivation");
    private static final Map<String, String> IMPLEMENTATIONS = Map.of(
            "project", FACTORIES.get("bindProjector"), "handle", FACTORIES.get("bindHandler"),
            "isApplicable", FACTORIES.get("bindApplicability"), "derive", FACTORIES.get("bind"));

    record Action(String name, String projection, String candidate, List<String> events) {}
    record Role(String kind, String identity, Method implementation) {}
    private final Set<String> slots = new TreeSet<>();
    private final Set<String> generated = new TreeSet<>();
    private final Map<String, Action> actions = new HashMap<>();
    private final Map<String, String> types = new HashMap<>();
    private final Map<String, String> roles = new HashMap<>();
    private final Set<String> contracts = new TreeSet<>();
    private final Map<AbstractInsnNode, Role> bindings = new HashMap<>();
    private final Map<Method, Set<Role>> exclusive = new LinkedHashMap<>();
    private final Set<String> registered = new HashSet<>();
    private final boolean indexed;
    private OperationInventory inventory;

    ApplicationChecks(Properties index, String basePackage) {
        indexed = index.containsKey("format-version");
        for (String key : index.stringPropertyNames()) {
            String value = index.getProperty(key);
            if (key.startsWith("slot.")) slots.add(value);
            if (key.startsWith("generated-content.")) generated.add(value);
            if (key.startsWith("action.")) {
                String[] parts = value.split("\\|", -1);
                String name = parts[0];
                int dot = name.lastIndexOf('.');
                String owner = (basePackage + "." + name.substring(0, dot)).replace('.', '/');
                actions.put(owner + "." + TaxiJavaGenerator.constantName(name.substring(dot + 1)),
                        new Action(name, parts[1], parts[2], List.of(parts[3].split(","))));
            }
            if (key.startsWith("type.")) {
                String[] parts = value.split("\\|", -1);
                String owner = parts[3].replace('.', '/');
                types.put(owner, parts[0]);
                roles.put(owner, parts[1]);
                if (parts[1].equals("CAPABILITY")) contracts.add("EffectiveCapabilityContract");
            }
        }
        if (slots.stream().anyMatch(s -> s.startsWith("HANDLER|"))) contracts.add("TypedKernelBehaviourContract");
    }

    Set<String> requiredContracts() { return Set.copyOf(contracts); }

    OperationInventory inventory() { return inventory; }

    Map<AbstractInsnNode, Role> operationBindings() { return Map.copyOf(bindings); }

    Map<String, String> httpRegistrations() throws MojoFailureException {
        return RouteChecks.registrations(inventory);
    }

    Set<String> protectedRoutes() throws MojoFailureException {
        return RouteChecks.required(inventory);
    }

    void verify(Path classes) throws IOException, MojoFailureException {
        verify(classes, null);
    }

    void verify(Path classes, Path review) throws IOException, MojoFailureException {
        verify(classes, review, new Properties());
    }

    void verify(Path classes, Path review, Properties report) throws IOException, MojoFailureException {
        verify(classes, review, report, Map.of());
    }

    void verify(Path classes, Path review, Properties report, Map<Path, String> dependencies)
            throws IOException, MojoFailureException {
        inventory = new OperationInventory(classes, generated, dependencies);
        bindings.clear();
        exclusive.clear();
        registered.clear();
        for (String path : generated) {
            if (!Files.isRegularFile(classes.resolve(path))) inventory.violations.add("SK004: missing generated binding " + path);
        }
        for (var type : inventory.classes.values()) {
            if (inventory.annotations(type.visibleAnnotations).contains("L" + SPRING + "context/annotation/ImportResource;")) {
                inventory.violations.add("SK006: " + type.name.replace('/', '.') + " "
                        + inventory.dependencies.getOrDefault(type.name, "")
                        + " unresolved ImportResource registration; use inspected Java configuration");
            }
            if ((type.access & (ACC_INTERFACE | ACC_ABSTRACT)) != 0) continue;
            if (FACTORIES.values().stream().anyMatch(slot -> inventory.is(type.name, slot))) {
                inventory.violations.add("SK004: " + type.name.replace('/', '.')
                        + " implements a slot directly; register the generated descriptor binding");
            }
            if (BOUNDARIES.stream().anyMatch(api -> inventory.is(type.name, api))
                    || inventory.is(type.name, FACTORY_BEAN) && (type.signature == null || protectedProduct(type.signature))) {
                inventory.violations.add("SK006: " + type.name.replace('/', '.')
                        + " replaces a protected boundary; inject the Kernel implementation");
            }
        }
        for (Call call : inventory.calls.values()) inspect(call);
        for (String slot : slots) {
            if (!registered.contains(slot)) inventory.violations.add("SK004: missing generated binding for " + slot);
        }
        checkRegistrations();
        identifyExclusiveRoles();
        checkTransitions();
        var persistence = new Persistence(inventory);
        checkDispatch(persistence);
        if (!persistence.technicalShapes.isEmpty()) contracts.add("StorageLifecycleContract");
        new WriteChecks(inventory, persistence, exclusive).verify(classes, review, report,
                actions.values().stream().filter(action -> slots.contains("HANDLER|" + action.name())).toList());
        new ReleaseChecks(inventory, persistence, roles, exclusive).verify();
        int number = 0;
        for (var effect : persistence.effects.values()) {
            var call = effect.call();
            String key = "operation." + number++ + ".";
            report.setProperty(key + "site", call.site());
            String dependency = inventory.dependencies.get(call.caller().owner());
            if (dependency != null) report.setProperty(key + "dependency", dependency);
            report.setProperty(key + "path", call.caller().display() + inventory.path(call.caller()));
            report.setProperty(key + "effect", effect.write() ? "write" : "read");
            report.setProperty(key + "target", effect.table());
            var identities = new TreeSet<String>();
            for (var role : exclusive.getOrDefault(call.caller(), Set.of())) {
                identities.add(role.kind() + ":" + role.identity());
            }
            if (persistence.technicalShapes.containsKey(call)) identities.add(persistence.technicalShapes.get(call));
            report.setProperty(key + "roles", String.join(",", identities));
        }
        if (!inventory.violations.isEmpty()) throw new MojoFailureException(String.join("\n", inventory.violations));
    }

    private boolean protectedProduct(String signature) {
        if (signature == null) return false;
        return BOUNDARIES.stream().anyMatch(api -> signature.contains("L" + api + ";"))
                || FACTORIES.values().stream().anyMatch(slot -> signature.contains("L" + slot + "<") || signature.contains("L" + slot + ";"));
    }

    private void checkRegistrations() {
        var names = new HashMap<String, Set<Method>>();
        for (var method : inventory.methods.keySet()) {
            if (!inventory.is(method.owner(), SPRING + "beans/factory/config/BeanPostProcessor")
                    || !Set.of("postProcessBeforeInitialization", "postProcessAfterInitialization").contains(method.name())) continue;
            var flow = inventory.flows.get(method);
            if (flow == null || flow.returns.stream().anyMatch(r -> flow.operands.get(r).getFirst().stream()
                    .anyMatch(n -> !Objects.equals(flow.parameters.get(n), 1)))) {
                inventory.violations.add("SK006: " + method.display() + " can replace registered beans; return the original instance");
            }
        }
        for (Method bean : inventory.beans) {
            var declaration = inventory.methods.get(bean);
            String product = bean.result();
            boolean slot = FACTORIES.values().stream().anyMatch(api -> inventory.is(product, api));
            if (slot && inventory.calls(bean).stream().noneMatch(this::factory)) {
                inventory.violations.add("SK004: " + bean.display() + " unverified replacement; return a generated slot binding");
            }
            if (BOUNDARIES.stream().anyMatch(api -> inventory.is(product, api)) || product.equals("java/lang/Object")
                    || inventory.is(product, FACTORY_BEAN) && (declaration.signature == null
                    || protectedProduct(declaration.signature.substring(declaration.signature.indexOf(')') + 1)))) {
                inventory.violations.add("SK006: " + bean.display() + " supplies a replacement protected bean; inject the Kernel implementation");
            }
            if (indexed && Set.of(APP + "SemanticRegistry", PACK + "SemanticBindings").contains(product)) {
                var flow = inventory.flows.get(bean);
                if (flow == null || flow.returns.isEmpty() || flow.returns.stream().anyMatch(r ->
                        flow.operands.get(r).getFirst().stream().anyMatch(value -> !(value instanceof FieldInsnNode field)
                                || field.getOpcode() != GETSTATIC || !generated.contains(field.owner + ".class")
                                || !field.desc.equals("L" + product + ";")))) {
                    inventory.violations.add("SK006: " + bean.display() + " must return the generated semantic registration");
                }
            }
            Set<String> aliases = new TreeSet<>();
            if (declaration.visibleAnnotations != null) for (var annotation : declaration.visibleAnnotations) {
                if (!annotation.desc.equals(BEAN) || annotation.values == null) continue;
                for (int i = 0; i < annotation.values.size(); i += 2) {
                    var key = annotation.values.get(i);
                    var value = annotation.values.get(i + 1);
                    if (Set.of("name", "value").contains(key) && value instanceof List<?> list) list.forEach(a -> aliases.add(a.toString()));
                    if (Set.of("initMethod", "destroyMethod").contains(key) && value instanceof String hook && !hook.isBlank()) {
                        inventory.violations.add("SK006: " + bean.display() + " unresolved " + key
                                + " callback; use an inspected lifecycle method");
                    }
                    if (slot && Set.of("autowireCandidate", "defaultCandidate").contains(key) && Boolean.FALSE.equals(value)) {
                        inventory.violations.add("SK006: " + bean.display() + " excludes its slot from injection; register an active binding");
                    }
                }
            }
            if (aliases.isEmpty()) aliases.add(bean.name());
            for (String alias : aliases) names.computeIfAbsent(alias, ignored -> new LinkedHashSet<>()).add(bean);
        }
        for (var group : names.values()) {
            if (group.size() > 1 && group.stream().anyMatch(bean -> FACTORIES.containsValue(bean.result()))) {
                inventory.violations.add("SK006: " + group.stream().map(Method::display).sorted().toList()
                        + " share a slot registration; use distinct unconditional bean identities");
            }
        }
    }

    private void checkDispatch(Persistence persistence) {
        var pending = new ArrayDeque<>(exclusive.keySet());
        pending.addAll(inventory.jobs);
        pending.addAll(inventory.beans);
        pending.addAll(inventory.validatorCallbacks);
        for (var call : inventory.calls.values()) {
            if (inventory.dependencies.containsKey(call.caller().owner())
                    || inventory.dependencies.containsKey(call.target().owner())) pending.add(call.caller());
        }
        pending.addAll(inventory.routes);
        var seen = new HashSet<Method>();
        while (!pending.isEmpty()) {
            Method method = pending.remove();
            if (!seen.add(method)) continue;
            for (var call : inventory.calls(method)) {
                pending.addAll(call.implementations());
                boolean classified = persistence.effects.containsKey(call.instruction())
                        && !inventory.dependencies.containsKey(call.target().owner());
                String owner = call.target().owner();
                boolean indirect = inventory.is(owner, SPRING + "beans/factory/ObjectProvider")
                        || inventory.is(owner, "java/lang/Runnable") && call.target().name().equals("run")
                        || inventory.is(owner, "java/util/concurrent/Callable") && call.target().name().equals("call")
                        || inventory.ancestors(owner).stream().anyMatch(api -> api.startsWith("java/util/function/"));
                var dependency = inventory.dependencies.get(owner);
                if (!classified && inventory.unresolved(call) || opaqueCallback(call)
                        || indirect && call.instance() && call.implementations().isEmpty()
                        && call.inputs().getFirst().stream().anyMatch(n -> !(n instanceof InvokeDynamicInsnNode))) {
                    inventory.violations.add("SK006: " + call.site() + inventory.path(method)
                            + (dependency == null ? "" : " [" + dependency + "]")
                            + " unresolved protected dispatch; bind an inspected implementation");
                }
            }
        }
    }

    // A library can execute a callback without an invokeinterface instruction in the caller.
    private boolean opaqueCallback(Call call) {
        if (call.reference() || !call.implementations().isEmpty()) return false;
        var arguments = Type.getArgumentTypes(call.target().desc());
        for (int i = 0; i < arguments.length; i++) {
            String type = arguments[i].getInternalName();
            if (!type.startsWith("java/util/function/") && !type.equals("java/lang/Runnable")
                    && !type.equals("java/util/concurrent/Callable")
                    && !type.equals(SPRING + "transaction/support/TransactionCallback")
                    && !type.matches(SPRING + "jdbc/core/(RowMapper|ResultSetExtractor|RowCallbackHandler|PreparedStatementSetter)")) continue;
            for (var value : call.argument(i)) {
                if (value instanceof InvokeDynamicInsnNode && inventory.calls.containsKey(value)) continue;
                if (value instanceof TypeInsnNode allocation && value.getOpcode() == NEW
                        && inventory.classes.containsKey(allocation.desc)) continue;
                return true;
            }
        }
        return false;
    }

    private boolean factory(Call call) {
        var target = call.target();
        return target.owner().equals(ACTION) && target.name().startsWith("bind")
                || target.owner().equals(PACK + "FactDerivationSlot") && target.name().equals("bind");
    }

    private void inspect(Call call) {
        String owner = call.target().owner();
        String name = call.target().name();
        if (factory(call)) {
            bind(call);
            return;
        }
        if (inventory.is(owner, APP + "Kernel")) {
            if (name.equals("execute")) contracts.add("ExactIntentExecutionContract");
            if (name.equals("accept") || name.equals("execute")) {
                contracts.add("TypedKernelBehaviourContract");
                int input = name.equals("execute") ? 4 : Type.getArgumentTypes(call.target().desc()).length - 1;
                if (call.reference() || !payload(call.caller(), call.argument(input), new HashSet<>())) {
                    inventory.violations.add("SK001: " + call.site() + inventory.path(call.caller())
                            + " requires a traceable Candidate Payload; use the generated Action or registry decoder");
                }
            }
        }
        if (inventory.is(owner, APP + "AuthorisedReads")) contracts.add("AuthorisationContract");
        if (inventory.is(owner, APP + "AuthorisedDisclosures")) contracts.add("AuthorisedDisclosureContract");
        if (IMPLEMENTATIONS.containsKey(name) && inventory.is(owner, IMPLEMENTATIONS.get(name))
                || inventory.is(owner, DATA) && workflowWrite(call.target())) {
            String rule = name.equals("isApplicable") || name.equals("derive") ? "SK004" : "SK001";
            inventory.violations.add(rule + ": " + call.site() + inventory.path(call.caller())
                    + " directly; use Kernel evaluation and execution");
        }
        if (owner.equals(APP + "SemanticRegistry") && name.equals("generated")
                || owner.equals(OFFER) && name.equals("<init>") || owner.equals(ACTION) && name.equals("<init>")
                || owner.equals(APP + "TypedEvaluationSnapshot") && name.equals("applicableActions")) {
            inventory.violations.add("SK004: " + call.site() + " independently supplies eligibility; display authorised Action Offers");
        }
        if (owner.equals(ACTION) && name.equals("candidate") || owner.equals(PAYLOAD) && name.equals("<init>")) {
            var action = action(!call.instance() ? Set.of() : call.inputs().get(owner.equals(ACTION) ? 0 : 1));
            boolean valid = action != null && slots.contains("HANDLER|" + action.name())
                    && slots.contains("APPLICABILITY|" + action.name());
            if (valid) {
                for (var node : call.argument(owner.equals(ACTION) ? 0 : 1)) {
                    if (!action.candidate().equals(semanticType(call.caller(), node))) valid = false;
                }
            }
            if (!valid) inventory.violations.add("SK004: " + call.site() + " requires a current generated Action and matching Candidate");
        }
    }

    private boolean payload(Method method, Set<AbstractInsnNode> values, Set<AbstractInsnNode> visiting) {
        if (values.isEmpty()) return false;
        for (var value : values) {
            if (!visiting.add(value)) return false;
            var producer = inventory.calls.get(value);
            var parameter = inventory.flows.get(method).parameters.get(value);
            if (parameter != null) {
                if (inventory.entry(method) || inventory.callers(method).isEmpty()) return false;
                for (Call edge : inventory.callers(method)) {
                    if (parameter >= edge.inputs().size() || !payload(edge.caller(), edge.inputs().get(parameter), visiting)) return false;
                }
            } else if (producer != null && !producer.implementations().isEmpty()) {
                for (var implementation : producer.implementations()) {
                    var flow = inventory.flows.get(implementation);
                    if (flow == null || flow.returns.isEmpty()) return false;
                    for (var result : flow.returns) if (!payload(implementation, flow.operands.get(result).getFirst(), visiting)) return false;
                }
            } else if (!(value instanceof TypeInsnNode created && created.desc.equals(PAYLOAD))
                    && !(producer != null && (producer.target().owner().equals(ACTION) && producer.target().name().equals("candidate")
                    || producer.target().owner().equals(APP + "SemanticRegistry")
                    && Set.of("decodeForm", "decodeJson").contains(producer.target().name())))) return false;
            visiting.remove(value);
        }
        return true;
    }

    private String semanticType(Method method, AbstractInsnNode value) {
        if (value instanceof TypeInsnNode created) return types.get(created.desc);
        if (value instanceof FieldInsnNode field) return types.get(Type.getType(field.desc).getInternalName());
        var producer = inventory.calls.get(value);
        if (producer != null) return types.get(producer.target().result());
        Integer index = inventory.flows.get(method).parameters.get(value);
        if (index == null) return null;
        if ((inventory.methods.get(method).access & ACC_STATIC) == 0) index--;
        return index < 0 ? null : types.get(Type.getArgumentTypes(method.desc())[index].getInternalName());
    }

    private Action action(Set<AbstractInsnNode> values) {
        if (values.size() != 1 || !(values.iterator().next() instanceof FieldInsnNode field)
                || field.getOpcode() != GETSTATIC || !field.desc.equals("L" + ACTION + ";")
                || !generated.contains(field.owner + ".class")) return null;
        return actions.get(field.owner + "." + field.name);
    }

    String descriptor(Set<AbstractInsnNode> values, String fieldName, String role) {
        if (values.size() != 1 || !(values.iterator().next() instanceof FieldInsnNode field)
                || field.getOpcode() != GETSTATIC || !field.name.equals(fieldName) || !role.equals(roles.get(field.owner))
                || !generated.contains(field.owner + ".class")) return null;
        return types.get(field.owner);
    }

    private void bind(Call call) {
        var factory = call.caller();
        var flow = inventory.flows.get(factory);
        String name = call.target().name();
        String kind = name.equals("bind") ? "DERIVATION" : name.substring(4).toUpperCase(Locale.ROOT);
        boolean projector = kind.equals("PROJECTOR");
        if (!call.instance() || !factory.result().equals(FACTORIES.get(name)) || flow.returns.isEmpty()
                || flow.returns.stream().anyMatch(r -> !flow.operands.get(r).getFirst().equals(Set.of(call.instruction())))
                || (indexed || !inventory.beans.isEmpty()) && !inventory.beans.contains(factory)) {
            inventory.violations.add("SK004: " + call.site() + " must be returned directly by its registered factory");
            return;
        }
        if (indexed && inventory.annotations(inventory.classes.get(factory.owner()).visibleAnnotations).stream()
                .noneMatch(a -> a.endsWith("/Configuration;") || a.endsWith("/Component;") || a.endsWith("/SpringBootApplication;"))) {
            inventory.violations.add("SK006: " + call.site() + " has no observed Spring configuration; register its factory");
        }
        if (inventory.conditional(factory)) {
            inventory.violations.add("SK006: " + call.site() + " conditional slot not guaranteed; register one unconditional implementation");
        }
        var receiver = call.inputs().getFirst();
        Action action = action(receiver);
        String identity = switch (kind) {
            case "PROJECTOR" -> descriptor(call.argument(0), "TYPE", "EVENT");
            case "DERIVATION" -> descriptor(receiver, "DERIVATION", "FACT");
            default -> action == null ? null : action.name();
        };
        if (projector && (action == null || identity == null || !action.events().contains(identity)
                || indexed && (!slots.contains("HANDLER|" + action.name()) || !slots.contains("APPLICABILITY|" + action.name())))) {
            inventory.violations.add("SK004: " + call.site() + " projector does not match generated Action and Event");
            return;
        }
        var callback = call.argument(projector ? 1 : 0);
        Call reference = callback.size() == 1 ? inventory.calls.get(callback.iterator().next()) : null;
        if (reference == null || !reference.reference() || reference.implementations().size() != 1
                || !inventory.privateMethod(reference.implementations().getFirst())) {
            inventory.violations.add("SK006: " + call.site() + " unresolved or externally callable slot; bind a private callback");
            return;
        }
        if (flow.operands.entrySet().stream().anyMatch(use -> use.getKey() != call.instruction()
                && use.getKey().getOpcode() != ASTORE && use.getValue().stream().anyMatch(v -> v.contains(reference.instruction())))) {
            inventory.violations.add("SK001: " + call.site() + " callback escapes its binding; keep it exclusive to Kernel execution");
        }
        Method implementation = reference.implementations().getFirst();
        if (identity == null || !slots.contains(kind + "|" + identity) || !registered.add(kind + "|" + identity)) {
            inventory.violations.add("SK004: unknown or duplicate " + kind + " binding for " + identity + " in " + call.site());
            return;
        }
        if (action != null) {
            for (var type : Type.getArgumentTypes(implementation.desc())) {
                String owner = type.getInternalName();
                if ("PROJECTION".equals(roles.get(owner)) && !action.projection().equals(types.get(owner))
                        || "CANDIDATE".equals(roles.get(owner)) && !action.candidate().equals(types.get(owner))) {
                    inventory.violations.add("SK004: " + implementation.display() + " does not match " + action.name()
                            + "; bind the generated Projection and Candidate types");
                }
            }
        }
        bindings.put(reference.instruction(), new Role(kind, identity, implementation));
    }

    private void checkTransitions() {
        for (Role role : bindings.values()) {
            if (role.kind().equals("HANDLER") && !emits(role.implementation(), role, new HashSet<>())) {
                inventory.violations.add("SK004: " + role.implementation().display() + " has an unverified result for "
                        + role.identity() + "; return a non-empty list of the bound transitions on every successful path");
            }
        }
        for (var call : inventory.calls.values()) {
            if (!call.target().owner().equals(APP + "TypedStateTransition") || !call.target().name().equals("<init>")) continue;
            var owners = exclusive.getOrDefault(call.caller(), Set.of());
            if (owners.isEmpty()) inventory.violations.add("SK001: " + call.site() + " outside a bound handler; use Kernel execution");
            for (var role : owners) {
                var action = actions.values().stream().filter(a -> a.name().equals(role.identity())).findFirst();
                if (!role.kind().equals("HANDLER") || action.isEmpty() || call.reference()
                        || call.argument(0).stream().anyMatch(n -> {
                            String event = semanticType(call.caller(), n);
                            return event == null || !action.get().events().contains(event);
                        }) || call.argument(1).stream().anyMatch(n -> !action.get().projection().equals(semanticType(call.caller(), n)))) {
                    inventory.violations.add("SK004: " + call.site() + " wrong transition for " + role.identity()
                            + "; emit its generated Event and resulting Projection");
                }
            }
        }
    }

    // A constructor elsewhere in the handler is not proof of the value actually returned.
    private boolean emits(Method method, Role role, Set<AbstractInsnNode> visiting) {
        var flow = inventory.flows.get(method);
        return flow != null && !flow.returns.isEmpty() && exclusive.getOrDefault(method, Set.of()).contains(role)
                && flow.returns.stream().allMatch(result -> flow.operands.get(result).getFirst().stream()
                        .allMatch(value -> transitionValue(value, role, visiting)));
    }

    private boolean transitionValue(AbstractInsnNode value, Role role, Set<AbstractInsnNode> visiting) {
        if (value instanceof TypeInsnNode type) return type.getOpcode() == NEW && type.desc.equals(APP + "TypedStateTransition");
        var producer = inventory.calls.get(value);
        if (producer == null || producer.reference() || !visiting.add(value)) return false;
        var target = producer.target();
        boolean valid;
        if (target.owner().equals("java/util/List") && Set.of("of", "copyOf").contains(target.name())
                || target.owner().equals("java/util/Collections") && target.name().equals("singletonList")) {
            valid = !producer.inputs().isEmpty() && producer.inputs().stream().flatMap(Set::stream)
                    .allMatch(item -> transitionValue(item, role, visiting));
        } else {
            valid = !producer.implementations().isEmpty() && producer.implementations().stream().allMatch(m -> emits(m, role, visiting));
        }
        visiting.remove(value);
        return valid;
    }

    private static boolean workflowWrite(Method method) {
        return method.name().equals("saveCandidate") && method.desc().equals("(Ljava/lang/String;Ljava/util/UUID;L" + APP
                + "Subject;L" + PAYLOAD + ";)V") || method.name().equals("discardCandidate")
                && method.desc().equals("(Ljava/lang/String;Ljava/util/UUID;)V");
    }

    private static boolean workflowRead(Method method) {
        return method.name().equals("readState") && method.desc().equals("(Ljava/lang/String;L" + APP
                + "TypedSubject;L" + APP + "ProjectionType;)Ljava/util/Optional;")
                || method.name().equals("readCandidate") && method.desc().equals("(Ljava/lang/String;Ljava/util/UUID;L"
                        + ACTION + ";)Ljava/lang/Object;");
    }

    private boolean synchronous(Call edge) {
        if (!edge.reference()) return true;
        var flow = inventory.flows.get(edge.caller());
        for (var use : flow.operands.entrySet()) {
            if (use.getKey().getOpcode() == ASTORE
                    || use.getValue().stream().noneMatch(values -> values.contains(edge.instruction()))) continue;
            var call = inventory.calls.get(use.getKey());
            if (call == null || !call.instance()) return false;
            var target = call.target();
            if (!(target.owner().equals(SPRING + "jdbc/core/JdbcTemplate")
                    && target.name().matches("query|queryForObject|queryForList|queryForMap")
                    || target.owner().equals(SPRING + "transaction/support/TransactionTemplate")
                    && target.name().matches("execute|executeWithoutResult"))) return false;
        }
        return true;
    }

    // A cross-module helper cannot be private. Require a fixed static call, never a callback or registration.
    private boolean externalHelper(Method method) {
        var declaration = inventory.methods.get(method);
        return inventory.dependencies.containsKey(method.owner()) && (declaration.access & ACC_STATIC) != 0
                && declaration.visibleAnnotations == null && !method.name().equals("main")
                && inventory.callers(method).stream().allMatch(edge -> edge.instruction().getOpcode() == INVOKESTATIC);
    }

    /** Propagate a role only if *all* incoming edges are accounted for. A second ordinary caller breaks exclusivity. */
    private void identifyExclusiveRoles() {
        for (Method method : inventory.methods.keySet()) {
            if (!inventory.is(method.owner(), DATA) || inventory.entry(method)
                    || !workflowWrite(method) && !workflowRead(method)) continue;
            if (inventory.conditional(method)) {
                inventory.violations.add("SK006: " + method.display() + " conditional workflow registration; use one unconditional adapter");
                continue;
            }
            if (indexed && inventory.annotations(inventory.classes.get(method.owner()).visibleAnnotations).stream()
                    .noneMatch(a -> a.endsWith("/Component;") || a.endsWith("/Repository;") || a.endsWith("/Service;"))
                    && inventory.beans.stream().flatMap(bean -> inventory.calls(bean).stream()).noneMatch(c ->
                            c.target().owner().equals(method.owner()) && c.target().name().equals("<init>"))) continue;
            exclusive.put(method, Set.of(new Role(method.name(), method.owner(), method)));
        }
        boolean changed;
        do {
            changed = false;
            for (Method method : inventory.methods.keySet()) {
                if (!inventory.privateMethod(method) && !externalHelper(method) || exclusive.containsKey(method) || inventory.entry(method)
                        || inventory.callers(method).isEmpty()) continue;
                Set<Role> incoming = new LinkedHashSet<>();
                for (Call edge : inventory.callers(method)) {
                    Role bound = bindings.get(edge.instruction());
                    if (bound != null) incoming.add(bound);
                    else if (exclusive.containsKey(edge.caller()) && synchronous(edge)) incoming.addAll(exclusive.get(edge.caller()));
                    else { incoming.clear(); break; }
                }
                if (!incoming.isEmpty()) {
                    exclusive.put(method, incoming);
                    changed = true;
                }
            }
        } while (changed);
        for (Role role : bindings.values()) {
            if (!exclusive.containsKey(role.implementation())) inventory.violations.add("SK001: " + role.implementation().display()
                    + " has another caller outside " + role.kind() + " " + role.identity() + "; use Kernel execution");
        }
    }
}
