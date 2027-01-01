package io.github.gmcnicol.taxi;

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
    private final Set<Path> frameworks = new HashSet<>();
    private final Map<Path, Set<String>> deferred = new HashMap<>();
    private final Map<String, List<String>> subtypes = new HashMap<>();
    private final Deque<String> pending = new ArrayDeque<>();
    private final Map<String, Set<String>> annotated = new HashMap<>();

    DependencyBoundary(OperationInventory inventory, Map<Path, String> artifacts) {
        this.inventory = inventory;
        this.artifacts = artifacts;
    }

    private static JarFile open(Path path) throws IOException {
        return new JarFile(path.toFile(), false, ZipFile.OPEN_READ, Runtime.version());
    }

    void expand(Set<String> generated) {
        for (Path path : new TreeSet<>(artifacts.keySet())) {
            String location = "archive index";
            try (var jar = open(path)) {
                String digest = PackageCheck.sha256(path);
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
                    if (sources.putIfAbsent(owner, path) != null || inventory.classes.containsKey(owner)) ambiguous.add(owner);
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
        pending.addAll(inventory.classes.keySet());
        int remaining = MAX_BYTES;
        var seen = new HashSet<String>();
        while (!pending.isEmpty()) {
            String owner = pending.remove();
            if (!seen.add(owner)) continue;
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
                    for (var method : type.methods) {
                        int instructions = method.instructions.size();
                        if (instructions > 4096 || (long) instructions * (method.maxLocals + method.maxStack) > 1_000_000) {
                            String limit = instructions > 4096 ? "instruction limit 4096" : "frame budget 1000000";
                            unsupported(path, "method " + limit + " exceeded at " + owner + "." + method.name + method.desc);
                            return;
                        }
                    }
                    inventory.classes.put(owner, type);
                    inventory.dependencies.put(owner, artifacts.get(path));
                } catch (IOException | RuntimeException failure) {
                    unsupported(path, "unreadable class " + owner);
                    return;
                }
            }
            pending.addAll(subtypes.getOrDefault(owner, List.of()));
            pending.addAll(type.interfaces);
            if (type.superName != null) pending.add(type.superName);
            annotations(type.visibleAnnotations);
            if (!deferred.isEmpty()) {
                for (var field : type.fields) optionalTypes(field.desc, field.signature);
            }
            for (var method : type.methods) {
                if (!deferred.isEmpty()) optionalTypes(method.desc, method.signature);
                annotations(method.visibleAnnotations);
                for (var node : method.instructions) {
                    if (node instanceof MethodInsnNode invoke) pending.add(invoke.owner);
                    if (node instanceof FieldInsnNode field) pending.add(field.owner);
                    if (node instanceof TypeInsnNode created) pending.add(created.desc);
                    if (node instanceof LdcInsnNode constant) reference(constant.cst);
                    if (node instanceof InvokeDynamicInsnNode lambda) {
                        for (var arg : lambda.bsmArgs) reference(arg);
                    }
                }
            }
        }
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
