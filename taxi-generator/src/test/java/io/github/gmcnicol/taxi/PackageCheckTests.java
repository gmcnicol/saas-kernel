package io.github.gmcnicol.taxi;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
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

    @Test void launcherManifestCannotExtendAPlainClasspath() throws Exception {
        Path jar = jar(Map.of("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\nClass-Path: untested.jar\n\n"));
        assertThrows(MojoFailureException.class, () -> PackageCheck.bootVersion(jar));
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
        Path jar = work.resolve("consumer.jar");
        try (var zip = new ZipOutputStream(Files.newOutputStream(jar))) {
            for (var entry : contents.entrySet()) {
                var file = new ZipEntry(entry.getKey());
                byte[] bytes = entry.getValue().getBytes(UTF_8);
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
