package io.github.gmcnicol.taxi;

import static io.github.gmcnicol.taxi.OperationInventory.APP;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.apache.maven.plugin.MojoFailureException;

/** The verifier, not the HTTP fixture, selects reachable modes and active Actions. */
final class OperationProof {
    record Required(String key, String site, String evidence) {}

    static Map<String, List<Required>> required(ApplicationChecks application, Properties index, Properties report)
            throws MojoFailureException {
        report.setProperty("operation-proof.version", "2");
        var inventory = application.inventory();
        var sites = new TreeMap<String, OperationInventory.Call>();
        for (var call : inventory.calls.values()) {
            if (!RouteChecks.protectedCall(inventory, call)) continue;
            var entries = RouteChecks.entries(inventory, call);
            if (entries.isEmpty()) throw missing(call.site());
            for (var entry : entries) {
                String site = entry.display() + " -> " + call.site();
                if (!inventory.routes.contains(entry) || inventory.jobs.contains(entry) || inventory.beans.contains(entry)
                        || call.reference() || !entry.equals(call.caller()) || !inventory.callers(entry).isEmpty()) {
                    // A single live dispatch cannot prove alternative calls through a shared helper or callback.
                    throw missing(site);
                }
                for (String route : RouteChecks.routes(inventory, entry)) {
                    if (sites.put(route, call) != null) throw missing(route + " " + site);
                }
            }
        }

        var versions = new TreeMap<String, String>();
        var actions = new TreeMap<String, String[]>();
        var active = new TreeSet<String>();
        for (String key : index.stringPropertyNames()) {
            String[] fields = index.getProperty(key).split("\\|", -1);
            if (key.startsWith("type.")) versions.put(fields[0], fields[2]);
            if (key.startsWith("action.")) actions.put(fields[0], fields);
            if (key.startsWith("slot.") && fields[0].equals("HANDLER")) active.add(fields[1]);
        }
        var factories = new TreeMap<String, String>();
        var implementations = new TreeMap<String, String>();
        application.operationBindings().forEach((instruction, role) -> {
            var factory = inventory.calls.get(instruction).caller();
            String key = role.kind() + ":" + role.identity();
            factories.put(key, factory.display() + factory.desc());
            implementations.put(key, role.implementation().display() + role.implementation().desc());
        });
        var mappings = sites.isEmpty() ? Map.<String, String>of() : application.httpRegistrations();
        boolean scoped = "2".equals(report.getProperty("profile.schema"));
        var routes = new TreeMap<String, List<String>>();
        if (scoped) {
            for (String name : active) {
                var action = actions.get(name);
                if (action == null) throw missing(name);
                var assigned = List.of(report.getProperty("profile.operations." + name, "").split(",", -1));
                if (!sites.keySet().containsAll(assigned) || new TreeSet<>(assigned).size() != assigned.size()
                        || assigned.stream().noneMatch(route -> route.startsWith("POST "))) throw missing(name + " routes");
                routes.put(name, assigned);
                var scope = report.getProperty("profile.scope." + action[1], "").split(",", -1);
                if (scope.length < 4 || scope[0].equals(scope[1])) throw missing(name + " scope");
            }
        }
        var cases = new TreeMap<String, List<Required>>();
        int number = 0;
        for (var entry : sites.entrySet()) {
            String route = entry.getKey();
            var call = entry.getValue();
            String site = route + " " + call.site();
            boolean worker = call.target().name().equals("accept") && route.startsWith("POST ")
                    && call.target().desc().equals("(Ljava/lang/String;L" + APP + "Principal;Ljava/util/UUID;Ljava/util/UUID;L"
                            + APP + "TypedCandidatePayload;)L" + APP + "Intent;");
            boolean present = call.target().name().equals("present") && route.startsWith("GET ")
                    && call.target().desc().equals("(Ljava/lang/String;Ljava/util/UUID;L" + APP + "Principal;Ljava/time/Instant;L"
                            + APP + "ProjectionType;)L" + APP + "TypedPresentationEnvelope;");
            if (!call.target().owner().equals(APP + "Kernel") || !(worker || present)) throw missing(site);
            String projection = scoped && present ? application.descriptor(call.argument(4), "TYPE", "PROJECTION") : null;
            if (scoped && present && projection == null) throw missing(site + " presentation projection");
            for (String name : active) {
                var action = actions.get(name);
                if (scoped) {
                    // Generic acceptance takes any active Action. Presentation is bounded by its generated Projection.
                    boolean reachable = worker || action[1].equals(projection);
                    if (routes.get(name).contains(route) != reachable) throw missing(site + " " + name + " route assignment");
                    if (!reachable) continue;
                }
                String handler = factories.get("HANDLER:" + name);
                if (action == null || handler == null || !scoped && action[3].contains(",")) throw missing(site + " " + name);
                String policy = factories.get("APPLICABILITY:" + name);
                var allowed = List.of(action[3].split(",", -1));
                var events = scoped ? List.of(report.getProperty("profile.events." + name, "").split(",", -1)) : allowed;
                if (policy == null || !allowed.containsAll(events) || !events.containsAll(allowed)) throw missing(site + " " + name);
                var projectors = new ArrayList<String>();
                var eventTypes = new ArrayList<String>();
                for (String event : events) {
                    String projector = factories.get("PROJECTOR:" + event);
                    if (projector == null || !versions.containsKey(event)) throw missing(site + " " + name);
                    projectors.add(projector);
                    eventTypes.add(event + "@" + versions.get(event));
                }
                String key = "operation-proof." + number++ + ".";
                String mode = worker ? "accept-worker" : "present";
                String expected = "anonymous,tenant,actor," + (worker
                        ? "tenant-only,changed-authority,stale-source,stale-retry,obsolete-authority-retry,exact-output,"
                                + "no-extra-effects,replay,conflict,live-lease,reclaim,projection-rollback,retry,commit,audit,idempotent"
                        : "stale-pack,stale-source,exact-output,no-extra-effects,fresh-bound-offer");
                var targets = targets(report, events, worker);
                if (scoped) {
                    var scope = report.getProperty("profile.scope." + action[1]).split(",");
                    var expectedTargets = worker ? Set.of(scope[0], scope[1]) : Set.of(scope[0]);
                    if (!targets.containsAll(expectedTargets)) throw missing(site + " " + name + " targets");
                    // WriteChecks reconciles the shared workflow callbacks globally and each projector by Event.
                    targets.retainAll(expectedTargets);
                    report.setProperty(key + "scope", action[1]);
                }
                if (targets.isEmpty() || !report.containsKey("semantic-pack.checksum")
                        || !report.containsKey("authorisation.checksum")) throw missing(site + " " + name + " inputs/targets");
                String id = String.join("|", route, mappings.get(route), mode, name,
                        action[1] + "@" + versions.get(action[1]), action[2] + "@" + versions.get(action[2]),
                        String.join(",", eventTypes), policy, handler, String.join(",", projectors),
                        report.getProperty("semantic-pack.checksum"), report.getProperty("authorisation.checksum"),
                        targets.toString());
                report.setProperty(key + "case", id);
                report.setProperty(key + "site", site);
                report.setProperty(key + "destination", worker ? "HTTP:text/event-stream" : "HTTP:text/html");
                if (report.containsKey("run")) {
                    for (String input : List.of("module", "run", "application", "test-classpath", "semantic-index",
                            "profile.id", "profile.version", "profile.sha256", "profile.approval", "profile.provenance")) {
                        if (!report.containsKey(input)) throw missing(site + " " + input);
                        report.setProperty(key + input, report.getProperty(input));
                    }
                }
                report.setProperty(key + "mode", mode);
                report.setProperty(key + "target", targets.toString());
                report.setProperty(key + "APPLICABILITY", implementations.get("APPLICABILITY:" + name));
                report.setProperty(key + "HANDLER", implementations.get("HANDLER:" + name));
                report.setProperty(key + "PROJECTOR", String.join(",", events.stream()
                        .map(event -> implementations.get("PROJECTOR:" + event)).toList()));
                report.setProperty(key + "expected", expected);
                report.setProperty(key + "outcome", "unverified");
                cases.computeIfAbsent(route, ignored -> new ArrayList<>()).add(
                        new Required(key, site + " " + mode + " " + name + " " + targets, id + "|" + expected));
            }
            if (!cases.containsKey(route)) throw missing(site);
        }
        return cases;
    }

    private static Set<String> targets(Properties report, List<String> events, boolean worker) {
        var tables = new TreeSet<String>();
        for (String key : report.stringPropertyNames()) {
            if (!key.startsWith("operation.") || !key.endsWith(".roles")) continue;
            String roles = report.getProperty(key);
            if (roles.startsWith("readState:") || worker && (roles.startsWith("saveCandidate:")
                    || roles.startsWith("readCandidate:") || roles.startsWith("discardCandidate:")
                    || events.stream().anyMatch(event -> List.of(roles.split(",")).contains("PROJECTOR:" + event)))) {
                String table = report.getProperty(key.replace(".roles", ".target"));
                if (!table.isEmpty()) tables.add(table);
            }
        }
        return tables;
    }

    static MojoFailureException missing(String site) {
        return new MojoFailureException("SK009: missing operation proof for " + site
                + "; exercise this path and execution mode with a matching Kernel proof adapter");
    }
}
