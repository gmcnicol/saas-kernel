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
        report.setProperty("operation-proof.version", "1");
        var inventory = application.inventory();
        var sites = new TreeMap<String, OperationInventory.Call>();
        for (var call : inventory.calls.values()) {
            if (!RouteChecks.protectedCall(inventory, call)) continue;
            var entries = RouteChecks.entries(inventory, call);
            if (entries.isEmpty()) throw missing(call.site());
            for (var entry : entries) {
                String site = entry.display() + " -> " + call.site();
                if (!inventory.routes.contains(entry) || inventory.jobs.contains(entry)) throw missing(site);
                String route = RouteChecks.route(inventory, entry);
                if (sites.put(route, call) != null) throw missing(route + " " + site);
            }
        }

        var versions = new TreeMap<String, String>();
        var actions = new TreeMap<String, String[]>();
        for (String key : index.stringPropertyNames()) {
            String[] fields = index.getProperty(key).split("\\|", -1);
            if (key.startsWith("type.")) versions.put(fields[0], fields[2]);
            if (key.startsWith("action.")) actions.put(fields[0], fields);
        }
        var factories = new TreeMap<String, String>();
        application.operationBindings().forEach((instruction, role) -> {
            var factory = inventory.calls.get(instruction).caller();
            factories.put(role.kind() + ":" + role.identity(), factory.display() + factory.desc());
        });
        var mappings = sites.isEmpty() ? Map.<String, String>of() : application.httpRegistrations();
        var cases = new TreeMap<String, List<Required>>();
        int number = 0;
        for (var entry : sites.entrySet()) {
            String route = entry.getKey();
            var call = entry.getValue();
            String site = route + " " + call.site();
            boolean worker = call.target().name().equals("accept") && route.startsWith("POST ")
                    && org.objectweb.asm.Type.getArgumentTypes(call.target().desc()).length == 5;
            boolean present = call.target().name().equals("present") && route.startsWith("GET ");
            if (!inventory.is(call.target().owner(), APP + "Kernel") || !(worker || present)) throw missing(site);
            for (var action : actions.values()) {
                String name = action[0];
                String handler = factories.get("HANDLER:" + name);
                if (handler == null) continue;
                if (action[3].contains(",")) throw missing(site + " " + name);
                String policy = factories.get("APPLICABILITY:" + name);
                String projector = factories.get("PROJECTOR:" + action[3]);
                if (policy == null || projector == null) throw missing(site + " " + name);
                String key = "operation-proof." + number++ + ".";
                String mode = worker ? "accept-worker" : "present";
                String expected = "anonymous,tenant,actor,stale-source,exact-output,no-extra-effects,"
                        + (worker ? "changed-authority,replay,live-lease,reclaim,retry,commit" : "bound-offer");
                var targets = targets(report, action[3], worker);
                String id = String.join("|", route, mappings.get(route), mode, name,
                        action[1] + "@" + versions.get(action[1]), action[2] + "@" + versions.get(action[2]),
                        action[3] + "@" + versions.get(action[3]), policy, handler, projector,
                        report.getProperty("semantic-pack.checksum"), report.getProperty("authorisation.checksum"),
                        targets.toString());
                report.setProperty(key + "case", id);
                report.setProperty(key + "site", site);
                report.setProperty(key + "expected", expected);
                report.setProperty(key + "outcome", "unverified");
                cases.computeIfAbsent(route, ignored -> new ArrayList<>()).add(
                        new Required(key, site + " " + mode + " " + name + " " + targets, id));
            }
            if (!cases.containsKey(route)) throw missing(site);
        }
        return cases;
    }

    private static Set<String> targets(Properties report, String event, boolean worker) {
        var tables = new TreeSet<String>();
        for (String key : report.stringPropertyNames()) {
            if (!key.startsWith("operation.") || !key.endsWith(".roles")) continue;
            String roles = report.getProperty(key);
            if (roles.startsWith("readState:") || worker && (roles.startsWith("saveCandidate:")
                    || List.of(roles.split(",")).contains("PROJECTOR:" + event))) {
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
