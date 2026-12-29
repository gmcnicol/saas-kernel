package io.github.gmcnicol.taxi;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.apache.maven.plugin.MojoFailureException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PackageCheckTests {
    @TempDir Path work;

    @Test void unchangedIndexDoesNotExcuseChangedClassesOrPolicies() throws Exception {
        Path classes = Files.createDirectory(work.resolve("classes"));
        var files = Map.of("app/Route.class", "tested", "authorisation/policies.cedar", "policy",
                ConformanceMojo.INDEX, "index");
        for (var entry : files.entrySet()) {
            Path path = classes.resolve(entry.getKey());
            Files.createDirectories(path.getParent());
            Files.writeString(path, entry.getValue());
        }
        Path kernel = Files.writeString(work.resolve("saas-kernel-1.jar"), "kernel");
        for (String prefix : new String[]{"", "BOOT-INF/classes/"}) {
            var contents = new HashMap<String, String>();
            files.forEach((key, value) -> contents.put(key.startsWith("META-INF/") ? key : prefix + key, value));
            if (!prefix.isEmpty()) contents.put("BOOT-INF/lib/saas-kernel-1.jar", "kernel");
            PackageCheck.compare(jar(contents), classes, kernel);
            for (String entry : contents.keySet()) {
                var changed = new HashMap<>(contents);
                changed.put(entry, "other");
                reject(changed, classes, kernel);
                changed.remove(entry);
                reject(changed, classes, kernel);
            }
            contents.put(prefix + "app/Extra.class", "extra");
            reject(contents, classes, kernel);
        }
    }

    private void reject(Map<String, String> contents, Path classes, Path kernel) throws Exception {
        Path jar = jar(contents);
        var failure = assertThrows(MojoFailureException.class, () -> PackageCheck.compare(jar, classes, kernel));
        assertTrue(failure.getMessage().startsWith("SK008:"));
    }

    private Path jar(Map<String, String> contents) throws Exception {
        Path jar = work.resolve("consumer.jar");
        try (var zip = new ZipOutputStream(Files.newOutputStream(jar))) {
            for (var entry : contents.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        }
        return jar;
    }
}
