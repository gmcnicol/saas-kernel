package io.github.gmcnicol.taxi;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import org.apache.maven.plugin.MojoFailureException;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/** Inspect compiled operations, including lambda bodies, without loading Application classes into Maven. */
final class ApplicationChecks {
    private static final String KERNEL = "io/github/gmcnicol/kernel/";
    private static final String ACTION = KERNEL + "application/ActionType";
    private static final String DATA = KERNEL + "application/ApplicationWorkflowData";
    private static final String PROJECTOR = KERNEL + "semanticpack/TypedEventProjector";
    private final Set<String> slots = new TreeSet<>();
    private final Set<String> generated = new HashSet<>();
    private final Map<String, String> actions = new HashMap<>();
    private final Map<String, List<String>> events = new HashMap<>();
    private final Map<String, String> types = new HashMap<>();
    private final Set<String> contracts = new TreeSet<>();
    private final Set<String> repositories = new HashSet<>();
    private final Set<String> workflowAdapters = new HashSet<>();
    private final Set<String> writers = new HashSet<>();
    private final Set<String> privateMethods = new HashSet<>();
    private final Map<String, Set<String>> callers = new HashMap<>();
    private final Map<String, String> writes = new HashMap<>();
    private final Map<String, String> reads = new HashMap<>();
    private final Set<String> endpoints = new HashSet<>();
    private final Set<String> violations = new TreeSet<>();

    ApplicationChecks(Properties index, String basePackage) {
        for (String key : index.stringPropertyNames()) {
            String value = index.getProperty(key);
            if (key.startsWith("slot.")) slots.add(value);
            if (key.startsWith("generated-content.")) generated.add(value);
            if (key.startsWith("action.")) {
                contracts.add("TypedKernelBehaviourContract");
                String[] parts = value.split("\\|", -1);
                String action = parts[0];
                int dot = action.lastIndexOf('.');
                String owner = (basePackage + "." + action.substring(0, dot)).replace('.', '/');
                actions.put(owner + "." + TaxiJavaGenerator.constantName(action.substring(dot + 1)), action);
                events.put(action, List.of(parts[3].split(",")));
            }
            if (key.startsWith("type.")) {
                String[] parts = value.split("\\|", -1);
                types.put(parts[3].replace('.', '/'), parts[0]);
                if (parts[1].equals("CAPABILITY")) contracts.add("EffectiveCapabilityContract");
            }
        }
    }

    Set<String> requiredContracts() { return Set.copyOf(contracts); }

    void verify(Path classes) throws IOException, MojoFailureException {
        for (String path : generated) {
            if (!Files.isRegularFile(classes.resolve(path))) violations.add("SK004: missing generated binding " + path);
        }
        var application = new ArrayList<ClassNode>();
        try (var paths = Files.walk(classes)) {
            for (Path file : paths.filter(p -> p.toString().endsWith(".class")).toList()) {
                var type = new ClassNode();
                new ClassReader(Files.readAllBytes(file)).accept(type, ClassReader.SKIP_FRAMES);
                if (generated.contains(type.name + ".class")) continue;
                application.add(type);
                if (type.interfaces.contains(DATA)) workflowAdapters.add(type.name);
                if (type.interfaces.stream().anyMatch(i -> i.startsWith("org/springframework/data/"))) {
                    repositories.add(type.name);
                }
            }
        }
        for (var type : application) for (var method : type.methods) inspect(type, method);
        for (String slot : slots) violations.add("SK004: missing generated binding for " + slot);

        // A private helper shared with an ordinary service is not exclusively a projector helper.
        boolean changed;
        do {
            changed = false;
            for (var entry : callers.entrySet()) {
                if (privateMethods.contains(entry.getKey()) && writers.containsAll(entry.getValue())) {
                    changed |= writers.add(entry.getKey());
                }
            }
        } while (changed);
        writes.forEach((method, site) -> {
            if (!writers.contains(method)) violations.add("SK002: " + site
                    + " writes outside a bound Event projector or workflow-data callback; use Kernel execution");
        });
        reads.forEach((method, site) -> {
            if (reachesEndpoint(method)) violations.add("SK003: " + site
                    + " is reachable from an endpoint without a verified read boundary; use Kernel authorised reads");
        });
        if (!violations.isEmpty()) throw new MojoFailureException(String.join("\n", violations));
    }

    private boolean reachesEndpoint(String method) {
        var pending = new ArrayDeque<>(List.of(method));
        var seen = new HashSet<String>();
        while (!pending.isEmpty()) {
            var next = pending.remove();
            if (endpoints.contains(next)) return true;
            if (seen.add(next)) pending.addAll(callers.getOrDefault(next, Set.of()));
        }
        return false;
    }

    private void inspect(ClassNode type, MethodNode method) {
        String id = type.name + "." + method.name + method.desc;
        if ((method.access & Opcodes.ACC_PRIVATE) != 0) privateMethods.add(id);
        if (type.interfaces.contains(DATA) && candidateWrite(method.name, method.desc)) writers.add(id);
        if (method.visibleAnnotations != null && method.visibleAnnotations.stream().anyMatch(a ->
                a.desc.startsWith("Lorg/springframework/web/bind/annotation/") && a.desc.endsWith("Mapping;"))) {
            endpoints.add(id);
        }
        String action = null;
        String event = null;
        int line = 0;
        for (var instruction : method.instructions) {
            if (instruction instanceof LineNumberNode number) line = number.line;
            if (instruction instanceof FieldInsnNode field && field.getOpcode() == Opcodes.GETSTATIC
                    && generated.contains(field.owner + ".class")) {
                if (field.desc.equals("L" + ACTION + ";")) action = actions.get(field.owner + "." + field.name);
                if (field.name.equals("TYPE") || field.name.equals("DERIVATION")) event = types.get(field.owner);
            }
            if (instruction instanceof MethodInsnNode call) {
                if (call.owner.equals(ACTION) && call.name.startsWith("bind")) {
                    switch (call.name) {
                        case "bindHandler" -> bind("HANDLER", action, id);
                        case "bindApplicability" -> bind("APPLICABILITY", action, id);
                        case "bindProjector" -> {
                            if (action == null || event == null || !events.get(action).contains(event)) {
                                violations.add("SK004: projector for " + event + " does not match Action " + action + " in " + id);
                            }
                            bind("PROJECTOR", event, id);
                        }
                        default -> violations.add("SK004: unsupported Action binding at " + id);
                    }
                    action = null;
                    event = null;
                } else if (call.owner.equals(KERNEL + "semanticpack/FactDerivationSlot") && call.name.equals("bind")) {
                    bind("DERIVATION", event, id);
                }
                if (call.owner.startsWith("org/springframework/jdbc/") && transactionSetup(call)) continue;
                call(id, line, call.owner, call.name, call.desc);
            } else if (instruction instanceof InvokeDynamicInsnNode dynamic
                    && dynamic.bsm.getOwner().equals("java/lang/invoke/LambdaMetafactory")
                    && dynamic.bsmArgs[1] instanceof Handle target) {
                if (dynamic.getNext() instanceof MethodInsnNode bind && bind.owner.equals(ACTION)
                        && bind.name.equals("bindProjector") && target.getOwner().equals(type.name)
                        && target.getName().startsWith("lambda$") && method.desc.endsWith("L" + PROJECTOR + ";")) {
                    writers.add(type.name + "." + target.getName() + target.getDesc());
                } else {
                    call(id, line, target.getOwner(), target.getName(), target.getDesc());
                }
            }
        }
    }

    private static boolean transactionSetup(MethodInsnNode call) {
        if (call.name.equals("execute") && call.getPrevious() instanceof LdcInsnNode literal) {
            return Set.of("SET LOCAL ROLE kernel_runtime", "SET LOCAL ROLE kernel_worker").contains(literal.cst);
        }
        if (call.name.equals("queryForObject")) {
            for (var arg = call.getPrevious(); arg != null && arg.getOpcode() >= 0; arg = arg.getPrevious()) {
                if (arg instanceof MethodInsnNode) break;
                if (arg instanceof LdcInsnNode literal && literal.cst instanceof String sql) {
                    return sql.equals("SELECT set_config('kernel.tenant_id', ?, true)");
                }
            }
        }
        return false;
    }

    private void bind(String kind, String name, String method) {
        if (!slots.remove(kind + "|" + name)) {
            violations.add("SK004: unknown or duplicate " + kind + " binding for " + name + " in " + method);
        }
    }

    private static boolean candidateWrite(String name, String desc) {
        return name.equals("saveCandidate") && desc.equals("(Ljava/lang/String;Ljava/util/UUID;L" + KERNEL
                + "application/Subject;L" + KERNEL + "application/TypedCandidatePayload;)V")
                || name.equals("discardCandidate") && desc.equals("(Ljava/lang/String;Ljava/util/UUID;)V");
    }

    private void call(String caller, int line, String owner, String name, String desc) {
        String site = caller.substring(0, caller.indexOf('(')).replace('/', '.') + ":" + line + " calls "
                + owner.substring(owner.lastIndexOf('/') + 1) + "." + name;
        callers.computeIfAbsent(owner + "." + name + desc, ignored -> new HashSet<>()).add(caller);
        if ((owner.equals(PROJECTOR) && name.equals("project"))
                || ((owner.equals(DATA) || workflowAdapters.contains(owner)) && candidateWrite(name, desc))) {
            violations.add("SK001: " + site + " directly; use Kernel execution");
        }
        if (owner.equals(KERNEL + "application/Kernel") && name.equals("execute")) contracts.add("ExactIntentExecutionContract");
        if (owner.equals(KERNEL + "application/AuthorisedReads")) contracts.add("AuthorisationContract");
        if (owner.equals(KERNEL + "application/AuthorisedDisclosures")) contracts.add("AuthorisedDisclosureContract");
        boolean jdbc = owner.startsWith("org/springframework/jdbc/") || owner.startsWith("java/sql/");
        boolean persistence = repositories.contains(owner) || owner.startsWith("org/springframework/data/")
                || owner.startsWith("jakarta/persistence/") || owner.startsWith("javax/persistence/");
        if ((jdbc && (name.startsWith("update") || name.equals("batchUpdate")
                || name.startsWith("execute") && !name.equals("executeQuery")))
                || (persistence && name.matches("(save|delete|remove|persist|merge|executeUpdate|insert).*"))) {
            writes.put(caller, site);
        } else if ((jdbc && (name.startsWith("query") || name.equals("executeQuery")))
                || (persistence && name.matches("(find|get|read|search|count|exists).*"))) {
            reads.put(caller, site);
        }
    }
}
