package io.github.gmcnicol.taxi;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.zip.ZipFile;
import org.apache.maven.plugin.MojoFailureException;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

/** Read both hierarchies as data: neither the Application nor Jupiter runs in Maven's plugin realm. */
final class ContractCases {
    private static final String PACKAGE = "io/github/gmcnicol/kernel/contract/";

    record Case(String method, String previous, String events) {}

    static Map<String, Map<String, Case>> expected(Path library, Path tests, Path build, Set<String> required,
            String mappings, Map<String, List<OperationProof.Required>> operations)
            throws IOException, MojoFailureException {
        return expected(library, tests, build, required, mappings, operations, "", null);
    }

    static Map<String, Map<String, Case>> expected(Path library, Path tests, Path build, Set<String> required,
            String mappings, Map<String, List<OperationProof.Required>> operations, String exact, String startClass)
            throws IOException, MojoFailureException {
        if (!Files.isDirectory(tests)) throw new MojoFailureException("SK009: missing Application test classes");
        var classes = new HashMap<String, ClassNode>();
        try (var paths = Files.walk(tests)) {
            for (Path path : paths.filter(p -> p.toString().endsWith(".class")).toList()) {
                var type = read(Files.readAllBytes(path));
                if (classes.put(type.name, type) != null || Files.exists(build.resolve("classes").resolve(type.name + ".class"))) {
                    throw new MojoFailureException("SK009: remove duplicate or shadowing test class " + type.name);
                }
            }
        }
        var missing = new TreeSet<>(required);
        operations.keySet().forEach(route -> missing.add("HTTP:" + route));
        var expected = new TreeMap<String, Map<String, Case>>();
        try (var jar = Files.isDirectory(library) ? null : new ZipFile(library.toFile())) {
            for (var type : classes.values()) {
                if ((type.access & Opcodes.ACC_ABSTRACT) != 0 || helperSubclass(type, classes.get(type.superName))) continue;
                String test = type.name.replace('/', '.');
                var methods = new HashSet<String>();
                var cases = new TreeMap<String, Case>();
                var seen = new HashSet<String>();
                var queue = new ArrayDeque<String>();
                queue.add(type.name);
                while (!queue.isEmpty()) {
                    String name = queue.remove();
                    if (!seen.add(name)) continue;
                    var parent = classes.get(name);
                    if (name.startsWith(PACKAGE) && name.endsWith("Contract")) {
                        parent = contract(library, jar, name);
                        missing.remove(name.substring(PACKAGE.length()));
                        if (startClass != null && name.equals(PACKAGE + "StorageLifecycleContract")) {
                            verifyLauncher(type, startClass);
                        }
                        String observed = name.equals(PACKAGE + "HttpRouteContract")
                                ? observations(type, missing, mappings, operations) : "";
                        for (var method : parent.methods) {
                            boolean caller = name.equals(PACKAGE + "StorageLifecycleContract")
                                    && method.name.equals("promotesPendingInputAndRetainsOnlyReferencesAfterErasure");
                            add(cases, test, parent.name.replace('/', '.'), method, caller ? exact : observed);
                        }
                    } else if (parent != null) {
                        for (var method : parent.methods) {
                            if (method.desc.startsWith("()")) methods.add(method.name);
                        }
                    } else continue;
                    if (parent.superName != null) queue.add(parent.superName);
                    queue.addAll(parent.interfaces);
                }
                for (var item : cases.values()) {
                    if (methods.contains(item.method)) {
                        throw new MojoFailureException("SK009: remove override of " + test + "#" + item.method);
                    }
                }
                if (!cases.isEmpty()) expected.put(test, cases);
            }
        }
        for (var entry : operations.entrySet()) {
            if (missing.contains("HTTP:" + entry.getKey())) throw OperationProof.missing(entry.getValue().getFirst().site());
        }
        if (!missing.isEmpty() || expected.isEmpty()) {
            throw new MojoFailureException("SK009: implement the required Kernel test contracts: "
                    + (missing.isEmpty() ? "no contract cases found" : missing));
        }
        return expected;
    }

    // The mandatory, run-bound storage suite must boot through main, not just load a configuration.
    private static void verifyLauncher(ClassNode suite, String startClass) throws MojoFailureException {
        if (suite.visibleAnnotations != null) for (var annotation : suite.visibleAnnotations) {
            if (!annotation.desc.equals("Lorg/springframework/boot/test/context/SpringBootTest;")
                    || annotation.values == null) continue;
            String tested = null;
            boolean always = false;
            for (int i = 0; i < annotation.values.size(); i += 2) {
                var value = annotation.values.get(i + 1);
                if ("classes".equals(annotation.values.get(i)) && value instanceof List<?> classes
                        && classes.size() == 1 && classes.getFirst() instanceof Type type) tested = type.getClassName();
                if ("useMainMethod".equals(annotation.values.get(i)) && value instanceof String[] mode)
                    always = "ALWAYS".equals(mode[1]);
            }
            if (always && tested != null) {
                PackageCheck.check("Start-Class tested by " + suite.name.replace('/', '.'), tested, startClass);
                return;
            }
        }
        throw PackageCheck.mismatch("test Start-Class " + startClass + " in " + suite.name.replace('/', '.')
                + " with @SpringBootTest(classes = Application.class, useMainMethod = SpringBootTest.UseMainMethod.ALWAYS)");
    }

    private static String observations(ClassNode type, Set<String> missing, String mappings,
            Map<String, List<OperationProof.Required>> operations) throws MojoFailureException {
        var routes = new TreeSet<String>();
        if (type.visibleAnnotations != null) for (var annotation : type.visibleAnnotations) {
            if (!annotation.desc.equals("L" + PACKAGE + "HttpRouteContract$Covers;")) continue;
            for (var route : (List<?>) annotation.values.get(1)) {
                if (!missing.remove("HTTP:" + route) || !operations.isEmpty() && !operations.containsKey(route)) {
                    throw new MojoFailureException("SK009: duplicate or unobserved protected route in " + type.name);
                }
                routes.add((String) route);
            }
        }
        if (operations.isEmpty()) return mappings;
        return mappings + routes.stream().flatMap(route -> operations.get(route).stream())
                .map(OperationProof.Required::evidence).toList();
    }

    // A non-suite helper (e.g. an opt-in benchmark) reusing an already concrete suite unchanged
    // is not another adapter. Direct implementations, overrides and Maven test classes always count.
    private static boolean helperSubclass(ClassNode type, ClassNode parent) {
        String simple = type.name.substring(type.name.lastIndexOf('/') + 1);
        if (parent == null || (parent.access & Opcodes.ACC_ABSTRACT) != 0 || !type.interfaces.isEmpty()
                || simple.matches("(Test|IT).*|.*(Tests?|TestCase|IT|ITCase)")) return false;
        return type.methods.stream().filter(m -> !m.name.startsWith("<"))
                .noneMatch(m -> parent.methods.stream().anyMatch(p -> p.name.equals(m.name) && p.desc.equals(m.desc)));
    }

    private static ClassNode read(byte[] bytes) {
        var node = new ClassNode();
        new ClassReader(bytes).accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG);
        return node;
    }

    private static ClassNode contract(Path library, ZipFile jar, String name) throws IOException, MojoFailureException {
        String path = name + ".class";
        if (jar == null ? !Files.isRegularFile(library.resolve(path)) : jar.getEntry(path) == null) {
            throw new MojoFailureException("SK009: missing shared contract " + name);
        }
        try (var in = jar == null ? Files.newInputStream(library.resolve(path)) : jar.getInputStream(jar.getEntry(path))) {
            var type = read(in.readAllBytes());
            if (!name.equals(type.name)) throw new MojoFailureException("SK009: mismatched shared contract " + name);
            return type;
        }
    }

    private static void add(Map<String, Case> cases, String test, String owner, MethodNode method, String observed)
            throws MojoFailureException {
        if (method.visibleAnnotations == null) return;
        for (var annotation : method.visibleAnnotations) {
            boolean factory = annotation.desc.equals("Lorg/junit/jupiter/api/TestFactory;");
            if (!factory && !annotation.desc.equals("Lorg/junit/jupiter/api/Test;")) continue;
            String name = method.name;
            String id = test + "\t" + owner + "#" + name + "\t";
            String finish = id + (factory ? "test-factory" : "method") + "\t" + observed + "\tSUCCESSFUL\n";
            if (!method.desc.startsWith("()") || cases.containsKey(name) || cases.containsKey(name + "()[1]")) {
                throw new MojoFailureException("SK009: ambiguous contract method " + test + "#" + name);
            }
            if (!factory) {
                cases.put(name, new Case(name, null, finish));
                continue;
            }
            List<?> labels = labels(method);
            String previous = null;
            for (int i = 1; i <= labels.size(); i++) {
                String child = name + "()[" + i + "]";
                String event = id + "dynamic-test\t#" + i + ":" + labels.get(i - 1) + "\tSUCCESSFUL\n";
                cases.put(child, new Case(name, previous, event + (i == labels.size() ? finish : "")));
                previous = child;
            }
        }
    }

    private static List<?> labels(MethodNode method) throws MojoFailureException {
        if (method.invisibleAnnotations != null) {
            for (var annotation : method.invisibleAnnotations) {
                if (annotation.desc.equals("L" + PACKAGE + "ContractListener$Cases;")
                        && annotation.values.get(1) instanceof List<?> labels && !labels.isEmpty()
                        && labels.stream().allMatch(value -> value instanceof String s && s.matches("[a-zA-Z0-9_-]+"))
                        && new HashSet<>(labels).size() == labels.size()) return labels;
            }
        }
        throw new MojoFailureException("SK009: declare distinct expected dynamic cases for " + method.name);
    }
}
