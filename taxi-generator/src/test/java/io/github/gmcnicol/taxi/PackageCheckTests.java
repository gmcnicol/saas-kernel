package io.github.gmcnicol.taxi;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.apache.maven.plugin.MojoFailureException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PackageCheckTests {
    @TempDir Path work;
    private static final String LIB = "BOOT-INF/lib/";
    private static final String LAUNCHER = "org/springframework/boot/loader/launch/JarLauncher.class";

    @Test void unchangedIndexDoesNotExcuseChangedClassesPoliciesOrNestedDependencies() throws Exception {
        Path classes = Files.createDirectory(work.resolve("classes"));
        var files = Map.of("app/Route.class", "tested", "authorisation/policies.cedar", "policy",
                ConformanceMojo.INDEX, "index");
        for (var entry : files.entrySet()) {
            Path path = classes.resolve(entry.getKey());
            Files.createDirectories(path.getParent());
            Files.writeString(path, entry.getValue());
        }
        for (String prefix : new String[]{"", "BOOT-INF/classes/"}) {
            var contents = new LinkedHashMap<String, String>();
            files.forEach((key, value) -> contents.put(key.startsWith("META-INF/") ? key : prefix + key, value));
            var libraries = new LinkedHashMap<String, String>();
            var loader = new LinkedHashMap<String, String>();
            if (!prefix.isEmpty()) {
                contents.put(LAUNCHER, "launcher");
                loader.put(LAUNCHER, hash("launcher"));
                contents.put(LIB + "saas-kernel-1.jar", "kernel");
                contents.put(LIB + "jdbc-1.jar", "driver");
                libraries.put("saas-kernel-1.jar", hash("kernel"));
                libraries.put("jdbc-1.jar", hash("driver"));
                contents.put("BOOT-INF/classpath.idx", "- \"BOOT-INF/lib/saas-kernel-1.jar\"\n- \"BOOT-INF/lib/jdbc-1.jar\"\n");
            }
            PackageCheck.compare(jar(contents), classes, libraries, loader);
            for (String entry : contents.keySet()) {
                var changed = new LinkedHashMap<>(contents);
                changed.put(entry, "other");
                reject(changed, classes, libraries, loader);
                changed.remove(entry);
                reject(changed, classes, libraries, loader);
                if (entry.startsWith(LIB)) {
                    changed.put(LIB + "renamed.jar", contents.get(entry));
                    reject(changed, classes, libraries, loader);
                }
            }
            for (String extra : new String[]{prefix + "app/Extra.class", LIB + "unexpected.jar", "META-INF/maven/hidden.jar"}) {
                contents.put(extra, "test-library");
                reject(contents, classes, libraries, loader);
                contents.remove(extra);
            }
        }
    }

    @Test void matchingLibrarySetDoesNotExcuseSwappedBytesOrReorderedBootClasspath() throws Exception {
        Path classes = Files.createDirectory(work.resolve("classes"));
        var loader = Map.of(LAUNCHER, hash("launcher"));
        var libraries = new LinkedHashMap<String, String>();
        libraries.put("a.jar", hash("a"));
        libraries.put("b.jar", hash("b"));
        var contents = new LinkedHashMap<String, String>();
        contents.put(LAUNCHER, "launcher");
        contents.put(LIB + "a.jar", "a");
        contents.put(LIB + "b.jar", "b");
        contents.put("BOOT-INF/classpath.idx", "- \"BOOT-INF/lib/a.jar\"\n- \"BOOT-INF/lib/b.jar\"\n");
        PackageCheck.compare(jar(contents), classes, libraries, loader);
        contents.put(LIB + "a.jar", "b");
        contents.put(LIB + "b.jar", "a");
        reject(contents, classes, libraries, loader);
        contents.put(LIB + "b.jar", "b");
        contents.putLast(LIB + "a.jar", "a");
        contents.put("BOOT-INF/classpath.idx", "- \"BOOT-INF/lib/b.jar\"\n- \"BOOT-INF/lib/a.jar\"\n");
        reject(contents, classes, libraries, loader);
    }

    @Test void reducedProbeComparesNestedJarAndApplicationResourceIndependently() throws Exception {
        Path classes = Files.createDirectory(work.resolve("classes"));
        Files.writeString(classes.resolve("resource"), "tested");
        byte[] original = Files.readAllBytes(jar(Map.of("driver/data", "tested")));
        byte[] changed = Files.readAllBytes(jar(Map.of("driver/data", "changed")));
        var libraries = Map.of("driver.jar", PackageCheck.sha256(new java.io.ByteArrayInputStream(original)));
        var loader = Map.of(LAUNCHER, hash("launcher"));
        PackageCheck.compare(probe(original, "tested"), classes, libraries, loader);
        var dependency = assertThrows(MojoFailureException.class,
                () -> PackageCheck.compare(probe(changed, "tested"), classes, libraries, loader));
        assertTrue(dependency.getMessage().startsWith("SK008:"));
        assertTrue(dependency.getMessage().contains("driver.jar expected=" + libraries.get("driver.jar") + " actual="));
        var resource = assertThrows(MojoFailureException.class,
                () -> PackageCheck.compare(probe(original, "changed"), classes, libraries, loader));
        assertTrue(resource.getMessage().startsWith("SK008:"));
        assertTrue(resource.getMessage().contains("resource expected=" + hash("tested") + " actual="));
    }

    private Path probe(byte[] dependency, String resource) throws Exception {
        var contents = new LinkedHashMap<String, byte[]>();
        contents.put(LAUNCHER, "launcher".getBytes(UTF_8));
        contents.put("BOOT-INF/classes/resource", resource.getBytes(UTF_8));
        contents.put(LIB + "driver.jar", dependency);
        contents.put("BOOT-INF/classpath.idx", "- \"BOOT-INF/lib/driver.jar\"\n".getBytes(UTF_8));
        return archive(contents);
    }

    @Test void packagingMetadataAndDirectoriesCannotHideAnArchive() throws Exception {
        Path classes = Files.createDirectory(work.resolve("classes"));
        byte[] hidden = Files.readAllBytes(jar(Map.of("test/Only.class", "bytes")));
        for (String path : new String[]{"META-INF/maven/group/module/pom.properties", "hidden/"}) {
            Path jar = archive(Map.of(path, hidden));
            var error = assertThrows(MojoFailureException.class, () -> PackageCheck.compare(jar, classes, Map.of(), Map.of()));
            assertTrue(error.getMessage().startsWith("SK008:"));
            assertTrue(error.getMessage().contains(path));
        }
    }

    @Test void bootToolsMustMatchThePackagingPluginsEmbeddedBytes() throws Exception {
        var nested = Files.readAllBytes(jar(Map.of(LAUNCHER, "launcher")));
        Path tools = work.resolve("loader-tools.jar");
        try (var zip = new ZipOutputStream(Files.newOutputStream(tools))) {
            zip.putNextEntry(new ZipEntry("META-INF/loader/spring-boot-loader.jar"));
            zip.write(nested);
            zip.putNextEntry(new ZipEntry("META-INF/jarmode/spring-boot-jarmode-tools.jar"));
            zip.write("mode".getBytes(UTF_8));
        }
        var libraries = new LinkedHashMap<String, String>();
        var loader = PackageCheck.bootFiles(tools, "4", libraries);
        String mode = "spring-boot-jarmode-tools-4.jar";
        assertEquals(Map.of(mode, hash("mode")), libraries);
        assertEquals(Map.of(LAUNCHER, hash("launcher")), loader);
        var contents = new LinkedHashMap<String, String>();
        contents.put(LAUNCHER, "launcher");
        contents.put(LIB + mode, "mode");
        contents.put("BOOT-INF/classpath.idx", "- \"" + LIB + mode + "\"\n");
        Path classes = Files.createDirectory(work.resolve("classes"));
        PackageCheck.compare(jar(contents), classes, libraries, loader);
        contents.put(LIB + mode, "substituted");
        reject(contents, classes, libraries, loader);
    }

    public static class Launcher {
        public static void main(String[] args) {}
    }

    public static class WrongSignature {
        public static void main() {}
        public void main(String[] args) {}
    }

    @Test void bootLauncherRejectsANonEntryClass() throws Exception {
        var report = new Properties();
        assertEquals("4.1.0", PackageCheck.bootVersion(bootJar(Launcher.class), report));
        assertEquals(Launcher.class.getName(), report.getProperty("boot.start-class"));
        for (var type : new Class<?>[]{getClass(), WrongSignature.class}) {
            Path jar = bootJar(type);
            var failure = assertThrows(MojoFailureException.class, () -> PackageCheck.bootVersion(jar, report));
            assertTrue(failure.getMessage().startsWith("SK008:"));
            assertTrue(failure.getMessage().contains(type.getName() + " must declare public static void main(String[])"));
            assertEquals(PackageCheck.sha256(jar), report.getProperty("application"));
        }
    }

    private Path bootJar(Class<?> type) throws Exception {
        String start = type.getName();
        String path = start.replace('.', '/') + ".class";
        String manifest = """
                Manifest-Version: 1.0
                Main-Class: org.springframework.boot.loader.launch.JarLauncher
                Start-Class: %s
                Spring-Boot-Version: 4.1.0
                Spring-Boot-Classes: BOOT-INF/classes/
                Spring-Boot-Lib: BOOT-INF/lib/
                Spring-Boot-Classpath-Index: BOOT-INF/classpath.idx

                """.formatted(start);
        try (var bytes = type.getResourceAsStream("/" + path)) {
            return archive(Map.of("META-INF/MANIFEST.MF", manifest.getBytes(UTF_8),
                    "BOOT-INF/classes/" + path, bytes.readAllBytes()));
        }
    }

    @Test void launcherManifestCannotExtendAPlainClasspath() throws Exception {
        Path jar = jar(Map.of("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\nClass-Path: untested.jar\n\n"));
        assertThrows(MojoFailureException.class, () -> PackageCheck.bootVersion(jar, new Properties()));
    }

    private String hash(String value) throws Exception {
        return PackageCheck.sha256(Files.writeString(work.resolve("input"), value));
    }

    private void reject(Map<String, String> contents, Path classes, Map<String, String> libraries, Map<String, String> loader)
            throws Exception {
        Path jar = jar(contents);
        var failure = assertThrows(MojoFailureException.class, () -> PackageCheck.compare(jar, classes, libraries, loader));
        assertTrue(failure.getMessage().startsWith("SK008:"));
    }

    private Path jar(Map<String, String> contents) throws Exception {
        var bytes = new LinkedHashMap<String, byte[]>();
        contents.forEach((entry, value) -> bytes.put(entry, value.getBytes(UTF_8)));
        return archive(bytes);
    }

    private Path archive(Map<String, byte[]> contents) throws Exception {
        Path jar = work.resolve("consumer.jar");
        try (var zip = new ZipOutputStream(Files.newOutputStream(jar))) {
            for (var entry : contents.entrySet()) {
                var file = new ZipEntry(entry.getKey());
                byte[] bytes = entry.getValue();
                var crc = new CRC32();
                crc.update(bytes);
                file.setMethod(ZipEntry.STORED);
                file.setSize(bytes.length);
                file.setCrc(crc.getValue());
                zip.putNextEntry(file);
                zip.write(bytes);
            }
        }
        return jar;
    }
}
