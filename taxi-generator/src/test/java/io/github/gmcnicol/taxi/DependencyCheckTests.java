package io.github.gmcnicol.taxi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import org.apache.maven.artifact.Artifact;
import org.apache.maven.artifact.DefaultArtifact;
import org.apache.maven.artifact.handler.DefaultArtifactHandler;
import org.apache.maven.model.Plugin;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DependencyCheckTests {
    @TempDir Path work;
    private final LinkedHashSet<Artifact> artifacts = new LinkedHashSet<>();
    private final LinkedHashMap<String, String> libraries = new LinkedHashMap<>();
    private final Properties report = new Properties();
    private Artifact kernel;

    @BeforeEach void inputs() throws Exception {
        Files.createDirectory(work.resolve("classes"));
        Files.createDirectory(work.resolve("test-classes"));
        kernel = dependency("saas-kernel", "compile", "Kernel.class");
        dependency("driver", "runtime", "Driver.class");
        dependency("servlet", "provided", "Servlet.class");
        dependency("contracts", "test", "test/Only.class");
    }

    @Test void bootPackagesProvidedButNotMetadataOrTestsAndPlainOnlyDeclaresRuntime() throws Exception {
        dependency("starter", "compile", null);
        assertEquals(Map.of(work.resolve("driver.jar"), "org.example:driver:1", work.resolve("servlet.jar"),
                "org.example:servlet:1"), collect(true));
        assertEquals(Map.of("saas-kernel.jar", hash("saas-kernel"), "driver.jar", hash("driver"),
                "servlet.jar", hash("servlet")), libraries);
        assertEquals("test-only", report.getProperty("dependency.3.role"));
        assertEquals("metadata-only", report.getProperty("dependency.4.role"));
        assertEquals(Map.of(work.resolve("driver.jar"), "org.example:driver:1", work.resolve("starter.jar"),
                "org.example:starter:1"), collect(false));
        assertEquals(Map.of(), libraries);
        assertEquals("container-provided", report.getProperty("dependency.2.role"));
    }

    @Test void byteBuddyCoreMustComeFromItsOwnRuntimeArtifact() throws Exception {
        String type = "net/bytebuddy/jar/asm/AnnotationVisitor.class";
        var core = dependency("net.bytebuddy", "byte-buddy", "runtime", type);
        dependency("net.bytebuddy", "byte-buddy-agent", "test", "net/bytebuddy/agent/ByteBuddyAgent.class");
        assertEquals("net.bytebuddy:byte-buddy:1", collect(true).get(core.getFile().toPath()));
        assertEquals(hash("byte-buddy"), libraries.get("byte-buddy.jar"));
        assertEquals("net.bytebuddy:byte-buddy:1", collect(false).get(core.getFile().toPath()));

        Path copy = work.resolve("classes").resolve(type);
        Files.createDirectories(copy.getParent());
        Files.createFile(copy);
        assertThrows(MojoFailureException.class, () -> collect(true));
        Files.delete(copy);
        dependency("other", "runtime", type);
        assertThrows(MojoFailureException.class, () -> collect(true));
    }

    @Test void byteBuddyDoesNotPermitAgentsOrTestOnlyClasses() throws Exception {
        dependency("net.bytebuddy", "byte-buddy", "runtime", "net/bytebuddy/agent/builder/AgentBuilder.class");
        collect(true);
        for (String entry : List.of("net/bytebuddy/agent/ByteBuddyAgent.class", "test/Only.class")) {
            dependency("net.bytebuddy", "byte-buddy", "runtime", entry);
            assertThrows(MojoFailureException.class, () -> collect(true), entry);
        }
    }

    @Test void changedTestDependencyChangesTheForkFingerprintEvenWhenNotPackaged() throws Exception {
        collect(true);
        String before = report.getProperty("test-classpath");
        dependency("contracts", "test", "test/Different.class");
        collect(true);
        assertNotEquals(before, report.getProperty("test-classpath"));
    }

    @Test void rejectsDuplicateBytesAndRepackagedTestClasses() throws Exception {
        Artifact copy = dependency("other", "runtime", "test/Only.class");
        assertThrows(MojoFailureException.class, () -> collect(true));
        Files.copy(work.resolve("contracts.jar"), copy.getFile().toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        assertThrows(MojoFailureException.class, () -> collect(false));
    }

    @Test void renamedTestJarCannotBecomeAnApplicationResource() throws Exception {
        Files.copy(work.resolve("contracts.jar"), work.resolve("classes/resource.bin"));
        assertThrows(MojoFailureException.class, () -> collect(false));
    }

    @Test void bootStarterAllowsLegalNoticesAndOnlyItsOwnMavenMetadata() throws Exception {
        for (String entry : List.of("META-INF/LICENSE", "META-INF/NOTICE", "META-INF/LICENSE.txt", "META-INF/NOTICE.txt",
                "META-INF/maven/org.example/starter/pom.xml", "META-INF/maven/org.example/starter/pom.properties")) {
            dependency("starter", "compile", entry);
            collect(true);
            assertEquals("metadata-only", report.getProperty("dependency.4.role"), entry);
        }
    }

    @Test void cannotHideCodeByDeclaringAStarter() throws Exception {
        for (String entry : List.of("hidden.class", "META-INF/spring.factories", "META-INF/maven/other/starter/pom.xml",
                "META-INF/maven/org.example/other/pom.properties", "META-INF/maven/org.example/starter/extra.xml")) {
            dependency("starter", "compile", entry);
            assertThrows(MojoFailureException.class, () -> collect(true), entry);
        }
    }

    @Test void mavenCompileRuntimeAndTestPathsMustAgreeWithResolvedScopes() throws Exception {
        var project = new MavenProject();
        var classes = work.resolve("classes");
        var tests = work.resolve("test-classes");
        project.getBuild().setOutputDirectory(classes.toString());
        project.getBuild().setTestOutputDirectory(tests.toString());
        project.setArtifacts(artifacts);
        DependencyCheck.verifyPaths(project, tests, classes, report);
        assertEquals("3", report.getProperty("maven.compile.entries"));
        assertEquals("3", report.getProperty("maven.runtime.entries"));
        assertEquals("6", report.getProperty("maven.test.entries"));
        for (Artifact artifact : artifacts) {
            var handler = (DefaultArtifactHandler) artifact.getArtifactHandler();
            handler.setAddedToClasspath(false);
            var error = assertThrows(MojoFailureException.class,
                    () -> DependencyCheck.verifyPaths(project, tests, classes, report));
            String path = switch (artifact.getScope()) {
                case "test" -> "test";
                case "runtime" -> "runtime";
                default -> "compile";
            };
            assertTrue(error.getMessage().contains("Maven " + path + " classpath"), error.getMessage());
            handler.setAddedToClasspath(true);
        }
        var compiler = new Plugin();
        compiler.setArtifactId("maven-compiler-plugin");
        var configuration = new Xpp3Dom("configuration");
        configuration.addChild(new Xpp3Dom("compilerArgs"));
        compiler.setConfiguration(configuration);
        project.getBuild().addPlugin(compiler);
        project.getBuild().flushPluginMap();
        assertThrows(MojoFailureException.class, () -> DependencyCheck.verifyPaths(project, tests, classes, report));
    }

    @Test void rejectsPostTestDependencyAndOutputSwapsEvenIfPackageMatchesDisk() throws Exception {
        var plans = Files.createDirectory(work.resolve("plans"));
        for (String path : List.of("driver.jar", "contracts.jar", "classes/policy", "test-classes/fixture")) {
            Path changed = work.resolve(path);
            if (!Files.exists(changed)) Files.writeString(changed, "before");
            collect(true);
            String tested = report.getProperty("test-classpath");
            Files.writeString(plans.resolve("first"), tested);
            DependencyCheck.verifyForks(plans, report);
            if (path.endsWith(".jar")) {
                String id = path.replace(".jar", "");
                dependency(id, id.equals("driver") ? "runtime" : "test", id + "/Different.class");
            } else Files.writeString(changed, "after");
            collect(true);
            Files.writeString(plans.resolve("second"), report.getProperty("test-classpath"));
            var error = assertThrows(MojoFailureException.class, () -> DependencyCheck.verifyForks(plans, report));
            assertTrue(error.getMessage().contains("test JVM classpath expected=" + report.getProperty("test-classpath")
                    + " actual=" + tested));
            Files.delete(plans.resolve("second"));
        }
    }

    @Test void rejectsImplicitSiblingAndRenamedBinariesInsideRuntimeDependencies() throws Exception {
        var manifest = new Manifest();
        manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
        manifest.getMainAttributes().putValue("Class-Path", "optional.jar");
        var path = work.resolve("driver.jar");
        try (var jar = new JarOutputStream(Files.newOutputStream(path), manifest)) {
            jar.putNextEntry(new JarEntry("info"));
        }
        collect(true);
        Files.copy(work.resolve("contracts.jar"), work.resolve("optional.jar"));
        assertTrue(assertThrows(MojoFailureException.class, () -> collect(true)).getMessage().contains("implicit manifest"));
        for (String name : List.of("assets/renamed.bin", "other/Driver.class")) {
            for (boolean archive : List.of(true, false)) {
                try (var jar = new JarOutputStream(Files.newOutputStream(path))) {
                    jar.putNextEntry(new JarEntry(name));
                    if (archive) Files.copy(work.resolve("contracts.jar"), jar);
                    else try (var in = getClass().getResourceAsStream("DependencyCheckTests.class")) { in.transferTo(jar); }
                }
                var error = assertThrows(MojoFailureException.class, () -> collect(false));
                assertTrue(error.getMessage().contains(archive ? "embedded archive" : "renamed class"));
            }
        }
    }

    @Test void versionedCopiesOfTestClassesAreStillTestOnly() throws Exception {
        dependency("other", "runtime", "META-INF/versions/21/test/Only.class");
        assertTrue(assertThrows(MojoFailureException.class, () -> collect(true))
                .getMessage().contains("test-only dependency class"));
    }

    private Map<Path, String> collect(boolean boot) throws Exception {
        libraries.clear();
        return DependencyCheck.collect(artifacts, kernel, boot, libraries, work.resolve("test-classes"),
                work.resolve("classes"), report);
    }

    private String hash(String name) throws Exception { return PackageCheck.sha256(work.resolve(name + ".jar")); }

    private Artifact dependency(String name, String scope, String file) throws Exception {
        return dependency("org.example", name, scope, file);
    }

    private Artifact dependency(String group, String name, String scope, String file) throws Exception {
        var handler = new DefaultArtifactHandler("jar");
        handler.setAddedToClasspath(true);
        var artifact = new DefaultArtifact(group, name, "1", scope, "jar", null, handler);
        Path path = work.resolve(name + ".jar");
        var manifest = new Manifest();
        manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
        manifest.getMainAttributes().putValue("Implementation-Title", name);
        if (name.equals("starter")) manifest.getMainAttributes().putValue("Spring-Boot-Jar-Type", "dependencies-starter");
        try (var jar = new JarOutputStream(Files.newOutputStream(path), manifest)) {
            if (file != null) jar.putNextEntry(new JarEntry(file));
        }
        artifact.setFile(path.toFile());
        artifacts.add(artifact);
        return artifact;
    }
}
