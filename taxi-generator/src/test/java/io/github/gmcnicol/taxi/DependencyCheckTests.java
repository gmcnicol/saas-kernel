package io.github.gmcnicol.taxi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Properties;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import org.apache.maven.artifact.Artifact;
import org.apache.maven.artifact.DefaultArtifact;
import org.apache.maven.artifact.handler.DefaultArtifactHandler;
import org.apache.maven.plugin.MojoFailureException;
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

    @Test void cannotHideCodeByDeclaringAStarter() throws Exception {
        dependency("starter", "compile", "hidden.class");
        assertThrows(MojoFailureException.class, () -> collect(true));
    }

    private Map<Path, String> collect(boolean boot) throws Exception {
        libraries.clear();
        return DependencyCheck.collect(artifacts, kernel, boot, libraries, work.resolve("test-classes"),
                work.resolve("classes"), report);
    }

    private String hash(String name) throws Exception { return PackageCheck.sha256(work.resolve(name + ".jar")); }

    private Artifact dependency(String name, String scope, String file) throws Exception {
        var artifact = new DefaultArtifact("org.example", name, "1", scope, "jar", null, new DefaultArtifactHandler("jar"));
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
