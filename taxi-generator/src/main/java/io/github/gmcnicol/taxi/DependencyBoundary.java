package io.github.gmcnicol.taxi;

import static io.github.gmcnicol.taxi.DecoderBindings.*;
import static io.github.gmcnicol.taxi.OperationInventory.*;
import static org.objectweb.asm.Opcodes.*;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.jar.JarFile;
import java.util.zip.ZipFile;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;

/** Read class headers once; retain code only for registrations and the transitive Application call graph. */
final class DependencyBoundary {
    private static final int MAX_BYTES = 2_000_000;
    private static final int MAX_CLASSES = 512;
    private static final int MAX_EDGES = 150_000;
    private static final java.util.regex.Pattern DECLARED_TYPE = java.util.regex.Pattern.compile("L([^;<]+)");
    private static final Set<String> COMPONENTS = Set.of("L" + SPRING + "context/annotation/Configuration;",
            "L" + SPRING + "context/annotation/Import;", "L" + SPRING + "stereotype/Component;",
            "L" + SPRING + "stereotype/Controller;", "L" + SPRING + "stereotype/Service;",
            "L" + SPRING + "stereotype/Repository;", "L" + SPRING + "web/bind/annotation/RestController;",
            "L" + SPRING + "boot/autoconfigure/AutoConfiguration;",
            "L" + SPRING + "context/annotation/ImportResource;");
    private final OperationInventory inventory;
    private final Map<Path, String> artifacts;
    private final Map<String, Path> sources = new HashMap<>();
    private final Set<String> ambiguous = new HashSet<>();
    private final Set<String> missingDecoderDependencies = new HashSet<>(FrameworkApi.DECODER_DEPENDENCIES);
    private final Set<Path> decoderJars = new HashSet<>();
    final DecoderBindings decoders;
    private boolean decoderShadow;
    private final Set<Path> frameworks = new HashSet<>();
    private final Map<Path, Set<String>> deferred = new HashMap<>();
    private final Map<String, List<String>> subtypes = new HashMap<>();
    private final Deque<String> pending = new ArrayDeque<>();
    private final Map<String, Set<String>> annotated = new HashMap<>();
    private final Deque<Edge> work = new ArrayDeque<>();
    private final Set<Edge> seen = new HashSet<>();
    private final Set<MethodNode> reached = new HashSet<>();

    private enum Kind { ROOT, TYPE, VALUE, ESCAPED_RECEIVER, DIRECT, VIRTUAL }
    private record Edge(String owner, Kind kind, String name, String desc) {
        Edge(String owner, Kind kind) { this(owner, kind, "", ""); }

        boolean selects(MethodNode method) {
            if (method.name.equals("<clinit>") || kind == Kind.ROOT) return true;
            // A constructed object can escape through an erased field, return or callback.
            if (kind == Kind.VALUE || kind == Kind.ESCAPED_RECEIVER) {
                return method.visibleAnnotations != null || (method.access & (ACC_STATIC | ACC_PRIVATE)) == 0
                        && !method.name.equals("<init>");
            }
            if (method.name.equals("finalize") && method.desc.equals("()V")) return true;
            return method.name.equals(name) && method.desc.equals(desc);
        }
    }

    DependencyBoundary(OperationInventory inventory, Map<Path, String> artifacts) {
        this.inventory = inventory;
        this.artifacts = artifacts;
        this.decoders = new DecoderBindings(inventory);
    }

    private static JarFile open(Path path) throws IOException {
        return new JarFile(path.toFile(), false, ZipFile.OPEN_READ, Runtime.version());
    }

    void expand(Set<String> generated) {
        for (Path path : new TreeSet<>(artifacts.keySet())) {
            String location = "archive index";
            try (var jar = open(path)) {
                String digest = PackageCheck.sha256(path);
                if (FrameworkApi.DECODER_DEPENDENCIES.contains(digest)) {
                    decoderJars.add(path);
                    missingDecoderDependencies.remove(digest);
                }
                var optional = FrameworkApi.OPTIONAL_ROOTS.get(digest);
                if (optional != null) deferred.put(path, optional);
                boolean framework = FrameworkApi.IMPLEMENTATIONS.contains(digest);
                if (framework) frameworks.add(path);
                var entries = jar.versionedStream().iterator();
                while (entries.hasNext()) {
                    var entry = entries.next();
                    String file = entry.getName();
                    if (!framework && (file.equals("META-INF/spring.factories")
                            || file.startsWith("META-INF/spring/") && file.endsWith(".imports"))) {
                        inventory.violations.add("SK006: " + artifacts.get(path) + " " + file
                                + " unbounded automatic registration; use explicit inspected configuration");
                    }
                    if (!file.endsWith(".class") || file.equals("module-info.class")) continue;
                    if (sources.size() >= 150_000) {
                        unsupported(path, "class index limit 150000 at " + file);
                        return;
                    }
                    String owner = file.substring(0, file.length() - 6);
                    Path previous = sources.putIfAbsent(owner, path);
                    if (previous != null || inventory.classes.containsKey(owner)) {
                        ambiguous.add(owner);
                        if (decoderJars.contains(path) || decoderJars.contains(previous)) decoderShadow = true;
                    }
                    if (generated.contains(file)) {
                        inventory.violations.add("SK006: " + artifacts.get(path) + " shadows generated class " + owner
                                + "; retain only the current generated binding");
                    }
                    if (!framework) {
                        location = "class " + owner;
                        header(read(jar, owner), owner);
                        location = "archive index";
                    }
                }
            } catch (IOException | RuntimeException failure) {
                unsupported(path, "unreadable " + location);
                return;
            }
        }
        // Expand composed stereotypes and job annotations, including uses in other modules.
        var registrations = new HashSet<String>();
        while (!pending.isEmpty()) {
            String type = pending.remove();
            if (registrations.add(type)) pending.addAll(annotated.getOrDefault(type, Set.of()));
        }
        annotated.clear();
        pending.addAll(new TreeSet<>(registrations));
        for (String api : LIFECYCLE.keySet()) pending.addAll(subtypes.getOrDefault(api, List.of()));
        for (String api : List.of(SPRING + "beans/factory/config/BeanPostProcessor",
                SPRING + "beans/factory/FactoryBean", SPRING + "beans/factory/support/BeanDefinitionRegistryPostProcessor",
                SPRING + "beans/factory/config/BeanFactoryPostProcessor", APP + "ApplicationWorkflowData",
                PACK + "TypedEventProjector", PACK + "TypedIntentHandler", PACK + "TypedApplicabilityPolicy",
                PACK + "TypedFactDerivation", APP + "Kernel", APP + "AuthorisedReads", APP + "AuthorisedDisclosures")) {
            pending.addAll(subtypes.getOrDefault(api, List.of()));
        }

        // Defer only the reviewed implicit seeds, never an Application edge or an ambiguous definition.
        if (!deferred.isEmpty()) {
            pending.removeIf(owner -> !ambiguous.contains(owner)
                    && deferred.getOrDefault(sources.get(owner), Set.of()).contains(owner));
            subtypes.forEach((parent, children) -> {
                Path source = sources.get(parent);
                if (deferred.containsKey(source)) {
                    for (String child : children) if (!source.equals(sources.get(child))) pending.add(child);
                }
            });
        }
        decoders.collect();
        pending.addAll(inventory.classes.keySet());
        int remaining = MAX_BYTES;
        var indexed = new HashSet<String>();
        while (!pending.isEmpty() || !work.isEmpty()) {
            while (!pending.isEmpty()) enqueue(new Edge(pending.remove(), Kind.ROOT));
            if (work.isEmpty() || !inventory.violations.isEmpty()) return;
            var edge = work.remove();
            String owner = edge.owner();
            if (ambiguous.contains(owner)) {
                inventory.violations.add("SK006: " + artifacts.get(sources.get(owner)) + " ambiguous class " + owner
                        + "; retain one inspected definition");
            }
            var type = inventory.classes.get(owner);
            if (type == null) {
                Path path = sources.get(owner);
                if (path == null || frameworks.contains(path)) continue;
                // Any reached class restores its entire callback group before a verdict is possible.
                var roots = deferred.remove(path);
                if (roots != null) pending.addAll(roots);
                try (var jar = open(path)) {
                    long size = jar.getJarEntry(owner + ".class").getSize();
                    int count = inventory.dependencies.size();
                    if (count >= MAX_CLASSES) {
                        unsupported(path, "dependency class budget " + MAX_CLASSES + " exhausted before " + owner);
                        return;
                    }
                    if (size > remaining) {
                        unsupported(path, "aggregate byte budget " + MAX_BYTES + " exhausted: " + (MAX_BYTES - remaining)
                                + " bytes in " + count + " classes; next " + owner + " needs " + size + " bytes");
                        return;
                    }
                    remaining -= Math.toIntExact(size);
                    type = new ClassNode();
                    read(jar, owner).accept(type, ClassReader.SKIP_FRAMES);
                    inventory.classes.put(owner, type);
                    inventory.dependencies.put(owner, artifacts.get(path));
                } catch (IOException | RuntimeException failure) {
                    unsupported(path, "unreadable class " + owner);
                    return;
                }
            }
            if (indexed.add(owner)) {
                annotations(type.visibleAnnotations);
                if (!deferred.isEmpty()) {
                    for (var field : type.fields) optionalTypes(field.desc, field.signature);
                }
            }
            if (edge.kind() == Kind.ROOT || edge.kind() == Kind.VIRTUAL || edge.kind() == Kind.ESCAPED_RECEIVER) {
                for (String child : subtypes.getOrDefault(owner, List.of())) {
                    // Returning 'this' from an inherited method exposes reached receivers, not every sibling.
                    if (edge.kind() != Kind.ESCAPED_RECEIVER || inventory.classes.containsKey(child)) {
                        enqueue(new Edge(child, edge.kind(), edge.name(), edge.desc()));
                    }
                }
            }
            for (String parent : type.interfaces) parent(edge, parent);
            if (type.superName != null) parent(edge, type.superName);
            for (var method : type.methods) {
                if (!edge.selects(method) || !reached.add(method)) continue;
                if (inventory.dependencies.containsKey(owner)) {
                    int instructions = method.instructions.size();
                    if (instructions > 4096 || (long) instructions * (method.maxLocals + method.maxStack) > 1_000_000) {
                        String limit = instructions > 4096 ? "instruction limit 4096" : "frame budget 1000000";
                        unsupported(sources.get(owner), "method " + limit + " exceeded at " + owner + "." + method.name + method.desc);
                        return;
                    }
                }
                if (!deferred.isEmpty()) optionalTypes(method.desc, method.signature);
                annotations(method.visibleAnnotations);
                if (!follow(new Method(owner, method.name, method.desc), method)) return;
            }
        }
        for (String owner : inventory.dependencies.keySet()) {
            inventory.classes.get(owner).methods.removeIf(method -> !reached.contains(method));
        }
    }

    private void enqueue(Edge edge) {
        Path source = sources.get(edge.owner());
        if (source == null && !inventory.classes.containsKey(edge.owner())) return;
        if (seen.size() >= MAX_EDGES && !seen.contains(edge)) {
            inventory.violations.add("SK006: dependency dispatch edge budget " + MAX_EDGES + " exhausted");
            return;
        }
        if (!seen.add(edge)) return;
        // Resolve the escaping receiver before following speculative calls on its parent.
        if (edge.kind() == Kind.ESCAPED_RECEIVER) work.addFirst(edge);
        else work.addLast(edge);
    }

    private void parent(Edge edge, String parent) {
        // A child can be reached after its parent has already exposed the receiver.
        if (seen.contains(new Edge(parent, Kind.ESCAPED_RECEIVER))) {
            enqueue(new Edge(edge.owner(), Kind.ESCAPED_RECEIVER));
        }
        // Resolve inherited targets upwards without reopening virtual dispatch on sibling classes.
        switch (edge.kind()) {
            case ROOT, VALUE, ESCAPED_RECEIVER -> enqueue(new Edge(parent, Kind.VALUE));
            case TYPE -> enqueue(new Edge(parent, Kind.TYPE));
            case DIRECT, VIRTUAL -> enqueue(edge.name().equals("<init>") ? new Edge(parent, Kind.TYPE)
                    : new Edge(parent, Kind.DIRECT, edge.name(), edge.desc()));
        }
    }

    private boolean follow(Method caller, MethodNode method) {
        var flow = inventory.flow(caller, method);
        if (flow == null) return false;
        for (var node : method.instructions) {
            if (decoders.bound.contains(node)) {
                if (decoderShadow || !missingDecoderDependencies.isEmpty()) {
                    inventory.violations.add("SK006: " + caller.display()
                            + " requires complete, unshadowed reviewed decoder dependencies; check the Spring Security JOSE runtime graph");
                    return false;
                }
                continue;
            }
            var inputs = flow.operands.get(node);
            if (inputs != null) escapes(caller, method, node, inputs);
            if (node instanceof MethodInsnNode invoke) {
                if (inventory.validatorCallbacks.contains(caller) && invoke.owner.equals(VALIDATOR) && invoke.name.equals("validate")) {
                    inventory.violations.add("SK006: " + caller.display() + " unbound JWT validator delegate; bind an inspected implementation");
                    return false;
                }
                if (invoke.owner.equals(DECODER) && invoke.name.equals("withJwkSetUri")) {
                    if (!stockDecoder(caller, invoke, flow)) return false;
                    continue;
                }
                boolean virtual = invoke.getOpcode() == INVOKEVIRTUAL || invoke.getOpcode() == INVOKEINTERFACE;
                // Stored delegates have no fixed receiver. Refuse at the call, before exploring speculative overrides.
                if (virtual && inventory.dependencies.containsKey(caller.owner())
                        && (invoke.owner.startsWith("java/util/function/") || invoke.owner.equals("java/lang/Runnable")
                        || invoke.owner.equals("java/util/concurrent/Callable"))
                        && inputs != null && inputs.getFirst().stream().anyMatch(FieldInsnNode.class::isInstance)) {
                    inventory.violations.add("SK006: " + caller.display() + " [" + inventory.dependencies.get(caller.owner())
                            + "] calls " + invoke.owner.replace('/', '.')
                            + "." + invoke.name + " through an unresolved stored callback; bind an inspected implementation");
                    return false;
                }
                if (!invoke(caller, invoke.owner, invoke.name, invoke.desc, virtual)) return false;
            }
            if (node instanceof FieldInsnNode field) enqueue(new Edge(field.owner, Kind.TYPE));
            if (node instanceof TypeInsnNode type) {
                enqueue(new Edge(type.desc, type.getOpcode() == CHECKCAST ? Kind.VALUE : Kind.TYPE));
            }
            if (node instanceof LdcInsnNode constant) reference(constant.cst);
            if (node instanceof InvokeDynamicInsnNode lambda) {
                for (var arg : lambda.bsmArgs) {
                    if (arg instanceof Handle handle) {
                        if (handle.getTag() == H_NEWINVOKESPECIAL) enqueue(new Edge(handle.getOwner(), Kind.VALUE));
                        boolean virtual = handle.getTag() == H_INVOKEVIRTUAL || handle.getTag() == H_INVOKEINTERFACE;
                        if (!invoke(caller, handle.getOwner(), handle.getName(), handle.getDesc(), virtual)) return false;
                    } else reference(arg);
                }
            }
        }
        return true;
    }

    private void escapes(Method caller, MethodNode method, AbstractInsnNode node, List<Set<AbstractInsnNode>> inputs) {
        // Locals and casts preserve origins. A receiver passed to inspected code is tracked as 'this' there.
        int first = switch (node.getOpcode()) {
            case ARETURN, ATHROW, PUTSTATIC, INVOKESTATIC, INVOKEDYNAMIC -> 0;
            case PUTFIELD, AASTORE -> inputs.size() - 1;
            case INVOKEVIRTUAL, INVOKEINTERFACE, INVOKESPECIAL -> {
                var call = (MethodInsnNode) node;
                Path source = sources.get(call.owner);
                boolean inspected = inventory.classes.containsKey(call.owner) || source != null && !frameworks.contains(source);
                boolean baseConstructor = call.owner.equals("java/lang/Object") && call.name.equals("<init>");
                yield inspected || baseConstructor ? 1 : 0;
            }
            default -> inputs.size();
        };
        for (int i = first; i < inputs.size(); i++) {
            for (var value : inputs.get(i)) {
                if (value instanceof TypeInsnNode type && type.getOpcode() == NEW) {
                    enqueue(new Edge(type.desc, Kind.VALUE));
                } else if ((method.access & ACC_STATIC) == 0 && inventory.dependencies.containsKey(caller.owner())
                        && Integer.valueOf(0).equals(inventory.flows.get(caller).parameters.get(value))) {
                    enqueue(new Edge(caller.owner(), Kind.ESCAPED_RECEIVER));
                }
            }
        }
    }

    private boolean stockDecoder(Method caller, MethodInsnNode factory, BytecodeFlow flow) {
        // Only a fresh, unaliased builder has the three callbacks bound by the String constructor.
        var next = factory.getNext();
        while (next != null && next.getOpcode() < 0) next = next.getNext();
        if (factory.getOpcode() != INVOKESTATIC || factory.itf || !factory.desc.equals("(Ljava/lang/String;)L" + BUILDER + ";")
                || !(next instanceof MethodInsnNode build) || build.itf || build.getOpcode() != INVOKEVIRTUAL
                || !build.owner.equals(BUILDER) || !build.name.equals("build") || !build.desc.equals("()L" + DECODER + ";")
                || !List.of(Set.of(factory)).equals(flow.operands.get(build))) {
            return unboundDecoder(caller);
        }
        decoders.bound.add(factory);
        decoders.bound.add(build);
        return true;
    }

    private boolean unboundDecoder(Method caller) {
        inventory.violations.add("SK006: " + caller.display()
                + " requires the stock decoder builder NimbusJwtDecoder.withJwkSetUri(uri).build() with no intervening operations");
        return false;
    }

    private boolean invoke(Method caller, String owner, String name, String desc, boolean virtual) {
        if (owner.equals(BUILDER) || owner.equals(DECODER) && name.equals("withJwkSetUri")) return unboundDecoder(caller);
        if (owner.equals("io/sentry/Sentry") && name.startsWith("capture")) {
            inventory.violations.add("SK003: " + caller.display() + " calls " + owner.replace('/', '.') + "." + name
                    + " external telemetry destination; use a reviewed disclosure boundary");
            return false;
        }
        enqueue(new Edge(owner, virtual ? Kind.VIRTUAL : Kind.DIRECT, name, desc));
        return true;
    }

    private void unsupported(Path path, String reason) {
        inventory.violations.add("SK006: " + artifacts.get(path) + " " + reason
                + "; supply a readable, statically traceable dependency within inspection limits");
    }

    private static ClassReader read(JarFile jar, String name) throws IOException {
        var entry = jar.getJarEntry(name + ".class");
        if (entry.getSize() < 0 || entry.getSize() > MAX_BYTES) throw new IOException();
        try (var in = jar.getInputStream(entry)) {
            var reader = new ClassReader(in);
            if (!reader.getClassName().equals(name)) throw new IOException();
            return reader;
        }
    }

    private void reference(Object value) {
        if (value instanceof Handle handle) pending.add(handle.getOwner());
        if (value instanceof Type type && type.getSort() == Type.OBJECT) pending.add(type.getInternalName());
        if (value instanceof AnnotationNode annotation) reference(annotation.values);
        if (value instanceof List<?> values) values.forEach(this::reference);
    }

    private void annotations(List<AnnotationNode> annotations) {
        if (annotations == null) return;
        for (var annotation : annotations) {
            if (!deferred.isEmpty() && activatesOptionalBeans(annotation)) {
                deferred.values().forEach(pending::addAll);
                deferred.clear();
            }
            reference(Type.getType(annotation.desc));
            reference(annotation.values);
        }
    }

    // Injection can name an optional implementation without an invocation or a class literal.
    private void optionalTypes(String descriptor, String signature) {
        var types = DECLARED_TYPE.matcher(signature == null ? descriptor : descriptor + signature);
        while (types.find()) {
            String owner = types.group(1);
            if (deferred.containsKey(sources.get(owner))) pending.add(owner);
        }
    }

    private static boolean activatesOptionalBeans(AnnotationNode annotation) {
        return switch (annotation.desc) {
            case "L" + SPRING + "cache/annotation/EnableCaching;",
                    "L" + SPRING + "context/annotation/ComponentScan;",
                    "L" + SPRING + "context/annotation/ComponentScans;" -> true;
            case "L" + SPRING + "boot/autoconfigure/SpringBootApplication;" -> annotation.values != null
                    && (annotation.values.contains("scanBasePackages") || annotation.values.contains("scanBasePackageClasses"));
            default -> false;
        };
    }

    private void header(ClassReader reader, String owner) {
        for (String parent : reader.getInterfaces()) subtypes.computeIfAbsent(parent, k -> new ArrayList<>()).add(owner);
        String parent = reader.getSuperName();
        if (parent != null && !parent.equals("java/lang/Object")) {
            subtypes.computeIfAbsent(parent, k -> new ArrayList<>()).add(owner);
        }
        reader.accept(new ClassVisitor(ASM9) {
            private final MethodVisitor registrations = new MethodVisitor(ASM9) {
                @Override public AnnotationVisitor visitAnnotation(String desc, boolean visible) {
                    if (visible) registration(desc, owner);
                    return null;
                }
            };

            @Override public AnnotationVisitor visitAnnotation(String desc, boolean visible) {
                if (visible) registration(desc, owner);
                return null;
            }

            @Override public MethodVisitor visitMethod(int access, String name, String descriptor,
                                                       String signature, String[] exceptions) {
                return registrations;
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
    }

    private void registration(String desc, String owner) {
        if (COMPONENTS.contains(desc) || desc.equals(BEAN) || job(desc) || route(desc)) pending.add(owner);
        else annotated.computeIfAbsent(Type.getType(desc).getInternalName(), k -> new HashSet<>()).add(owner);
    }

    void check(Call call, Set<String> generated) {
        if (decoders.bound.contains(call.instruction())) return;
        String owner = call.target().owner();
        if (inventory.classes.containsKey(owner) || generated.contains(owner + ".class") || owner.startsWith("[")) return;
        Path source = sources.get(owner);
        if (source != null && frameworks.contains(source) && FrameworkApi.supports(call.target())) return;
        if (source == null) {
            var platform = ClassLoader.getPlatformClassLoader().getResource(owner + ".class");
            if (kernelApi(owner) || platform != null && platform.getProtocol().equals("jrt")
                    && FrameworkApi.platform(call.target())) return;
        }
        inventory.violations.add("SK006: " + call.site() + inventory.path(call.caller()) + " unresolved dependency "
                + (source == null ? owner : artifacts.get(source) + " " + owner)
                + "; supply inspectable runtime bytecode or a supported API");
    }

    // Kernel production bytes are verified separately by SK008 and not part of the dependency map.
    private static boolean kernelApi(String owner) {
        return switch (owner) {
            case APP + "Kernel", APP + "ActionType", APP + "ApplicationWorkflowData", APP + "AuthorisedReads",
                    APP + "AuthorisedDisclosures", APP + "AuthorisedRecord", APP + "AuthorisedIndex", APP + "CandidateType",
                    APP + "CapabilityType", APP + "CollectionOptions", APP + "DisclosureBytes", APP + "EventType",
                    APP + "FactSet", APP + "FactType", APP + "FieldType", APP + "Intent", APP + "IntentStatus",
                    APP + "Principal", APP + "ProjectionType", APP + "ReadCandidate", APP + "ReadLimits", APP + "ReadPage",
                    APP + "ReadPath", APP + "ReadRequest", APP + "ReadSource", APP + "ReadValue", APP + "SemanticRegistry",
                    APP + "Subject", APP + "SubjectType", APP + "TypedActionOffer", APP + "TypedAuthorisationModel",
                    APP + "TypedCandidatePayload", APP + "TypedCapability", APP + "TypedEvaluationSnapshot", APP + "TypedFact",
                    APP + "TypedFieldValue", APP + "TypedPresentationEnvelope", APP + "TypedProjectedState",
                    APP + "TypedStateTransition", APP + "TypedSubject", APP + "TypedTransitionProvenance", APP + "W3cTraceContext",
                    PACK + "FactDerivationSlot", PACK + "TypedFactDerivation$Result", PACK + "TypedFactDerivation",
                    PACK + "TypedEventProjector", PACK + "TypedApplicabilityPolicy", PACK + "TypedIntentHandler",
                    "io/github/gmcnicol/kernel/presentationpack/PresentationResult",
                    "io/github/gmcnicol/kernel/presentationpack/TypedPresentationPack" -> true;
            default -> false;
        };
    }
}
