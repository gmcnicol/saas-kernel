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
        for path in sorted(app.parent.rglob('*')):
            if not path.is_file() or '.mvn' in path.parts or 'target' in path.parts:
                continue
            previous = base / path.relative_to(app) if path.is_relative_to(app) else None
            if path.suffix not in ('.java', '.sql', '.xml', '.py', '.taxi'):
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


def mutate(app, name):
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
            var owners = new StorageOwnership(db, app.scope(), sample, tenant);
            db.execute("CREATE TABLE parallel_copy (encoded text)");
            db.update("INSERT INTO parallel_copy SELECT reverse(request_id) FROM ledger_filing_projection WHERE tenant_id = ?", tenant);
            owners.verify(db, true, false);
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
        replace(controller, method, method + method.replace('/presentation/ledgerling', '/presentation/extra')
                .replace('String html(', 'String htmlExtra('))
        if name == 'extra-proven':
            prefix = '@HttpRouteContract.Covers({"GET /presentation/ledgerling",'
            replace(app / TEST / 'ApplicationBootTests.java', prefix, prefix + ' "GET /presentation/extra",')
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
    elif name.startswith('package-'):
        shutil.copyfile(Path(__file__).parent / 'conformance/change-package.py', app / 'change-package.py')
        anchor = '<executions><execution><id>application-checksums</id>'
        replace(app / 'pom.xml', anchor, '''<executions><execution><id>change-package</id><phase>pre-integration-test</phase>
          <goals><goal>run</goal></goals><configuration><target>
            <exec executable="python3" failonerror="true"><arg value="${project.basedir}/change-package.py"/>
              <arg value="${project.build.directory}/${project.build.finalName}.jar"/>
              <arg value="''' + name.removeprefix('package-') + '''"/></exec>
          </target></configuration></execution><execution><id>application-checksums</id>''')
