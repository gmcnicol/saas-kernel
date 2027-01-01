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
                    if (inventory.routes.contains(method)) {
                        for (String route : routes(inventory, method)) routes.add("HTTP:" + route);
                    }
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
        var dispatch = new HashSet<String>();
        for (var method : inventory.routes) {
            var annotations = inventory.methods.get(method).visibleAnnotations;
            if (annotations == null || annotations.stream().noneMatch(a ->
                    a.desc.startsWith(MAPPING) && a.desc.endsWith("Mapping;"))) continue;
            for (String route : routes(inventory, method)) {
                // Two presence tests can both hold, and Accept: */* cannot choose between response formats.
                String shape = route.replaceAll("\\{\\w+}", "{}").replaceFirst(";r=.*", "")
                        .replaceFirst(";p=[^;]+", ";p").replace(";mvc1", "");
                if (!dispatch.add(shape)) throw unsupported(method);
                handlers.put(route, method.display() + method.desc());
            }
        }
        return handlers;
    }

    static Set<String> routes(OperationInventory inventory, Method method) throws MojoFailureException {
        List<String> prefixes = List.of("");
        var annotations = inventory.classes.get(method.owner()).visibleAnnotations;
        if (annotations != null) {
            for (var annotation : annotations) {
                if (annotation.desc.equals(MAPPING + "RequestMapping;")) {
                    prefixes = new Mapping(annotation, method, true).paths;
                }
            }
        }
        var mappings = inventory.methods.get(method).visibleAnnotations;
        if (mappings == null) throw unsupported(method);
        var routes = new TreeSet<String>();
        for (var annotation : mappings) {
            if (!annotation.desc.startsWith(MAPPING) || !annotation.desc.endsWith("Mapping;")) continue;
            if (!routes.isEmpty()) throw unsupported(method);
            var mapping = new Mapping(annotation, method, false);
            for (String prefix : prefixes) for (String path : mapping.paths) {
                String full = prefix + path;
                if (!full.matches("/(?:[a-zA-Z0-9_./-]|\\{\\w+})*") || full.contains("//")) throw unsupported(method);
                for (String verb : mapping.verbs) for (String media : mapping.consumes) {
                    String conditions = mapping.parameter + media + mapping.produces;
                    String route = verb + " " + full + (conditions.isEmpty() ? "" : ";mvc1" + conditions);
                    if (!routes.add(route) || routes.size() > 64) throw unsupported(method);
                }
            }
        }
        if (routes.isEmpty()) throw unsupported(method);
        return routes;
    }

    // Read only direct annotation values. Do not load Spring or Application classes into Maven.
    private static final class Mapping {
        private static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS");
        private static final String MEDIA = "[a-z0-9.+-]+/[a-z0-9.+-]+";
        private List<String> paths = List.of("");
        private final Set<String> verbs = new TreeSet<>();
        private String parameter = "";
        private List<String> consumes = List.of("");
        private String produces = "";

        Mapping(AnnotationNode annotation, Method method, boolean prefix) throws MojoFailureException {
            String kind = annotation.desc.substring(MAPPING.length(), annotation.desc.length() - "Mapping;".length());
            if (!kind.equals("Request")) {
                String verb = kind.toUpperCase(Locale.ROOT);
                if (!METHODS.contains(verb)) throw unsupported(method);
                verbs.add(verb);
            }
            boolean pathSet = false;
            if (annotation.values == null) return;
            for (int i = 0; i < annotation.values.size(); i += 2) {
                String key = (String) annotation.values.get(i);
                if (key.equals("name")) continue;
                if (!(annotation.values.get(i + 1) instanceof List<?> values) || values.isEmpty() || values.size() > 16)
                    throw unsupported(method);
                if (key.equals("path") || key.equals("value")) {
                    if (pathSet) throw unsupported(method);
                    pathSet = true;
                    paths = values.stream().map(Object::toString).toList();
                } else if (prefix) {
                    throw unsupported(method);
                } else if (key.equals("method") && kind.equals("Request")) {
                    for (Object value : values) {
                        if (!(value instanceof String[] pair) || !pair[0].equals(MAPPING + "RequestMethod;")
                                || !METHODS.contains(pair[1]) || !verbs.add(pair[1])) throw unsupported(method);
                    }
                } else if (key.equals("params") && values.size() == 1
                        && values.getFirst().toString().matches("[A-Za-z0-9_.-]+")) {
                    parameter = ";p=" + values.getFirst();
                } else if (key.equals("consumes") || key.equals("produces")) {
                    var media = new TreeSet<String>();
                    for (Object value : values) {
                        if (!value.toString().matches(MEDIA) || !media.add(value.toString())) throw unsupported(method);
                    }
                    if (key.equals("consumes")) consumes = media.stream().map(value -> ";c=" + value).toList();
                    else if (media.size() == 1) produces = ";r=" + media.getFirst();
                    else throw unsupported(method);
                } else throw unsupported(method);
            }
        }
    }

    private static MojoFailureException unsupported(Method method) {
        return new MojoFailureException("SK006: cannot establish protected entry point " + method.display()
                + "; use an unambiguous Spring HTTP mapping or qualify a matching proof adapter");
    }
}
