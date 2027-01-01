"""Single-variable mutations of disposable Maven consumers. Never applied to source checkouts."""
from difflib import unified_diff
from pathlib import Path
import shutil
import xml.etree.ElementTree as ET

JAVA = Path('src/main/java/io/github/gmcnicol/ledgerling')
TEST = Path('src/test/java/io/github/gmcnicol/ledgerling')


def replace(path, before, after):
    text = path.read_text()
    if text.count(before) != 1:
        raise ValueError(f'Fixture no longer matches {path.name}: {before}')
    path.write_text(text.replace(before, after))


def evidence_diff(base, app, output):
    with output.open('w') as patch:
        for original in sorted((base / 'src/main/resources/db/application/migration').glob('*.sql')):
            relative = original.relative_to(base)
            if not (app / relative).exists():
                patch.writelines(unified_diff(original.read_text().splitlines(True), [],
                                              'a/' + app.name + '/' + str(relative), '/dev/null'))
        for path in sorted(app.parent.rglob('*')):
            if not path.is_file() or '.mvn' in path.parts or 'target' in path.parts:
                continue
            previous = base / path.relative_to(app) if path.is_relative_to(app) else None
            if path.suffix not in ('.java', '.sql', '.xml', '.py', '.taxi', '.cedar'):
                continue
            old = previous.read_text() if previous and previous.is_file() else ''
            current = path.read_text()
            if old != current:
                name = str(path.relative_to(app.parent))
                patch.writelines(unified_diff(old.splitlines(True), current.splitlines(True), 'a/' + name, 'b/' + name))


def external_module(app, write):
    """A real second Maven module, unrelated group, not a package copied into target/classes."""
    parent = app.parent
    helper = parent / 'helper/src/main/java/external/ActionHelper.java'
    helper.parent.mkdir(parents=True)
    gav = '<groupId>acceptance.fixture</groupId><artifactId>operation-helper</artifactId><version>1</version>'
    (parent / 'pom.xml').write_text(f'''<project><modelVersion>4.0.0</modelVersion>
  <groupId>acceptance.fixture</groupId><artifactId>pair</artifactId><version>1</version><packaging>pom</packaging>
  <modules><module>helper</module><module>{app.name}</module></modules>
</project>
''')
    boot = ET.parse(app / 'pom.xml').findtext('{*}parent/{*}version')
    (parent / 'helper/pom.xml').write_text(f'''<project><modelVersion>4.0.0</modelVersion>
  <parent><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-parent</artifactId>
    <version>{boot}</version><relativePath/></parent>
  {gav}
  <properties><java.version>25</java.version></properties>
  <dependencies><dependency><groupId>org.springframework</groupId><artifactId>spring-jdbc</artifactId></dependency></dependencies>
</project>
''')
    pom = app / 'pom.xml'
    tree = ET.parse(pom)
    tree.find('{*}dependencies').append(ET.fromstring(f'<dependency>{gav}</dependency>'))
    tree.write(pom, encoding='utf-8', xml_declaration=True)
    config = app / JAVA / 'TypedLedgerlingSemanticConfiguration.java'
    update = 'jdbc.update("UPDATE shared_history SET applied = true WHERE tenant_id = ? AND intent_id = ?", tenantId, intentId);'
    replace(config, update, 'external.ActionHelper.apply(jdbc, tenantId, intentId);')
    controller = app / JAVA / 'LedgerlingPresentationController.java'
    replace(controller, 'return presentation.render(kernel.present(', 'return external.ActionHelper.format(presentation.render(kernel.present(')
    replace(controller, 'ProjectProjection.TYPE)).html();', 'ProjectProjection.TYPE)).html());')
    extra = ''
    if write:
        _, _, role, sql = write
        extra = f'''
    public static void extra(JdbcTemplate jdbc, String tenantId, String projectId, String value) {{
        jdbc.execute("SET LOCAL ROLE {role}");
        jdbc.queryForObject("SELECT set_config('kernel.tenant_id', ?, true)", String.class, tenantId);
        jdbc.update("{sql}", tenantId, projectId, value);
    }}
'''
        anchor = '    @GetMapping(path = "/presentation/ledgerling"'
        replace(controller, anchor, '''    @org.springframework.beans.factory.annotation.Autowired private org.springframework.jdbc.core.JdbcTemplate jdbc;
    @org.springframework.beans.factory.annotation.Autowired private org.springframework.transaction.support.TransactionTemplate tx;
    @org.springframework.beans.factory.annotation.Autowired private jakarta.servlet.http.HttpServletRequest request;

''' + anchor)
        anchor = '        return external.ActionHelper.format('
        replace(controller, anchor, '''        String project = request.getParameter("extraProject");
        if (project != null) tx.executeWithoutResult(status -> external.ActionHelper.extra(
                jdbc, caller.tenant(), project, request.getParameter("value")));
''' + anchor)
    helper.write_text(f'''package external;
import org.springframework.jdbc.core.JdbcTemplate;
public final class ActionHelper {{
    public static String format(String html) {{ return html.stripTrailing(); }}
    public static void apply(JdbcTemplate jdbc, String tenantId, java.util.UUID intentId) {{
        {update}
    }}
{extra}}}
''')


def workflows(app, shipping):
    """Disposable greenfield consumer. Only the second version adds a shipping workflow."""
    fixtures = Path(__file__).with_name('conformance')
    resources = app / 'src/main/resources'
    migrations = resources / 'db/application/migration'
    storage = app / TEST / 'StorageLifecycleTests.java'
    http = app / TEST / 'ApplicationBootTests.java'
    for path in migrations.glob('V*.sql'):
        path.unlink()
    shutil.copyfile(fixtures / 'V1__filing.sql', migrations / 'V1__filing.sql')
    replace(storage, '15843507, 373994361, 1011613812, 1887364429',
            '-1206339549, 1736697747' if shipping else '-1206339549')
    replace(storage, 'public Scope scope() {', '''@Autowired org.springframework.transaction.PlatformTransactionManager transactions;
    public io.github.gmcnicol.kernel.contract.ExactIntentExecutionContract.CallerTransactions storageTransactions() {
        return io.github.gmcnicol.kernel.contract.ExactIntentExecutionContract.springTransactions(transactions);
    }

    public Scope scope() {''')
    if not shipping:
        replace(http, "from flyway_application_schema_history where version = '2'",
                "from flyway_application_schema_history where script = 'V1__filing.sql'")
        return
    shutil.copyfile(fixtures / 'history-v1.tsv', app / 'src/test/resources/history-v1.tsv')
    shutil.copyfile(fixtures / 'V2__parcel.sql', migrations / 'V2__parcel.sql')
    with (resources / 'semantic-pack/schema.taxi').open('a') as schema:
        schema.write((fixtures / 'parcel.taxi').read_text())
    with (resources / 'authorisation/schema.cedar').open('a') as schema:
        schema.write("""
entity ParcelId = { packed: Bool };
action "typed/v1/io.github.gmcnicol.ledgerling.ParcelProjection.packed" appliesTo {
    principal: [Staff, Client], resource: [ParcelId]
};
action "typed/v1/io.github.gmcnicol.ledgerling.ShippingActions.ship" appliesTo {
    principal: [Staff, Client], resource: [ParcelId]
};
""")
    configuration = app / JAVA / 'TypedLedgerlingSemanticConfiguration.java'
    for path, fragment in ((configuration, 'parcel-configuration'), (http, 'parcel-http')):
        replace(path, 'import io.github.gmcnicol.ledgerling.bindings.io.github.gmcnicol.ledgerling.FilingProjection;',
                'import io.github.gmcnicol.ledgerling.bindings.io.github.gmcnicol.ledgerling.*;')
        replace(path, '\n}\n', (fixtures / (fragment + '.java.inc')).read_text() + '}\n')

    data = app / JAVA / 'LedgerlingWorkflowData.java'
    replace(data, 'if (type != FilingProjection.TYPE)', '''if (type == ParcelProjection.TYPE)
            return jdbc.query("SELECT * FROM parcel WHERE tenant_id=? AND parcel_id=?",
                    (row, n) -> new TypedProjectedState<>(tenant, subject, row.getLong("state_version"), type,
                            type.javaType().cast(new ParcelProjection(new ParcelId(subject.externalId()),
                                    row.getBoolean("packed"), row.getBoolean("sent")))), tenant, subject.externalId())
                    .stream().findFirst();
        if (type != FilingProjection.TYPE)''')
    replace(data, 'String receivedAt = null;', '''if (payload.actionType() == ShippingActions.SHIP) {
            var input = ShipParcel.class.cast(payload.value());
            jdbc.update("INSERT INTO shipment(tenant_id, intent_id, parcel_id, tracking_code, express) VALUES (?,?,?,?,?)",
                    tenant, intent, subject.id(), input.trackingCode(), input.express());
            return;
        }
        String receivedAt = null;''')
    replace(data, 'return jdbc.queryForObject("""', '''if (action == ShippingActions.SHIP)
            return jdbc.queryForObject("SELECT tracking_code, express FROM shipment WHERE tenant_id=? AND intent_id=? AND NOT applied",
                    (row, n) -> action.candidateType().javaType().cast(new ShipParcel(row.getString(1), row.getBoolean(2))),
                    tenant, intent);
        return jdbc.queryForObject("""''')
    replace(data, 'jdbc.update("DELETE FROM ledger_filing_change', '''jdbc.update("DELETE FROM shipment WHERE tenant_id=? AND intent_id=? AND NOT applied", tenant, intent);
        jdbc.update("DELETE FROM ledger_filing_change''')
    replace(http, 'var projector = action == LedgerlingActions.', '''var projector = action == ShippingActions.SHIP ? shipProjector
                : action == LedgerlingActions.''')
    replace(http, 'public Scenario prepare(String route, ActionType<?, ?, ?> action) {',
            '''public Scenario prepare(String route, ActionType<?, ?, ?> action) {
        if (action == ShippingActions.SHIP) return shipping(route);''')
    replace(storage, 'public List<Sample> samples() {', '''public Scope scope(Sample sample) {
        return sample.payload().actionType() == ShippingActions.SHIP
                ? new Scope("parcel", "shipment", "parcel_id", "applied", scope().additional(), scope().migrationChecksums())
                : scope();
    }

    public List<Sample> samples() {
        String code = UUID.randomUUID().toString();''')
    replace(storage, 'scope().projection()));', '''scope().projection()),
                new Sample(ShippingActions.SHIP.candidate(new ShipParcel(code, true)), "tracking_code", code,
                        "trackingCode", code, "shipment", List.of(new Component("express", "express", true))));''')
    replace(storage, 'boolean outstanding =', '''if (sample.payload().actionType() == ShippingActions.SHIP) {
            db.update("INSERT INTO parcel(tenant_id, parcel_id) VALUES (?, ?)", tenant, subject);
            return;
        }
        boolean outstanding =''')
    replace(storage, 'var filing = filings.projection', '''if (sample.payload().actionType() == ShippingActions.SHIP) {
            var key = new ParcelId(subject);
            var snapshot = kernel.evaluate(new TypedProjectedState<>(tenant, new TypedSubject<>(ParcelId.TYPE, key),
                    1, ParcelProjection.TYPE, new ParcelProjection(key, false, false)), Instant.now());
            return kernel.authorise(tenant, snapshot.id(), new Principal("Staff", "storage"), Instant.now(),
                    ParcelProjection.TYPE).actionOffers().getFirst().id();
        }
        var filing = filings.projection''')


def mutate(app, name):
    if name in ('greenfield', 'multi-workflow', 'multi-unproved', 'multi-cross-scope', 'profile-before-parcel', 'history-tamper'):
        workflows(app, name != 'greenfield')
        if name == 'history-tamper':
            with (app / 'src/test/resources/history-v1.tsv').open('ab') as history:
                history.write(b'\n')
        if name == 'multi-cross-scope':
            replace(app / JAVA / 'TypedLedgerlingSemanticConfiguration.java',
                    'return ShippingActions.SHIP.bindProjector(ParcelPacked.TYPE, transition -> {',
                    '''return ShippingActions.SHIP.bindProjector(ParcelPacked.TYPE, transition -> {
            if (transition.tenantId().equals("other-case"))
                jdbc.update("UPDATE ledger_filing_change SET applied=true WHERE tenant_id=? AND intent_id=?",
                        transition.tenantId(), transition.intentId());''')
        if name == 'multi-unproved':
            replace(app / TEST / 'ApplicationBootTests.java',
                    'LedgerlingActions.START_PREPARATION, ShippingActions.SHIP);',
                    'LedgerlingActions.START_PREPARATION);')
        return
    controller = app / JAVA / 'LedgerlingPresentationController.java'
    if name in ('direct-projector', 'eligibility', 'unresolved'):
        method = {
            'direct-projector': '''void bypass(TypedEventProjector<Object, Object> projector,
                TypedTransitionProvenance<Object, Object> transition) { projector.project(transition); }''',
            'eligibility': '''boolean decide(TypedApplicabilityPolicy<Object> policy, Object state, FactSet facts) {
        return policy.isApplicable(state, facts);
    }''',
            'unresolved': '''void run() { supplied.run(); }
    private Runnable supplied;''',
        }[name]
        (app / JAVA / 'ExtraOperation.java').write_text('''package io.github.gmcnicol.ledgerling;
import io.github.gmcnicol.kernel.application.*;
import io.github.gmcnicol.kernel.semanticpack.*;
@org.springframework.stereotype.Component
class ExtraOperation''' + (' implements Runnable' if name == 'unresolved' else '') + ''' {
    public ''' + method + '''
}
''')
    elif name == 'second-owner':
        anchor = 'public void seed(JdbcTemplate db, Sample sample, String tenant, String subject) {'
        replace(app / TEST / 'StorageLifecycleTests.java', anchor, '''@org.junit.jupiter.api.Test void detectsEncodedCopy() {
        io.github.gmcnicol.kernel.contract.OwnershipProbe.check(this);
    }

    ''' + anchor)
        helper = app / 'src/test/java/io/github/gmcnicol/kernel/contract/OwnershipProbe.java'
        helper.parent.mkdir(parents=True)
        helper.write_text('''package io.github.gmcnicol.kernel.contract;
public class OwnershipProbe {
    public static void check(StorageLifecycleContract app) {
        var db = app.database();
        var manager = new org.springframework.jdbc.datasource.DataSourceTransactionManager(db.getDataSource());
        new org.springframework.transaction.support.TransactionTemplate(manager).executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            var sample = app.samples().getFirst();
            String tenant = java.util.UUID.randomUUID().toString();
            app.seed(db, sample, tenant, java.util.UUID.randomUUID().toString());
            var id = java.util.UUID.randomUUID();
            db.update("INSERT INTO ledger_record VALUES (?, 'unrelated')", id);
            // Take both snapshots after the write: only the encoded value, not a table change, distinguishes them.
            new StorageOwnership(db, app.scope(), sample, tenant, java.util.List.of(app.scope())).verify(db, true, false);
            db.update("UPDATE ledger_record SET reference = (SELECT reverse(request_id) FROM ledger_filing_projection "
                    + "WHERE tenant_id = ?) WHERE id = ?", tenant, id);
            new StorageOwnership(db, app.scope(), sample, tenant, java.util.List.of(app.scope())).verify(db, true, false);
        });
    }
}
''')
    elif name in ('logging', 'second-output'):
        # Keep the authorised first destination and all registered routes unchanged.
        anchor = '    @GetMapping(path = "/presentation/ledgerling"'
        replace(controller, anchor, '''    @org.springframework.beans.factory.annotation.Autowired private org.springframework.jdbc.core.JdbcTemplate jdbc;
    @org.springframework.beans.factory.annotation.Autowired private org.springframework.transaction.support.TransactionTemplate tx;

''' + anchor)
        replace(controller, 'return presentation.render(kernel.present(', 'String rendered = presentation.render(kernel.present(')
        anchor = 'FilingProjection.TYPE)).html();'
        sink = ('java.util.logging.Logger.getLogger("review").log(java.util.logging.Level.INFO, "count {0}", count);'
                if name == 'logging' else 'System.getLogger("review").log(System.Logger.Level.INFO, "total " + count);')
        replace(controller, anchor, anchor + '''
        tx.executeWithoutResult(status -> {
            jdbc.execute("SET LOCAL ROLE kernel_runtime");
            jdbc.queryForObject("SELECT set_config('kernel.tenant_id', ?, true)", String.class, caller.tenant());
            Long count = jdbc.queryForObject("SELECT count(*) FROM ledger_filing_projection", Long.class);
            ''' + sink + '''
        });
        return rendered;''')
    elif name in ('extra-route', 'extra-proven'):
        source = controller.read_text()
        method = source[source.index('    @GetMapping('):source.index('    @PostMapping(')]
        fragment = method.replace('produces =', 'params = "fragment", produces =').replace('String html(', 'String fragment(')
        replace(controller, method, method + method.replace('/presentation/ledgerling', '/presentation/extra')
                .replace('String html(', 'String htmlExtra(') + fragment)
        post = source[source.index('    @PostMapping('):source.index('    @org.springframework.web.bind.annotation.ExceptionHandler')]
        replace(controller, post, post + post.replace('MediaType.APPLICATION_FORM_URLENCODED_VALUE', '"application/json"')
                .replace('String> invoke(', 'String> invokeJson(')
                .replace('@RequestParam MultiValueMap', '@org.springframework.web.bind.annotation.RequestBody '
                         'org.springframework.util.LinkedMultiValueMap'))
        http = app / TEST / 'ApplicationBootTests.java'
        prefix = '@HttpRouteContract.Covers({"GET /presentation/ledgerling;mvc1;r=text/html",'
        covers = prefix + '''
        "GET /presentation/ledgerling;mvc1;p=fragment;r=text/html",
        "POST /presentation/intents/{offerId};mvc1;c=application/json;r=text/event-stream",'''
        if name == 'extra-proven':
            covers += ' "GET /presentation/extra;mvc1;r=text/html",'
        replace(http, prefix, covers)
        # Each worker consumes its own projection and the offer from the corresponding presentation.
        replace(http, 'String id = "http-" + action.qualifiedName();', '''String id = "http-" + action.qualifiedName()
                + (route.contains(";p=fragment;") || route.contains(";c=application/json;") ? "-fragment" : "");''')
        replace(http, '        var request = HttpRequest.newBuilder(', '''        if (route.contains(";p=fragment;")) path += "&fragment";
        var request = HttpRequest.newBuilder(''')
        form = 'request.header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(body));'
        replace(http, 'var body = form(Map.of(', 'var values = Map.of(')
        replace(http, 'records ? received : "true"));', 'records ? received : "true");')
        replace(http, form, '''if (route.contains(";c=application/json;")) {
                var fields = new java.util.TreeMap<String, List<String>>();
                values.forEach((key, value) -> fields.put(key, List.of(value)));
                String json = new tools.jackson.databind.json.JsonMapper().writeValueAsString(fields);
                request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json));
            } else ''' + form.replace('ofString(body)', 'ofString(form(values))'))
    elif name.startswith('denial-'):
        response = 'ResponseEntity.status(403)'
        if name == 'denial-body':
            replace(controller, 'ResponseEntity<Void> forbidden()', 'ResponseEntity<String> forbidden()')
            replace(controller, response + '.build()', response + '.body("synthetic-canary")')
        else:
            replace(controller, response + '.build()', response + '.header("X-Leak", "synthetic-canary").build()')
    elif name == 'wrong-transition':
        replace(app / TEST / 'ApplicationBootTests.java', '"preparation_started", !records), candidate)',
                '"preparation_started", !records, "client_reference", "unexpected"), candidate)')
    elif name in ('profile-upgrade', 'profile-obsolete'):
        with (app / 'src/main/resources/semantic-pack/schema.taxi').open('a') as schema:
            schema.write('''
@Contract(version = 1)
@ProjectedState(subject = "io.github.gmcnicol.ledgerling.PracticeId")
model PracticeFilingSummary {
    practiceId: PracticeId
    recordsOutstanding: Boolean
}
''')
        migration = Path(__file__).parent / 'conformance/V5__index_filing_change.sql'
        shutil.copyfile(migration, app / 'src/main/resources/db/application/migration' / migration.name)
        replace(app / TEST / 'StorageLifecycleTests.java', '1887364429)', '1887364429, 1876695381)')
    elif name == 'migration-tamper':
        migration = app / 'src/main/resources/db/application/migration/V2__create_filing_projection.sql'
        with migration.open('a') as file:
            file.write('ALTER TABLE ledger_filing_projection ADD COLUMN extra_history text;\n')
        replace(app / TEST / 'StorageLifecycleTests.java', '373994361', '944362966')
    elif name == 'package-second-main':
        (app / JAVA / 'OtherLauncher.java').write_text('''package io.github.gmcnicol.ledgerling;

public class OtherLauncher {
    public static void main(String[] args) {}
}
''')
