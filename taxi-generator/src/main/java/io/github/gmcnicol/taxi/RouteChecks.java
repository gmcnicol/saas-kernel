package io.github.gmcnicol.taxi;

import static io.github.gmcnicol.taxi.OperationInventory.APP;
import static io.github.gmcnicol.taxi.OperationInventory.SPRING;

import io.github.gmcnicol.taxi.OperationInventory.Method;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import org.apache.maven.plugin.MojoFailureException;
import org.objectweb.asm.tree.AnnotationNode;

/** Walk back from Kernel calls, not from the test adapter's claimed routes. */
final class RouteChecks {
    private static final String MAPPING = "L" + SPRING + "web/bind/annotation/";
    private static final Set<String> BOUNDARIES = Set.of(APP + "Kernel", APP + "AuthorisedReads", APP + "AuthorisedDisclosures");

    static Set<String> required(OperationInventory inventory) throws MojoFailureException {
        var pending = new ArrayDeque<Method>();
        for (var call : inventory.calls.values()) {
            if (BOUNDARIES.contains(call.target().owner())) pending.add(call.caller());
        }
        var seen = new HashSet<Method>();
        var routes = new TreeSet<String>();
        while (!pending.isEmpty()) {
            var method = pending.remove();
            if (!seen.add(method)) continue;
            for (var caller : inventory.callers(method)) pending.add(caller.caller());
            if (inventory.jobs.contains(method)) throw unsupported(method);
            if (!inventory.routes.contains(method)) continue;
            String prefix = "";
            var annotations = inventory.classes.get(method.owner()).visibleAnnotations;
            if (annotations != null) {
                for (var annotation : annotations) {
                    if (annotation.desc.equals(MAPPING + "RequestMapping;")) prefix = path(annotation, method);
                }
            }
            var mappings = inventory.methods.get(method).visibleAnnotations;
            if (mappings == null) throw unsupported(method);
            int count = 0;
            for (var annotation : mappings) {
                if (!annotation.desc.startsWith(MAPPING) || !annotation.desc.endsWith("Mapping;")) continue;
                String verb = annotation.desc.substring(MAPPING.length(), annotation.desc.length() - "Mapping;".length());
                String path = prefix + path(annotation, method);
                if (!Set.of("Get", "Post", "Put", "Patch", "Delete").contains(verb)
                        || !path.matches("/(?:[a-zA-Z0-9_./-]|\\{\\w+})*")
                        || !routes.add("HTTP:" + verb.toUpperCase(Locale.ROOT) + " " + path)) throw unsupported(method);
                count++;
            }
            if (count != 1) throw unsupported(method);
        }
        return routes;
    }

    private static String path(AnnotationNode annotation, Method method) throws MojoFailureException {
        if (annotation.values == null) return "";
        for (int i = 0; i < annotation.values.size(); i += 2) {
            if (!Set.of("path", "value").contains(annotation.values.get(i))) continue;
            if (!(annotation.values.get(i + 1) instanceof List<?> values) || values.size() != 1) throw unsupported(method);
            return values.getFirst().toString();
        }
        return "";
    }

    private static MojoFailureException unsupported(Method method) {
        return new MojoFailureException("SK006: cannot establish protected entry point " + method.display()
                + "; use an unambiguous Spring HTTP mapping or qualify a matching proof adapter");
    }
}
