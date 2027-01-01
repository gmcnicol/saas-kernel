package io.github.gmcnicol.taxi;

import static org.objectweb.asm.Opcodes.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Predicate;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;

/** Closed world: Application classes, javac lambda targets and observed Spring entry points. */
final class OperationInventory {
    static final String APP = "io/github/gmcnicol/kernel/application/";
    static final String PACK = "io/github/gmcnicol/kernel/semanticpack/";
    static final String SPRING = "org/springframework/";
    static final String BEAN = "L" + SPRING + "context/annotation/Bean;";

    static final Map<String, String> LIFECYCLE = Map.ofEntries(
            Map.entry(SPRING + "modulith/ApplicationModuleInitializer", "initialize"),
            Map.entry(SPRING + "web/filter/GenericFilterBean", "doFilter"),
            Map.entry(SPRING + "web/filter/OncePerRequestFilter", "doFilterInternal"),
            Map.entry(SPRING + "boot/ApplicationRunner", "run"),
            Map.entry(SPRING + "boot/CommandLineRunner", "run"),
            Map.entry(SPRING + "context/ApplicationListener", "onApplicationEvent"),
            Map.entry(SPRING + "beans/factory/InitializingBean", "afterPropertiesSet"),
            Map.entry(SPRING + "beans/factory/DisposableBean", "destroy"),
            Map.entry(SPRING + "beans/factory/SmartInitializingSingleton", "afterSingletonsInstantiated"),
            Map.entry(SPRING + "context/Lifecycle", "start"),
            Map.entry(SPRING + "context/ApplicationContextInitializer", "initialize"),
            Map.entry(SPRING + "scheduling/annotation/SchedulingConfigurer", "configureTasks"));

    record Method(String owner, String name, String desc) {
        String display() { return owner.replace('/', '.') + "." + name; }
        String result() { return Type.getReturnType(desc).getInternalName(); }
    }

    record Call(Method caller, int line, AbstractInsnNode instruction, Method target,
                List<Set<AbstractInsnNode>> inputs, List<Method> implementations) {
        boolean reference() { return instruction instanceof InvokeDynamicInsnNode; }
        boolean instance() { return !reference() && instruction.getOpcode() != INVOKESTATIC; }
        Set<AbstractInsnNode> argument(int n) {
            int index = (instance() ? 1 : 0) + n;
            return inputs.size() > index ? inputs.get(index) : Set.of();
        }
        String location() { return caller.display() + ":" + line; }
        String site() {
            String operation = instruction.getOpcode() == PUTFIELD || BytecodeFlow.arrayStore(instruction) ? " mutates " : " calls ";
            return location() + operation + target.owner.substring(target.owner.lastIndexOf('/') + 1) + "." + target.name;
        }
    }

    final Map<String, String> dependencies = new LinkedHashMap<>();
    final Map<String, ClassNode> classes = new LinkedHashMap<>();
    final Map<Method, MethodNode> methods = new LinkedHashMap<>();
    final Map<Method, BytecodeFlow> flows = new LinkedHashMap<>();
    final Map<AbstractInsnNode, Call> calls = new LinkedHashMap<>();
    final Map<Method, List<Call>> callers = new HashMap<>();
    final Map<Method, List<Call>> outgoing = new HashMap<>();
    final Set<Method> routes = new LinkedHashSet<>();
    final Set<Method> jobs = new LinkedHashSet<>();
    final Set<Method> beans = new LinkedHashSet<>();
    final Set<Method> validatorCallbacks = new LinkedHashSet<>();
    final Set<String> violations = new TreeSet<>();
    // The element passed by the library is not among the captured invokedynamic operands.
    final Map<Call, Set<AbstractInsnNode>> elements = new HashMap<>();
    private final Map<String, Set<String>> ancestry = new HashMap<>();

    OperationInventory(Path directory, Set<String> generated, Map<Path, String> artifacts)
            throws IOException, org.apache.maven.plugin.MojoFailureException {
        try (var paths = Files.walk(directory)) {
            for (Path file : paths.filter(p -> p.toString().endsWith(".class")).sorted().toList()) {
                var type = new ClassNode();
                new ClassReader(Files.readAllBytes(file)).accept(type, ClassReader.SKIP_FRAMES);
                if (generated.contains(type.name + ".class")) continue;
                classes.put(type.name, type);
            }
        }
        var boundary = new DependencyBoundary(this, artifacts);
        boundary.expand(generated);
        // Never analyse a partial dependency graph after hitting an inspection limit.
        if (!violations.isEmpty()) throw new org.apache.maven.plugin.MojoFailureException(String.join("\n", violations));
        for (var type : classes.values()) {
            for (var method : type.methods) methods.put(new Method(type.name, method.name, method.desc), method);
        }
        methods.forEach(this::inspect);
        boundary.decoders.verifyInjection();
        for (var call : calls.values()) {
            if (call.instance() && call.target.name.matches("forEach|forEachOrdered|ifPresent|ifPresentOrElse|map|flatMap|filter|peek|anyMatch|allMatch|noneMatch")) {
                for (var arg : call.argument(0)) {
                    var reference = calls.get(arg);
                    if (reference != null && reference.reference()) {
                        elements.computeIfAbsent(reference, ignored -> new LinkedHashSet<>()).addAll(call.inputs.getFirst());
                    }
                }
            }
            boundary.check(call, generated);
            if (ancestors(call.target.owner).stream().anyMatch(owner -> dynamicDispatch(owner, call.target.name))) violations.add("SK006: " + call.site() + path(call.caller)
                    + " has unresolved dispatch or registration; bind a fixed inspected implementation");
        }
    }

    Set<String> ancestors(String name) {
        return ancestry.computeIfAbsent(name, root -> {
            var found = new LinkedHashSet<String>();
            var queue = new ArrayDeque<>(List.of(root));
            while (!queue.isEmpty()) {
                var next = queue.remove();
                if (!found.add(next)) continue;
                ClassNode type = classes.get(next);
                if (type == null) continue;
                queue.addAll(type.interfaces);
                if (type.superName != null) queue.add(type.superName);
            }
            return found;
        });
    }

    boolean is(String owner, String parent) { return ancestors(owner).contains(parent); }
    boolean entry(Method method) { return routes.contains(method) || jobs.contains(method) || beans.contains(method); }
    boolean privateMethod(Method method) { return (methods.get(method).access & ACC_PRIVATE) != 0; }
    List<Call> callers(Method method) { return callers.getOrDefault(method, List.of()); }
    List<Call> calls(Method method) { return outgoing.getOrDefault(method, List.of()); }

    static boolean route(String annotation) {
        return annotation.startsWith("L" + SPRING + "web/bind/annotation/")
                && (annotation.endsWith("Mapping;") || annotation.endsWith("ExceptionHandler;"))
                || annotation.endsWith("/MessageMapping;") || annotation.endsWith("/QueryMapping;")
                || annotation.endsWith("/MutationMapping;") || annotation.endsWith("/SchemaMapping;");
    }

    static boolean job(String annotation) {
        return annotation.matches(".*/(Scheduled|Schedules|Async|EventListener|TransactionalEventListener|"
                + "KafkaListener|RabbitListener|JmsListener|PostConstruct|PreDestroy);");
    }

    BytecodeFlow flow(Method id, MethodNode method) {
        try {
            return flows.computeIfAbsent(id, ignored -> new BytecodeFlow(method));
        } catch (IllegalArgumentException | IndexOutOfBoundsException | NoSuchElementException unsupported) {
            violations.add("SK006: " + id.display() + " has unsupported bytecode; use a statically traceable Java method");
            return null;
        }
    }

    private void inspect(Method id, MethodNode method) {
        for (String parent : ancestors(id.owner)) {
            var declaration = methods.get(new Method(parent, id.name, id.desc));
            if (declaration == null) continue;
            for (String annotation : annotations(declaration.visibleAnnotations)) {
                if (route(annotation)) routes.add(id);
                if (annotation.equals(BEAN)) beans.add(id);
                // Injection invokes a method on an existing bean; it does not register a dependency by itself.
                if (job(annotation) || annotation.matches(".*/(Autowired|Inject|Resource);")) jobs.add(id);
            }
        }
        if (id.name.equals("run") && is(id.owner, "java/lang/Runnable")
                || id.name.equals("call") && is(id.owner, "java/util/concurrent/Callable")
                || ancestors(id.owner).stream().anyMatch(type -> id.name.equals(LIFECYCLE.get(type)))) jobs.add(id);
        if ((method.access & ACC_NATIVE) != 0) {
            violations.add("SK006: " + id.display() + path(id)
                    + " native operation; supply an inspected Java implementation");
        }
        var flow = flow(id, method);
        if (flow == null) return;
        int line = 0;
        for (var node : method.instructions) {
            if (node instanceof LineNumberNode number) line = number.line;
            Method target;
            boolean virtual;
            if (node instanceof MethodInsnNode call) {
                target = new Method(call.owner, call.name, call.desc);
                virtual = call.getOpcode() == INVOKEVIRTUAL || call.getOpcode() == INVOKEINTERFACE;
            } else if (node instanceof InvokeDynamicInsnNode dynamic) {
                var bootstrap = dynamic.bsm.getOwner();
                if (Set.of("java/lang/invoke/StringConcatFactory", "java/lang/runtime/ObjectMethods",
                        "java/lang/runtime/SwitchBootstraps").contains(bootstrap)) continue;
                if (!bootstrap.equals("java/lang/invoke/LambdaMetafactory") || dynamic.bsmArgs.length < 2
                        || !(dynamic.bsmArgs[1] instanceof Handle handle)) {
                    violations.add("SK006: " + id.display() + ":" + line + " unresolved bootstrap; use an explicit callback");
                    continue;
                }
                target = new Method(handle.getOwner(), handle.getName(), handle.getDesc());
                virtual = handle.getTag() == H_INVOKEVIRTUAL || handle.getTag() == H_INVOKEINTERFACE;
            } else {
                if (node instanceof LdcInsnNode constant && (constant.cst instanceof Handle
                        || constant.cst instanceof org.objectweb.asm.ConstantDynamic)) {
                    violations.add("SK006: " + id.display() + ":" + line + path(id)
                            + " unresolved dynamic constant; use a fixed inspected callback");
                }
                continue;
            }
            if (!flow.operands.containsKey(node)) continue;
            var operands = flow.operands.get(node);
            var implementations = implementations(target, virtual);
            // An interface from a dependency can still dispatch to a directly allocated Application class.
            if (virtual && node instanceof MethodInsnNode && !classes.containsKey(target.owner)
                    && operands.getFirst().size() == 1 && operands.getFirst().iterator().next() instanceof TypeInsnNode type
                    && type.getOpcode() == NEW && is(type.desc, target.owner)) {
                implementations = implementations(new Method(type.desc, target.name, target.desc), true);
            }
            var call = new Call(id, line, node, target, operands, implementations);
            calls.put(node, call);
            outgoing.computeIfAbsent(id, ignored -> new ArrayList<>()).add(call);
            for (var impl : call.implementations) callers.computeIfAbsent(impl, ignored -> new ArrayList<>()).add(call);
        }
    }

    private List<Method> implementations(Method target, boolean virtual) {
        if (!classes.containsKey(target.owner)) return List.of();
        if (!virtual || methods.containsKey(target) && privateMethod(target)) {
            // javac can name a subclass at an inherited invokestatic/invokespecial site.
            for (String owner : ancestors(target.owner)) {
                var id = new Method(owner, target.name, target.desc);
                if (methods.containsKey(id)) return List.of(id);
                if (target.name.equals("<init>")) break;
            }
            return List.of();
        }
        var found = new LinkedHashSet<Method>();
        for (String owner : classes.keySet()) {
            if (!is(owner, target.owner)) continue;
            for (String ancestor : ancestors(owner)) {
                var id = new Method(ancestor, target.name, target.desc);
                var method = methods.get(id);
                if (method != null && (method.access & ACC_ABSTRACT) == 0) {
                    // A default interface method is not proof that there is no superclass implementation.
                    found.add(id);
                }
            }
        }
        return List.copyOf(found);
    }

    Set<String> annotations(List<AnnotationNode> declared) {
        Set<String> found = new LinkedHashSet<>();
        if (declared == null) return found;
        var queue = new ArrayDeque<>(declared);
        while (!queue.isEmpty()) {
            var annotation = queue.remove();
            if (!found.add(annotation.desc)) continue;
            var type = classes.get(Type.getType(annotation.desc).getInternalName());
            if (type != null && type.visibleAnnotations != null) queue.addAll(type.visibleAnnotations);
        }
        return found;
    }

    boolean conditional(Method method) {
        Predicate<String> condition = a -> a.endsWith("/Profile;") || a.contains("/Conditional");
        return annotations(methods.get(method).visibleAnnotations).stream().anyMatch(condition)
                || annotations(classes.get(method.owner).visibleAnnotations).stream().anyMatch(condition);
    }

    boolean unresolved(Call call) {
        if (call.instance() && call.inputs.getFirst().stream().allMatch(n -> n instanceof InvokeDynamicInsnNode
                && calls.containsKey(n) && !calls.get(n).implementations.isEmpty())) return false;
        var declaration = methods.get(call.target);
        return (dependencies.containsKey(call.target.owner)
                || classes.containsKey(call.target.owner) && call.instruction.getOpcode() == INVOKESTATIC)
                && call.implementations.isEmpty()
                || call.implementations.stream().anyMatch(impl -> (methods.get(impl).access & ACC_NATIVE) != 0)
                || declaration != null && (declaration.access & ACC_NATIVE) != 0
                || call.implementations.isEmpty() && ancestors(call.target.owner).stream().anyMatch(owner -> {
                    var method = methods.get(new Method(owner, call.target.name, call.target.desc));
                    return method != null && (method.access & ACC_ABSTRACT) != 0;
                });
    }

    private static boolean dynamicDispatch(String owner, String name) {
        return owner.startsWith("java/lang/reflect/") && Set.of("invoke", "newInstance").contains(name)
                || owner.equals("java/lang/invoke/MethodHandle") && name.startsWith("invoke")
                || owner.equals("java/lang/invoke/MethodHandleProxies") && name.equals("asInterfaceInstance")
                || owner.equals("java/beans/Statement") && name.equals("execute")
                || owner.equals("java/beans/Expression") && name.matches("execute|getValue")
                || owner.equals("java/lang/Class") && Set.of("newInstance", "forName").contains(name)
                || owner.equals("java/lang/ClassLoader") && name.equals("loadClass")
                || Set.of("java/lang/System", "java/lang/Runtime").contains(owner) && name.matches("load|loadLibrary|exec")
                || owner.equals("java/lang/ProcessBuilder") && name.startsWith("start")
                || owner.equals("java/lang/reflect/Proxy") && name.equals("newProxyInstance")
                || owner.equals("java/lang/invoke/MethodHandles$Lookup") && name.startsWith("define")
                || owner.startsWith("javax/script/") && name.equals("eval")
                || owner.equals("java/util/ServiceLoader") && name.startsWith("load")
                || owner.startsWith(SPRING) && (Set.of("registerMapping", "registerBean", "registerSingleton",
                        "registerBeanDefinition", "registerHandler", "registerRoute", "getBean", "registerFunction",
                        "registerBeanDefinitionReader", "registerAlias", "registerController", "addHandler",
                        "removeBeanDefinition", "addBeanPostProcessor", "registerResolvableDependency", "setBeanClass",
                        "setInstanceSupplier", "setFactoryMethodName").contains(name)
                        || owner.contains("/RouterFunctions") || owner.contains("/expression/") && name.equals("getValue")
                        || owner.startsWith(SPRING + "aop/") && Set.of("getProxy", "addAdvice", "setTarget").contains(name))
                || owner.startsWith("org/apache/ibatis/") || owner.startsWith("org/jooq/")
                || owner.startsWith("io/r2dbc/") || owner.startsWith(SPRING + "r2dbc/");
    }

    /** Stable shortest observed caller chain, including the actual implementation behind a reference. */
    String path(Method from) {
        var paths = new LinkedHashMap<Method, String>();
        var queue = new ArrayDeque<>(List.of(from));
        String origin = dependencies.get(from.owner());
        paths.put(from, origin == null ? "" : " [" + origin + "]");
        while (!queue.isEmpty()) {
            var next = queue.remove();
            if (entry(next)) return paths.get(next);
            for (var call : callers(next)) {
                if (paths.putIfAbsent(call.caller, paths.get(next) + " <- " + call.location()) == null) queue.add(call.caller);
            }
        }
        return paths.get(from);
    }
}
