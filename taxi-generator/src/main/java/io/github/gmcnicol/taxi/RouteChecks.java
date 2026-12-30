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
        var routes = new TreeSet<String>();
        for (var call : inventory.calls.values()) {
            if (protectedCall(inventory, call)) {
                for (var method : entries(inventory, call)) {
                    if (inventory.routes.contains(method)) routes.add("HTTP:" + route(inventory, method));
                }
            }
        }
        return routes;
    }

    static boolean protectedCall(OperationInventory inventory, OperationInventory.Call call) {
        return BOUNDARIES.stream().anyMatch(api -> inventory.is(call.target().owner(), api));
    }

    static Set<Method> entries(OperationInventory inventory, OperationInventory.Call call) {
        var pending = new ArrayDeque<Method>();
        pending.add(call.caller());
        var seen = new HashSet<Method>();
        var entries = new HashSet<Method>();
        while (!pending.isEmpty()) {
            var method = pending.remove();
            if (!seen.add(method)) continue;
            for (var caller : inventory.callers(method)) pending.add(caller.caller());
            if (inventory.entry(method) || inventory.callers(method).isEmpty()) entries.add(method);
        }
        return entries;
    }

    /** Compare the live Spring MVC registry, including aliases, with the compiled handler identities. */
    static java.util.Map<String, String> registrations(OperationInventory inventory) throws MojoFailureException {
        var handlers = new java.util.TreeMap<String, String>();
        for (var method : inventory.routes) {
            var annotations = inventory.methods.get(method).visibleAnnotations;
            if (annotations == null || annotations.stream().noneMatch(a ->
                    a.desc.startsWith(MAPPING) && a.desc.endsWith("Mapping;"))) continue;
            if (handlers.put(route(inventory, method), method.display() + method.desc()) != null) {
                throw unsupported(method);
            }
        }
        return handlers;
    }

    static String route(OperationInventory inventory, Method method) throws MojoFailureException {
        String prefix = "";
        var annotations = inventory.classes.get(method.owner()).visibleAnnotations;
        if (annotations != null) {
            for (var annotation : annotations) {
                if (annotation.desc.equals(MAPPING + "RequestMapping;")) prefix = path(annotation, method);
            }
        }
        var mappings = inventory.methods.get(method).visibleAnnotations;
        if (mappings == null) throw unsupported(method);
        String route = null;
        for (var annotation : mappings) {
            if (!annotation.desc.startsWith(MAPPING) || !annotation.desc.endsWith("Mapping;")) continue;
            String verb = annotation.desc.substring(MAPPING.length(), annotation.desc.length() - "Mapping;".length());
            String path = prefix + path(annotation, method);
            if (!Set.of("Get", "Post", "Put", "Patch", "Delete").contains(verb)
                    || !path.matches("/(?:[a-zA-Z0-9_./-]|\\{\\w+})*")
                    || route != null) throw unsupported(method);
            route = verb.toUpperCase(Locale.ROOT) + " " + path;
        }
        if (route == null) throw unsupported(method);
        return route;
    }

    private static String path(AnnotationNode annotation, Method method) throws MojoFailureException {
        if (annotation.values == null) return "";
        String path = null;
        for (int i = 0; i < annotation.values.size(); i += 2) {
            String key = (String) annotation.values.get(i);
            if (key.equals("name")) continue;
            if (!(annotation.values.get(i + 1) instanceof List<?> values) || values.size() != 1) throw unsupported(method);
            if (key.equals("produces") || key.equals("consumes")) continue;
            if (path != null || !Set.of("path", "value").contains(key)) throw unsupported(method);
            path = values.getFirst().toString();
        }
        return path == null ? "" : path;
    }

    private static MojoFailureException unsupported(Method method) {
        return new MojoFailureException("SK006: cannot establish protected entry point " + method.display()
                + "; use an unambiguous Spring HTTP mapping or qualify a matching proof adapter");
    }
}
