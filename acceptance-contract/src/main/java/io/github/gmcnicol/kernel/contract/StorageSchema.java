package io.github.gmcnicol.kernel.contract;

import static org.junit.jupiter.api.Assertions.fail;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.springframework.jdbc.core.JdbcTemplate;

/** PostgreSQL adapter. Compare with a Kernel-only installation, not a second copy of Application DDL. */
final class StorageSchema {
    private StorageSchema() {}

    // Keys are safe diagnostic locations. Never print definitions, settings, or row contents.
    static Map<String, String> observe(JdbcTemplate db) {
        var facts = new TreeMap<String, String>();
        db.query("""
                WITH ns AS (SELECT oid, nspname, nspowner, nspacl FROM pg_namespace
                            WHERE nspname !~ '^pg_' AND nspname <> 'information_schema'),
                rel AS (SELECT c.*, nspname || '.' || relname AS path FROM pg_class c
                        JOIN ns ON ns.oid = relnamespace WHERE relkind NOT IN ('i','I'))
                SELECT 'schema ' || nspname, concat_ws(':', nspowner::regrole, nspacl) FROM ns
                UNION ALL SELECT 'relation ' || path,
                    concat_ws(':', relkind, relowner::regrole, relrowsecurity, relforcerowsecurity, relpersistence, reloptions, relispartition)
                    FROM rel
                UNION ALL SELECT 'grant ' || path || ' to ' || grantee::regrole || ' ' || privilege_type,
                    concat_ws(':', grantor::regrole, is_grantable) FROM rel, aclexplode(relacl)
                    WHERE grantee <> relowner
                UNION ALL SELECT 'column ' || path || '.' || attname,
                    concat_ws(':', format_type(atttypid, atttypmod), attnotnull, attidentity, attgenerated,
                              pg_get_expr(adbin, adrelid))
                    FROM rel JOIN pg_attribute a ON attrelid = rel.oid
                    LEFT JOIN pg_attrdef ON adrelid = attrelid AND adnum = attnum
                    WHERE attnum > 0 AND NOT attisdropped
                UNION ALL SELECT 'column grant ' || path || '.' || attname, attacl::text FROM rel
                    JOIN pg_attribute ON attrelid = rel.oid WHERE attacl IS NOT NULL
                UNION ALL SELECT 'policy ' || schemaname || '.' || tablename || '.' || policyname,
                    concat_ws(':', permissive, roles, cmd, qual, with_check) FROM pg_policies
                UNION ALL SELECT 'constraint ' || path || ' ' || conname, pg_get_constraintdef(c.oid)
                    FROM rel JOIN pg_constraint c ON conrelid = rel.oid
                UNION ALL SELECT 'index ' || path || ' ' || c.relname,
                    concat_ws(':', pg_get_indexdef(indexrelid), indisvalid, indisready, c.reloptions)
                    FROM rel JOIN pg_index ON indrelid = rel.oid JOIN pg_class c ON c.oid = indexrelid
                UNION ALL SELECT 'trigger ' || path || '.' || tgname, concat_ws(':', tgenabled, pg_get_triggerdef(t.oid))
                    FROM rel JOIN pg_trigger t ON tgrelid = rel.oid WHERE NOT tgisinternal
                UNION ALL SELECT 'event trigger ' || evtname, concat_ws(':', evtenabled, evtevent, evttags, evtfoid::regproc)
                    FROM pg_event_trigger
                UNION ALL SELECT 'extension ' || extname, extversion FROM pg_extension
                UNION ALL SELECT 'foreign server ' || srvname, srvowner::regrole::text FROM pg_foreign_server
                UNION ALL SELECT 'publication ' || pubname, pubowner::regrole::text FROM pg_publication
                UNION ALL SELECT 'subscription ' || subname, subowner::regrole::text FROM pg_subscription
                UNION ALL SELECT 'large object ' || oid, lomowner::regrole::text FROM pg_largeobject_metadata
                UNION ALL SELECT 'rule ' || path || '.' || rulename, pg_get_ruledef(r.oid)
                    FROM rel JOIN pg_rewrite r ON ev_class = rel.oid
                UNION ALL SELECT 'routine ' || p.oid::regprocedure,
                    concat_ws(':', proowner::regrole, proacl, proconfig, prosecdef, prosrc)
                    FROM pg_proc p JOIN ns ON pronamespace = ns.oid
                UNION ALL SELECT 'role ' || rolname, concat_ws(':', rolsuper, rolinherit, rolcreaterole,
                    rolcreatedb, rolcanlogin, rolreplication, rolbypassrls, rolconfig) FROM pg_roles
                UNION ALL SELECT 'membership ' || roleid::regrole || ' to ' || member::regrole,
                    concat_ws(':', grantor::regrole, admin_option, inherit_option, set_option) FROM pg_auth_members
                UNION ALL SELECT 'database ' || datname, concat_ws(':', datdba::regrole, datacl) FROM pg_database
                UNION ALL SELECT 'settings ' || setdatabase || '/' || setrole, setconfig::text FROM pg_db_role_setting
                UNION ALL SELECT 'default grant ' || defaclrole::regrole || '/' || defaclnamespace || '/' || defaclobjtype::text,
                    defaclacl::text FROM pg_default_acl
                """, row -> {
            String location = row.getString(1);
            if (facts.put(location, row.getString(2)) != null) fail("SK007 ambiguous object at " + location);
        });
        return facts;
    }

    static void verifyClean(JdbcTemplate kernelOnly, JdbcTemplate clean, StorageLifecycleContract.Scope scope) {
        var facts = observe(kernelOnly);
        String owner = kernelOnly.queryForObject("SELECT current_user", String.class);
        table(facts, owner, "flyway_application_schema_history", false, "", "");
        table(facts, owner, scope.projection(), true, "SELECT", "SELECT INSERT UPDATE");
        table(facts, owner, scope.history(), true, "SELECT INSERT", "SELECT UPDATE DELETE");
        scope.additional().forEach((name, role) -> {
            switch (role) {
                case PRIVATE -> table(facts, owner, name, false, "", "");
                case WORKER_INSERT -> table(facts, owner, name, true, "SELECT", "SELECT INSERT");
            }
        });
        String keys = "(tenant_id, " + scope.subject() + ")";
        facts.put("constraint public." + scope.history() + " " + scope.history() + "_tenant_id_" + scope.subject() + "_fkey",
                "FOREIGN KEY " + keys + " REFERENCES " + scope.projection() + keys + " ON DELETE CASCADE");
        // Replay only after byte verification. Derive column, index and local constraint shape
        // independently of the running Application; grants, policies and cascade still require explicit roles.
        StorageUpgrade.application(kernelOnly, "latest");
        observe(kernelOnly).forEach((key, definition) -> {
            if (key.startsWith("column public.") || key.startsWith("index public.")
                    || key.startsWith("constraint public.") && !definition.startsWith("FOREIGN KEY"))
                facts.put(key, definition);
        });
        verify(facts, observe(kernelOnly));
        StorageUpgrade.kernel(kernelOnly, "latest");
        verify(observe(kernelOnly), observe(clean));
    }

    private static void table(Map<String, String> facts, String owner, String name, boolean scoped,
                              String runtime, String worker) {
        String path = "public." + name;
        facts.put("relation " + path, "r:" + owner + (scoped ? ":t:t:p:f" : ":f:f:p:f"));
        if (scoped) {
            String tenant = "(tenant_id = current_setting('kernel.tenant_id'::text, true))";
            facts.put("policy " + path + ".tenant_isolation", "PERMISSIVE:{public}:ALL:" + tenant + ":" + tenant);
        }
        Map.of("kernel_runtime", runtime, "kernel_worker", worker).forEach((role, grants) -> {
            if (!grants.isEmpty()) for (String grant : grants.split(" "))
                facts.put("grant " + path + " to " + role + " " + grant, owner + ":f");
        });
    }

    static void verify(Map<String, String> expected, Map<String, String> actual) {
        actual.forEach((location, definition) -> {
            if (!definition.equals(expected.get(location)))
                fail("SK007 unsupported storage effect at " + location + "; remove or review its ownership and lifecycle");
        });
        expected.keySet().stream().filter(key -> !actual.containsKey(key)).findFirst()
                .ifPresent(key -> fail("SK007 missing reviewed storage at " + key + "; restore its reviewed definition"));
    }

    static void requireUpgrades(List<String> required, Set<String> completed) {
        for (String version : completed) if (!required.contains(version))
            fail("SK007 unsupported predecessor Application V" + version + "; use only the reviewed predecessor list");
        for (String version : required) if (!completed.contains(version))
            fail("SK007 missing upgrade from Application V" + version + "; migrate and verify this predecessor");
    }
}
