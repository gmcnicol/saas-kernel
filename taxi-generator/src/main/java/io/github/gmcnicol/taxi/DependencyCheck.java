package io.github.gmcnicol.taxi;

import static io.github.gmcnicol.taxi.PackageCheck.mismatch;
import static io.github.gmcnicol.taxi.PackageCheck.sha256;
import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.jar.JarFile;
import org.apache.maven.artifact.Artifact;
import org.apache.maven.artifact.DependencyResolutionRequiredException;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.objectweb.asm.ClassReader;

/** SK008: Maven's mediated dependency graph, the test fork and the final archive must agree. */
final class DependencyCheck {
    private static final String BOOT_PLUGIN = "org.springframework.boot:spring-boot-maven-plugin";
    private static final Set<String> STARTER_METADATA = Set.of("META-INF/MANIFEST.MF",
            "META-INF/LICENSE", "META-INF/NOTICE", "META-INF/LICENSE.txt", "META-INF/NOTICE.txt");

    static Map<Path, String> verify(MavenProject project, MavenSession session, List<Artifact> pluginArtifacts,
                                    Artifact kernel, Properties index, Properties report) throws IOException, MojoFailureException {
        Path jar = project.getArtifact().getFile().toPath();
        String boot = PackageCheck.bootVersion(jar, report);
        var packager = project.getPlugin(BOOT_PLUGIN);
        if (boot == null && packager != null && packager.getExecutions().stream().anyMatch(e -> e.getGoals().contains("repackage"))) {
            throw mismatch("missing Spring Boot executable output");
        }
        report.setProperty("packaging", boot == null ? "plain-declared-classpath" : "boot-nested");
        var build = project.getBuild();
        Path classes = Path.of(build.getOutputDirectory()).toRealPath();
        Path tests = Path.of(build.getTestOutputDirectory()).toRealPath();
        var libraries = new LinkedHashMap<String, String>();
        var runtime = collect(project.getArtifacts(), kernel, boot != null, libraries, tests, classes, report);
        verifyPaths(project, tests, classes, report);
        for (String property : List.of("maven.compiler.executable", "maven.compiler.compilerId")) {
            if (session.getUserProperties().containsKey(property) || session.getSystemProperties().containsKey(property)
                    || project.getProperties().containsKey(property)) throw mismatch("unsupported override " + property);
        }
        if (pluginArtifacts == null || pluginArtifacts.isEmpty()) throw mismatch("missing generator dependencies");
        for (int i = 0; i < pluginArtifacts.size(); i++) {
            Artifact plugin = pluginArtifacts.get(i);
            Path file = jarFile(plugin);
            String hash = sha256(file);
            record(report, "generator-input." + i, plugin, file, hash, "build");
            if (plugin.getGroupId().equals(kernel.getGroupId()) && plugin.getArtifactId().equals(kernel.getArtifactId())) {
                PackageCheck.check("generator Kernel dependency", report.getProperty(kernel.getArtifactId()), hash);
            }
        }
        Map<String, String> loader = Map.of();
        if (boot != null) {
            if (packager == null || !boot.equals(packager.getVersion())) throw mismatch("Spring Boot packaging plugin version");
            var repo = session.getRepositorySession().getLocalRepositoryManager();
            Path base = repo.getRepository().getBasedir().toPath();
            var plugin = new DefaultArtifact(BOOT_PLUGIN + ":" + boot);
            report.setProperty("boot-plugin.coordinate", plugin.toString());
            report.setProperty("boot-plugin.sha256", sha256(base.resolve(repo.getPathForLocalArtifact(plugin))));
            var tools = new DefaultArtifact("org.springframework.boot:spring-boot-loader-tools:" + boot);
            Path source = base.resolve(repo.getPathForLocalArtifact(tools));
            report.setProperty("boot-tools.coordinate", tools.toString());
            report.setProperty("boot-tools.sha256", sha256(source));
            loader = PackageCheck.bootFiles(source, boot, libraries);
            report.setProperty("boot-jarmode.sha256", libraries.lastEntry().getValue());
        }
        PackageCheck.verify(jar, classes, libraries, loader, index, report);
        Path directory = Path.of(build.getDirectory(), "kernel-conformance/classpath", report.getProperty("run"));
        // Missing plans are SK009; a different fork is an input failure even for non-contract tests.
        verifyForks(directory, report);
        return runtime;
    }

    static void verifyForks(Path directory, Properties report)
            throws IOException, MojoFailureException {
        int plans = 0;
        if (Files.isDirectory(directory)) {
            try (var files = Files.list(directory)) {
                for (Path file : files.toList()) {
                    String actual = Files.readString(file);
                    if (!actual.matches("[0-9a-f]{64}")) throw mismatch("invalid test JVM classpath digest");
                    PackageCheck.check("test JVM classpath", report.getProperty("test-classpath"), actual);
                    plans++;
                }
            }
        }
        if (plans == 0) throw new MojoFailureException("SK009: missing contract test JVM classpath; run all contract suites");
        report.setProperty("test-classpath.plans", Integer.toString(plans));
    }

    static void verifyPaths(MavenProject project, Path tests, Path classes, Properties report)
            throws IOException, MojoFailureException {
        var compiler = project.getPlugin("org.apache.maven.plugins:maven-compiler-plugin");
        if (compiler != null) {
            standardCompiler(compiler.getConfiguration());
            for (var execution : compiler.getExecutions()) standardCompiler(execution.getConfiguration());
        }
        var compile = new ArrayList<>(List.of(classes));
        var runtime = new ArrayList<>(List.of(classes));
        var test = new ArrayList<>(List.of(tests, classes));
        for (Artifact artifact : project.getArtifacts()) {
            Path file = jarFile(artifact);
            test.add(file);
            switch (artifact.getScope()) {
                case Artifact.SCOPE_COMPILE -> { compile.add(file); runtime.add(file); }
                case Artifact.SCOPE_PROVIDED -> compile.add(file);
                case Artifact.SCOPE_RUNTIME -> runtime.add(file);
            }
        }
        try {
            checkPath("compile", compile, project.getCompileClasspathElements(), report);
            checkPath("runtime", runtime, project.getRuntimeClasspathElements(), report);
            checkPath("test", test, project.getTestClasspathElements(), report);
        } catch (DependencyResolutionRequiredException missing) {
            throw mismatch("unresolved Maven classpath");
        }
    }

    private static void standardCompiler(Object configuration) throws MojoFailureException {
        if (!(configuration instanceof Xpp3Dom config)) return;
        for (String option : List.of("compilerArgs", "compilerArgument", "compilerArguments", "testCompilerArgument",
                "testCompilerArguments", "compilerId", "executable", "annotationProcessorPaths", "compilePath", "testPath")) {
            if (config.getChild(option) != null) throw mismatch("unsupported Maven compiler override " + option);
        }
    }

    private static void checkPath(String scope, List<Path> expected, List<String> elements, Properties report)
            throws IOException, MojoFailureException {
        var actual = new ArrayList<Path>();
        for (String element : elements) actual.add(Path.of(element).toRealPath());
        if (!actual.equals(expected)) {
            int i = 0;
            while (i < expected.size() && i < actual.size() && expected.get(i).equals(actual.get(i))) i++;
            throw mismatch("Maven " + scope + " classpath entry " + i + " expected="
                    + (i < expected.size() ? expected.get(i).getFileName() : "absent") + " actual="
                    + (i < actual.size() ? actual.get(i).getFileName() : "missing") + " (check order and scope)");
        }
        report.setProperty("maven." + scope + ".entries", Integer.toString(actual.size()));
    }

    static Map<Path, String> collect(Set<Artifact> artifacts, Artifact kernel, boolean boot, Map<String, String> libraries,
                                     Path tests, Path classes, Properties report) throws IOException, MojoFailureException {
        var classpath = new StringBuilder();
        for (Path output : List.of(tests, classes)) {
            classpath.append(output).append('\0').append(ContractProof.fingerprint(output)).append('\n');
        }
        var runtime = new LinkedHashMap<Path, String>();
        var names = new HashSet<String>();
        var hashes = new HashSet<String>();
        var testClasses = new HashSet<String>();
        var production = new ArrayList<Path>();
        Path byteBuddyCore = null;
        int number = 0;
        for (Artifact artifact : artifacts) {
            Path path = jarFile(artifact);
            String hash = sha256(path);
            String name = path.getFileName().toString();
            if (!names.add(name) || !hashes.add(hash)) throw mismatch("ambiguous dependency " + name);
            classpath.append(path).append('\0').append(hash).append('\n');
            String role = switch (artifact.getScope()) {
                case Artifact.SCOPE_COMPILE, Artifact.SCOPE_RUNTIME -> "runtime";
                case Artifact.SCOPE_PROVIDED -> boot ? "runtime" : "container-provided";
                case Artifact.SCOPE_TEST -> "test-only";
                default -> throw mismatch("unsupported dependency scope " + artifact.getId());
            };
            try (var jar = new JarFile(path.toFile(), false)) {
                checkManifest(path, jar);
                if (role.equals("test-only")) {
                    jar.stream().map(e -> e.getName()).filter(DependencyCheck::isClass)
                            .map(DependencyCheck::classPath).forEach(testClasses::add);
                } else if (boot && starter(jar, artifact)) role = "metadata-only";
            }
            if (!role.equals("test-only")) production.add(path);
            record(report, "dependency." + number++, artifact, path, hash, role);
            if (role.equals("runtime")) {
                if (name.startsWith("junit-") || name.startsWith("assertj-")) throw mismatch("test-only dependency " + name);
                if (boot) libraries.put(name, hash);
                String coordinate = artifact.getGroupId() + ":" + artifact.getArtifactId() + ":" + artifact.getVersion();
                if (artifact.hasClassifier()) coordinate += ":" + artifact.getClassifier();
                runtime.put(path, coordinate);
                // Hibernate uses Byte Buddy at runtime. Its agent and copies in other artifacts are not core.
                if ("net.bytebuddy".equals(artifact.getGroupId()) && "byte-buddy".equals(artifact.getArtifactId())
                        && !artifact.hasClassifier()) byteBuddyCore = path;
            }
        }
        for (Path file : production) {
            try (var jar = new JarFile(file.toFile(), false)) {
                var entries = jar.entries();
                var seen = new HashSet<String>();
                while (entries.hasMoreElements()) {
                    var entry = entries.nextElement();
                    if (entry.isDirectory() && entry.getSize() == 0) continue;
                    if (!seen.add(entry.getName())) throw mismatch("duplicate entry in " + file.getFileName() + ": " + entry.getName());
                    try (var in = jar.getInputStream(entry)) {
                        checkProduction(entry.getName(), in, testClasses, file.equals(byteBuddyCore));
                    }
                }
            }
        }
        try (var files = Files.walk(classes)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                String name = classes.relativize(file).toString().replace('\\', '/');
                try (var in = Files.newInputStream(file)) { checkProduction(name, in, testClasses, false); }
            }
        }
        if (runtime.remove(jarFile(kernel)) == null) throw mismatch("missing Kernel runtime dependency");
        report.setProperty("test-classpath", sha256(new ByteArrayInputStream(classpath.toString().getBytes(UTF_8))));
        return runtime;
    }

    private static void checkManifest(Path path, JarFile jar) throws IOException, MojoFailureException {
        var manifest = jar.getManifest();
        if (manifest == null) return;
        String extra = manifest.getMainAttributes().getValue("Class-Path");
        if (extra == null) return;
        // Legacy manifests can refer to absent sibling jars. An effective extra URL changes the tested path.
        for (String entry : extra.split(" +")) {
            if (!entry.matches("[a-zA-Z0-9._+-]+\\.jar") || !Files.notExists(path.resolveSibling(entry))) {
                throw mismatch("implicit manifest classpath in " + path.getFileName());
            }
        }
    }

    private static boolean starter(JarFile jar, Artifact artifact) throws IOException, MojoFailureException {
        var manifest = jar.getManifest();
        if (manifest == null || !"dependencies-starter".equals(manifest.getMainAttributes().getValue("Spring-Boot-Jar-Type"))) {
            return false;
        }
        String maven = "META-INF/maven/" + artifact.getGroupId() + "/" + artifact.getArtifactId() + "/";
        var entries = jar.entries();
        while (entries.hasMoreElements()) {
            var entry = entries.nextElement();
            String name = entry.getName();
            if (entry.isDirectory() || STARTER_METADATA.contains(name)
                    || name.equals(maven + "pom.xml") || name.equals(maven + "pom.properties")) continue;
            throw mismatch("non-metadata dependency starter " + artifact.getId());
        }
        return true;
    }

    private static String classPath(String name) {
        return name.startsWith("META-INF/versions/") ? name.replaceFirst("^META-INF/versions/[0-9]+/", "") : name;
    }

    private static boolean isClass(String name) {
        return name.endsWith(".class") && !name.endsWith("module-info.class");
    }

    private static void checkProduction(String name, InputStream input, Set<String> testClasses, boolean byteBuddyCore)
            throws IOException, MojoFailureException {
        var in = new BufferedInputStream(input);
        in.mark(4);
        byte[] magic = in.readNBytes(4);
        PackageCheck.rejectArchive(name, magic);
        name = classPath(name);
        if (PackageCheck.isClass(magic)) {
            in.reset();
            try {
                String declared = new ClassReader(in).getClassName() + ".class";
                if (!declared.equals(name)) throw mismatch("renamed class " + name + " expected=" + declared);
            } catch (RuntimeException invalid) {
                throw mismatch("unsupported class " + name);
            }
        }
        if (isClass(name) && (testClasses.contains(name) || name.startsWith("io/github/gmcnicol/kernel/contract/")
                || name.startsWith("org/junit/") || name.startsWith("org/assertj/") || name.startsWith("org/opentest4j/")
                || name.startsWith("org/apiguardian/")
                || (name.startsWith("net/bytebuddy/") && !byteBuddyCore)
                || (name.startsWith("net/bytebuddy/agent/") && !name.startsWith("net/bytebuddy/agent/builder/")))) {
            throw mismatch("test-only dependency class " + name);
        }
    }

    private static Path jarFile(Artifact artifact) throws IOException, MojoFailureException {
        if (artifact.getFile() == null || !artifact.getFile().isFile() || !artifact.getFile().getName().endsWith(".jar")) {
            throw mismatch("missing or unsupported dependency " + artifact.getId());
        }
        return artifact.getFile().toPath().toRealPath();
    }

    private static void record(Properties report, String key, Artifact artifact, Path file, String hash, String role) {
        report.setProperty(key + ".coordinate", artifact.getId());
        report.setProperty(key + ".scope", String.valueOf(artifact.getScope()));
        report.setProperty(key + ".file", file.getFileName().toString());
        report.setProperty(key + ".sha256", hash);
        report.setProperty(key + ".role", role);
    }
}
