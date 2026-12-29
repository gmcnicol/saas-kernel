package io.github.gmcnicol.taxi;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.ZipFile;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.apache.maven.plugin.MojoFailureException;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.w3c.dom.Element;
import org.xml.sax.SAXException;

/** Match inherited JUnit cases in the versioned library to fresh consumer test results. */
final class ContractProof {
    private static final String PACKAGE = "io/github/gmcnicol/kernel/contract/";

    static void verify(Path library, Path tests, Path build, Instant start, Set<String> required)
            throws IOException, MojoFailureException {
        if (!Files.isDirectory(tests)) throw new MojoFailureException("SK009: missing Application test classes");
        var missing = new TreeSet<>(required);
        var expected = new TreeSet<String>();
        try (var jar = Files.isDirectory(library) ? null : new ZipFile(library.toFile());
                var files = Files.walk(tests)) {
            for (var file : files.filter(p -> p.toString().endsWith(".class")).toList()) {
                var type = new ClassReader(Files.readAllBytes(file));
                if ((type.getAccess() & Opcodes.ACC_ABSTRACT) != 0) continue;
                var parents = new HashSet<>(java.util.List.of(type.getInterfaces()));
                parents.add(type.getSuperName());
                for (String parent : parents) {
                    collect(library, jar, parent, type.getClassName().replace('/', '.'), missing, expected);
                }
            }
        }
        if (!missing.isEmpty() || expected.isEmpty()) {
            throw new MojoFailureException("SK009: implement the required Kernel test contracts: "
                    + (missing.isEmpty() ? "no contract cases found" : missing));
        }
        var passed = new HashSet<String>();
        for (String directory : Set.of("surefire-reports", "failsafe-reports")) {
            Path reports = build.resolve(directory);
            if (!Files.isDirectory(reports)) continue;
            try (var files = Files.newDirectoryStream(reports, "TEST-*.xml")) {
                for (var report : files) {
                    if (!Files.getLastModifiedTime(report).toInstant().isBefore(start)) check(report, expected, passed);
                }
            }
        }
        expected.removeAll(passed);
        if (!expected.isEmpty()) throw new MojoFailureException("SK009: missing current passing contract tests: " + expected);
    }

    private static void collect(Path root, ZipFile jar, String name, String test, Set<String> missing,
            Set<String> expected) throws IOException, MojoFailureException {
        if (name == null || !name.startsWith(PACKAGE) || !name.endsWith("Contract")) return;
        String path = name + ".class";
        if (jar != null && jar.getEntry(path) == null || jar == null && !Files.isRegularFile(root.resolve(path))) {
            throw new MojoFailureException("SK009: missing shared contract " + name);
        }
        var type = new ClassNode();
        try (var in = jar == null ? Files.newInputStream(root.resolve(path)) : jar.getInputStream(jar.getEntry(path))) {
            new ClassReader(in).accept(type, ClassReader.SKIP_CODE);
        }
        missing.remove(name.substring(PACKAGE.length()));
        for (var method : type.methods) {
            if (method.visibleAnnotations != null && method.visibleAnnotations.stream().anyMatch(a ->
                    a.desc.equals("Lorg/junit/jupiter/api/Test;") || a.desc.equals("Lorg/junit/jupiter/api/TestFactory;"))) {
                expected.add(test + "#" + method.name);
            }
        }
        for (String parent : type.interfaces) collect(root, jar, parent, test, missing, expected);
    }

    private static void check(Path report, Set<String> expected, Set<String> passed)
            throws MojoFailureException, IOException {
        try {
            var factory = DocumentBuilderFactory.newDefaultInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            var cases = factory.newDocumentBuilder().parse(report.toFile()).getElementsByTagName("testcase");
            for (int i = 0; i < cases.getLength(); i++) {
                var item = (Element) cases.item(i);
                String key = item.getAttribute("classname") + "#" + item.getAttribute("name").replaceFirst("\\(\\)\\[\\d+\\]$", "");
                if (!expected.contains(key)) continue;
                for (String status : Set.of("failure", "error", "skipped")) {
                    if (item.getElementsByTagName(status).getLength() != 0) {
                        throw new MojoFailureException("SK009: " + status + " in " + key);
                    }
                }
                passed.add(key);
            }
        } catch (ParserConfigurationException | SAXException e) {
            throw new MojoFailureException("SK009: invalid test report " + report, e);
        }
    }
}
