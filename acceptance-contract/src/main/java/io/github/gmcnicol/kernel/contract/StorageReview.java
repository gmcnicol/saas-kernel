package io.github.gmcnicol.kernel.contract;

import static org.junit.jupiter.api.Assertions.*;

import io.github.gmcnicol.kernel.contract.StorageLifecycleContract.Sample;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.springframework.jdbc.core.JdbcTemplate;

/** Storage-v1 reviews travel with the SK008 producer, never with the Application adapter. */
final class StorageReview {
    private final Properties pins = new Properties();

    private StorageReview(String projection) {
        String resource = "META-INF/saas-kernel/storage-v1/" + projection + ".properties";
        var source = StorageReview.class.getProtectionDomain().getCodeSource().getLocation();
        // Resolve against this producer explicitly: test-classes precedes dependencies on Surefire's classpath.
        URI base = URI.create(source.toExternalForm());
        URI review = Files.isDirectory(Path.of(base)) ? base.resolve(resource) : URI.create("jar:" + base + "!/" + resource);
        try (var in = review.toURL().openStream()) {
            pins.load(in);
        } catch (IOException error) {
            fail("SK007 missing storage-v1 review at " + projection + "; obtain an independently pinned lifecycle review");
        }
    }

    static StorageReview reviewed(StorageLifecycleContract app, List<Sample> samples) {
        assertFalse(samples.isEmpty(), "SK005 missing Application input; exercise each bound Action");
        var projection = samples.getFirst().payload().actionType().projectionType();
        var review = new StorageReview(projection.qualifiedName());
        var scope = app.scope();
        String[] fields = review.pins.getProperty("scope").split(",");
        assertTrue(scope.projection().equals(fields[0]) && scope.history().equals(fields[1])
                        && scope.subject().equals(fields[2]) && scope.applied().equals(fields[3])
                        && scope.additional().equals(Map.of(fields[4], StorageLifecycleContract.Access.valueOf(fields[5]))),
                "SK007 changed lifecycle at public." + fields[0] + "; restore reviewed relations, keys and grants");
        var actions = app.bindings().actions();
        var index = new Properties();
        try (var in = Files.newInputStream(Path.of("target/classes/META-INF/saas-kernel/semantic-index.properties"))) {
            index.load(in);
        } catch (IOException error) {
            fail("SK007 missing Semantic Index; generate and verify the current Application before testing ownership");
        }
        var indexed = new HashSet<String>();
        index.stringPropertyNames().stream().filter(key -> key.startsWith("action."))
                .forEach(key -> indexed.add(index.getProperty(key)));
        var reviewed = new HashSet<>(review.pins.stringPropertyNames());
        reviewed.removeIf(key -> !key.contains("."));
        assertEquals(actions.size(), samples.size(), "SK005 require a lifecycle case per bound Action");
        for (var action : actions) {
            var matches = samples.stream().filter(s -> s.payload().actionType() == action).toList();
            String location = "SK005 owner at " + action.qualifiedName() + "; prove each candidate component in one reviewed column";
            assertTrue(action.projectionType() == projection && matches.size() == 1, location);
            assertTrue(reviewed.remove(action.qualifiedName()) && indexed.remove(String.join("|", action.qualifiedName(),
                    projection.qualifiedName(), action.candidateType().qualifiedName(),
                    action.eventTypes().getFirst().qualifiedName())), location);
            var sample = matches.getFirst();
            assertEquals(review.pins.getProperty(action.qualifiedName()),
                    String.join(",", sample.legacyKey(), sample.column(), sample.markerOwner()), location);
            var components = action.candidateType().javaType().getRecordComponents();
            assertTrue(components != null && components.length == 1 && components[0].getName().equals(sample.legacyKey()), location);
            try {
                var value = components[0].getAccessor().invoke(sample.payload().value());
                assertTrue(value != null && value.toString().equals(sample.value().toString()), location);
            } catch (ReflectiveOperationException e) {
                fail(location);
            }
            assertTrue(sample.marker().length() >= 16 && (scope.projection().equals(sample.markerOwner())
                    || sample.marker().equals(sample.value())), location);
        }
        assertTrue(reviewed.isEmpty() && indexed.isEmpty(),
                "SK005 incomplete Semantic Index coverage at " + projection.qualifiedName() + "; verify all reviewed Actions");
        return review;
    }

    List<String> predecessors() {
        return List.of(pins.getProperty("predecessors").split(","));
    }

    void migrations(JdbcTemplate db, List<Integer> adapter) {
        var versions = new java.util.ArrayList<>(predecessors());
        versions.add(pins.getProperty("cutover"));
        var rows = db.queryForList("""
                SELECT version, script, checksum, success, type FROM public.flyway_application_schema_history
                ORDER BY installed_rank
                """);
        for (int i = 0; i < versions.size(); i++) {
            String version = versions.get(i);
            String[] pin = pins.getProperty(version).split(" ");
            String message = "SK007 changed Application migration " + pin[0] + "; restore reviewed migration bytes and checksum";
            assertTrue(i < rows.size() && i < adapter.size(), message);
            var row = rows.get(i);
            assertTrue(version.equals(row.get("version")) && pin[0].equals(row.get("script"))
                    && Integer.valueOf(pin[1]).equals(row.get("checksum")) && adapter.get(i).equals(row.get("checksum"))
                    && Boolean.TRUE.equals(row.get("success")) && "SQL".equals(row.get("type"))
                    && pin[2].equals(digest(pin[0])), message);
        }
        if (rows.size() > versions.size()) fail("SK007 unreviewed migration at " + rows.get(versions.size()).get("script")
                + "; pin the migration and prove predecessor upgrades");
        assertEquals(versions.size(), adapter.size(), "SK007 unreviewed migration checksum; restore reviewed predecessor list");
    }

    private static String digest(String script) {
        String resource = "db/application/migration/" + script;
        try {
            var resources = Collections.list(StorageReview.class.getClassLoader().getResources(resource));
            Path file = Path.of("target/classes").resolve(resource);
            assertTrue(resources.size() == 1 && file.toUri().toURL().equals(resources.getFirst()),
                    "SK007 ambiguous migration at " + script + "; use only the packaged Application resource");
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
        } catch (IOException | NoSuchAlgorithmException e) {
            return fail("SK007 cannot verify migration at " + script + "; restore the packaged Application resource");
        }
    }

    void storageOnly(List<HttpRouteContract.Registration> routes) {
        storageOnly(List.of(pins.getProperty("routes").split(",")), routes);
    }

    static void storageOnly(List<String> reviewed, List<HttpRouteContract.Registration> routes) {
        var required = new HashSet<>(reviewed);
        var known = routes.stream().filter(route -> required.remove(location(route))).toList();
        assertTrue(required.isEmpty(), () -> "SK007 missing reviewed registrations at " + required + "; verify the actual lifecycle surface");
        for (var route : routes) {
            if (known.contains(route)) continue;
            var handler = route.handler();
            // SK002/003 independently constrain command effects, SK006/009 check each registered presentation alias.
            boolean command = route.verb().equals("POST") && handler.getReturnType() == void.class;
            boolean presentation = route.verb().equals("GET") && known.stream().anyMatch(other ->
                    other.verb().equals(route.verb()) && other.handler().getDeclaringClass() == handler.getDeclaringClass()
                            && other.handler().getGenericReturnType().equals(handler.getGenericReturnType())
                            && Arrays.equals(other.handler().getParameterTypes(), handler.getParameterTypes()));
            if ((!command && !presentation) || location(route).matches("(?i).*(delete|eras|purge|export|download|forget).*"))
                fail("SK007 unsupported lifecycle at " + location(route)
                        + "; exercise authenticated export and erasure before claiming coverage");
        }
    }

    private static String location(HttpRouteContract.Registration route) {
        var method = route.handler();
        return route.verb() + " " + route.pattern() + " " + method.getDeclaringClass().getName() + "." + method.getName();
    }
}
