#!/usr/bin/env python3
"""Run Ledgerling and its disposable Project pipeline against packaged checkout artefacts.

Requires the cached Maven wrapper/distribution, JDK 25, Docker and a populated
third-party Maven cache. No reactor build, install, signing or publication.

python3 scripts/test-conformance.py --repository ~/.m2/repository --output /tmp/kc
"""
import argparse
from concurrent.futures import ThreadPoolExecutor
import hashlib
import os
from pathlib import Path
import re
import shlex
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
from zipfile import BadZipFile, ZipFile

ROOT = Path(__file__).resolve().parents[1]
GROUP = 'io.github.gmcnicol'
GROUP_PATH = Path('io/github/gmcnicol')
RUNTIME = 'saas-kernel'
PLUGIN = 'saas-kernel-taxi-generator'
CONTRACT = 'saas-kernel-acceptance-contract'
MODULES = {'kernel': RUNTIME, 'taxi-generator': PLUGIN, 'acceptance-contract': CONTRACT}
JAVA = Path('src/main/java') / GROUP_PATH / 'ledgerling'
POM = '{http://maven.apache.org/POM/4.0.0}'
ET.register_namespace('', POM[1:-1])
CLAIM = 'Kernel conformance: checked'


def require(condition, message):
    if not condition:
        raise ValueError(message)


def seed(source, repository):
    # Follow directory symlinks in the seed, but never link Maven's writable
    # metadata back to it. Other io/github groups are real dependencies.
    def ignore(directory, names):
        if Path(directory) == source / GROUP_PATH.parent:
            return {'gmcnicol'}
        return {n for n in names if n == '_remote.repositories' or n.endswith('.lastUpdated')}

    shutil.copytree(source, repository, ignore=ignore, copy_function=shutil.copyfile)
    require(not (repository / GROUP_PATH).exists(), 'Seed contains Kernel artefacts')


def stage(repository, version, output):
    identities = {}
    sums = []
    for module, artifact in MODULES.items():
        pom = ROOT / module / '.flattened-pom.xml'
        jar = ROOT / module / 'target' / f'{artifact}-{version}.jar'
        model = ET.parse(pom).getroot()
        gav = {'groupId': GROUP, 'artifactId': artifact, 'version': version}
        require(model.find(POM + 'parent') is None and all(
            model.findtext(POM + k) == v for k, v in gav.items()), f'Wrong consumer POM: {pom}')
        with ZipFile(jar) as archive:
            metadata = archive.read(f'META-INF/maven/{GROUP}/{artifact}/pom.properties').decode()
            require(all(f'{k}={v}' in metadata.splitlines() for k, v in gav.items()), f'Wrong GAV: {jar}')
            if artifact == PLUGIN:
                descriptor = ET.fromstring(archive.read('META-INF/maven/plugin.xml'))
                goals = {g.text for g in descriptor.findall('mojos/mojo/goal')}
                require({'generate', 'conformance'} <= goals, f'Missing plugin goals: {jar}')

        directory = repository / GROUP_PATH / artifact / version
        directory.mkdir(parents=True)
        for source, suffix in ((jar, 'jar'), (pom, 'pom')):
            dest = directory / f'{artifact}-{version}.{suffix}'
            data = source.read_bytes()
            digest = hashlib.sha256(data).hexdigest()
            dest.write_bytes(data)
            dest.with_suffix(f'.{suffix}.sha256').write_text(digest + '\n')
            sums.append(f'{digest}  {dest.relative_to(repository)}\n')
            if suffix == 'jar':
                identities[artifact] = digest
    (output / 'SHA256SUMS').write_text(''.join(sums))
    return identities


def consumer(directory, reactor, version):
    source = ROOT / 'applications/ledgerling'
    shutil.copytree(source / 'src', directory / 'src')
    # Keep the wrapper's project base outside the checkout as well as cwd and -f.
    wrapper = Path('.mvn/wrapper')
    (directory / wrapper).mkdir(parents=True)
    for name in ('maven-wrapper.jar', 'maven-wrapper.properties'):
        shutil.copyfile(ROOT / wrapper / name, directory / wrapper / name)

    model = ET.parse(source / 'pom.xml').getroot()
    parent = model.find(POM + 'parent')
    require(parent.findtext(POM + 'version') == version, 'Ledgerling reactor version mismatch')
    model.remove(parent)
    model.insert(1, reactor.find(POM + 'parent'))  # Boot parent, empty relativePath
    model.insert(2, reactor.find(POM + 'groupId'))
    model.insert(4, reactor.find(POM + 'version'))
    properties = model.find(POM + 'properties')
    for prop in reactor.find(POM + 'properties'):
        if properties.find(prop.tag) is None:
            properties.append(prop)
    model.insert(list(model).index(model.find(POM + 'dependencies')), reactor.find(POM + 'dependencyManagement'))
    ET.ElementTree(model).write(directory / 'pom.xml', encoding='utf-8', xml_declaration=True)


def remove_goal(pom):
    tree = ET.parse(pom)
    executions = tree.find(f'.//{POM}plugin[{POM}artifactId="{PLUGIN}"]/{POM}executions')
    matches = [e for e in executions if e.findtext(f'{POM}goals/{POM}goal') == 'conformance']
    require(len(matches) == 1, 'Expected one verify execution')
    executions.remove(matches[0])
    tree.write(pom, encoding='utf-8', xml_declaration=True)


PROJECT_TEST = 'approvesProjectAndStartsDeliveryWithSharedHistory'
WORKFLOW = GROUP + '.ledgerling.TypedWorkflowTests'


def remodel(app):
    # Adapt the two-step workflow in source, before generation. Keep its real
    # routes, policy, callbacks, migration chain and inherited contract suites.
    names = {
        'ledger_filing_projection': 'project', 'ledger_filing_change': 'shared_history',
        'Filing': 'Project', 'filing': 'project', 'FILING': 'PROJECT',
        'LedgerlingActions': 'ProjectActions', 'DocumentRequestId': 'ProposalId',
        'requestId': 'proposalId', 'request_id': 'proposal_id',
        'RecordRecordsReceived': 'ApproveProject', 'recordRecordsReceived': 'approveProject',
        'RECORD_RECORDS_RECEIVED': 'APPROVE_PROJECT', 'Record records received': 'Approve project',
        'RecordsReceived': 'ProjectApproved', 'recordsReceived': 'projectApproved',
        'RECORDS_RECEIVED': 'PROJECT_APPROVED',
        'receivedAt': 'approvedAt', 'received_at': 'approved_at', 'RECEIVED_AT': 'APPROVED_AT',
        'RecordsOutstanding': 'ApprovalPending', 'recordsOutstanding': 'approvalPending',
        'records_outstanding': 'approval_pending',
        'Preparation': 'Delivery', 'preparation': 'delivery', 'PREPARATION': 'DELIVERY',
    }
    src = app / 'src'
    for path in src.rglob('*'):
        if path.suffix not in {'.java', '.taxi', '.cedar', '.sql'}:
            continue
        text = path.read_text()
        for old, new in names.items():
            text = text.replace(old, new)
        path.write_text(text)
    queries = app / JAVA / 'LedgerlingFilingQueries.java'
    queries.rename(queries.with_name('LedgerlingProjectQueries.java'))

    def change(path, old, new):
        text = path.read_text()
        require(text.count(old) == 1, f'Project fixture no longer matches {path.name}: {old}')
        path.write_text(text.replace(old, new))

    # The approval Event carries the actual approved time in flight. Only the
    # Application's pending row, promoted in place by the projector, retains it.
    resources = src / 'main/resources'
    change(resources / 'semantic-pack/schema.taxi', 'model ProjectApprovedEventV1 {\n    proposalId: ProposalId',
           'model ProjectApprovedEventV1 {\n    projectId: ProjectId\n    approvedAt: Instant')
    change(app / JAVA / 'TypedLedgerlingSemanticConfiguration.java',
           'new ProjectApprovedEventV1(projection.proposalId())',
           'new ProjectApprovedEventV1(projection.projectId(), payload.approvedAt())')
    change(resources / 'db/application/migration/V2__create_filing_projection.sql',
           'PRIMARY KEY (tenant_id, project_id)',
           'CHECK (NOT (approval_pending AND delivery_started)),\n    PRIMARY KEY (tenant_id, project_id)')

    tests = src / 'test/java' / GROUP_PATH / 'ledgerling'
    # Pin the adapted migrations and test-only Cedar bundles, not whatever
    # happens to be on disk during the run. Maven builds the main bundles.
    change(tests / 'StorageLifecycleTests.java', '15843507, 373994361, 1011613812, 1887364429',
           '15843507, 208641639, 357731484, -164722048')
    for bundle, checksum in {
        'reads': 'b326adfe37d7cadb43817383cf6cc5af6bc675ada345c66a660b877ddabfccb8',
        'capabilities': 'b0879585e403cc5b1edcf24f9f5bb6e4560301113f1864da6b2e1ccf42178423',
    }.items():
        (src / 'test/resources' / bundle / 'checksum.sha256').write_text(checksum + '\n')
    workflow = tests / 'TypedWorkflowTests.java'
    change(workflow, 'import java.time.Instant;',
           f'import {GROUP}.ledgerling.bindings.{GROUP}.ledgerling.StartDeliveryCandidateV1;\nimport java.time.Instant;')
    anchor = '    private static void seedProject('
    test = (ROOT / 'scripts/conformance/project-workflow.java.inc').read_text()
    change(workflow, anchor, test + '\n' + anchor)


# Each extra route inserts directly into the very same migrated relation as
# the remodelled workflow. No binding, migration or test changes in a pair.
WRITES = {
    'project': ('DirectProject', 'create', 'kernel_worker',
                'INSERT INTO project (tenant_id, project_id, client_reference, proposal_id, project_due_at, '
                "approval_pending, delivery_started) VALUES (?, ?, ?, gen_random_uuid()::text, now(), true, false)"),
    'history': ('DirectHistory', 'append', 'kernel_runtime',
                'INSERT INTO shared_history (tenant_id, project_id, approved_at, intent_id, change_kind, applied) '
                "VALUES (?, ?, ?, gen_random_uuid(), 'PROJECT_APPROVED', true)"),
}


def mutate(app, name, write):
    if name == 'missing-goal':
        remove_goal(app / 'pom.xml')
    if name == 'presentation':
        view = app / JAVA / 'LedgerlingPresentation.java'
        content = view.read_text()
        require(content.count('Open facts:') == 1, 'Presentation fixture no longer matches')
        view.write_text(content.replace('Open facts:', 'Current facts:'))
    if write:
        owner, method, role, sql = WRITES[write]
        (app / JAVA / f'{owner}.java').write_text(f'''package io.github.gmcnicol.ledgerling;

import org.springframework.jdbc.core.JdbcTemplate;

@org.springframework.web.bind.annotation.RestController
class {owner} {{
    private final JdbcTemplate jdbc;
    {owner}(JdbcTemplate jdbc) {{ this.jdbc = jdbc; }}

    @org.springframework.web.bind.annotation.PostMapping("/regression/{write}")
    @org.springframework.transaction.annotation.Transactional
    public void {method}(String tenantId, String projectId, String value) {{
        jdbc.execute("SET LOCAL ROLE {role}");
        jdbc.queryForObject("SELECT set_config('kernel.tenant_id', ?, true)", String.class, tenantId);
        jdbc.update("{sql}", tenantId, projectId, value);
    }}
}}
''')


def check_tests(target, enabled):
    suites = {}
    for report in (target / 'surefire-reports').glob('TEST-*.xml'):
        suite = ET.parse(report).getroot()
        if not enabled and suite.get('name') == GROUP + '.ledgerling.StorageLifecycleTests':
            require(suite.get('skipped') == suite.get('tests'), 'Opt-in storage tests ran without the flag')
            continue
        require(all(suite.get(k) == '0' for k in ('errors', 'failures', 'skipped')), f'Unclean tests: {report.name}')
        cases = suite.findall('testcase')
        require(cases and len(cases) == int(suite.get('tests')), f'Incomplete suite: {report.name}')
        suites[suite.get('name')] = sorted(c.get('name') for c in cases)
    require('completesProjectsAndRecordsOrderedEventReceipts' in suites.get(WORKFLOW, []),
            'Missing passing workflow test exercising the bound Event projector')
    return suites


def check_boot(target, version, identities):
    with ZipFile(target / f'ledgerling-{version}.jar') as boot:
        libraries = [n for n in boot.namelist() if n.startswith('BOOT-INF/lib/') and n.endswith('.jar')]
        forbidden = (CONTRACT, PLUGIN, 'junit', 'assertj', 'mockito', 'testcontainers', '-test-',
                     'hamcrest', 'opentest4j')
        leaks = [n for n in libraries if any(token in n.lower() for token in forbidden)]
        require(not leaks, f'Test/build dependencies in Boot JAR: {leaks}')
        runtime = boot.read(f'BOOT-INF/lib/{RUNTIME}-{version}.jar')
        require(hashlib.sha256(runtime).hexdigest() == identities[RUNTIME], 'Wrong packaged runtime')


def check_project(result, evidence):
    # Both Events must still own both writes, including in the rejection cases.
    fields = dict(line.split('=', 1) for line in result.splitlines() if '=' in line)
    roles = {f'PROJECTOR:{GROUP}.ledgerling.{event}' for event in ('ProjectApprovedEventV1', 'DeliveryStartedEventV1')}
    projected = [fields[op + '.target'] for op in re.findall(r'^(operation\.\d+)\.effect=write$', result, re.M)
                 if set(fields[op + '.roles'].split(',')) == roles]
    require(sorted(projected) == ['project', 'shared_history'], 'Missing exclusive Project and history projection')
    if evidence.name != 'remodelled':
        control = (evidence.parent / 'remodelled/result.properties').read_text().splitlines()
        for key in ('semantic-index', 'semantic-pack.checksum', 'authorisation.checksum'):
            require(f'{key}={fields[key]}' in control, f'{key} changed alongside the extra write')


def check_result(target, evidence, log, code, flag, rule, write, identities):
    report = target / 'kernel-conformance/result.properties'
    if report.exists():
        shutil.copyfile(report, evidence / report.name)
    require(code == 0 if not rule else code > 0, f'Unexpected Maven exit {code}, expected {rule or "success"}')
    if flag != 'true':
        require(CLAIM not in log and not report.exists(), 'Disabled verification claimed conformance')
        return
    require((CLAIM in log) == (not rule), 'Unexpected or missing conformance success message')
    if evidence.name == 'missing-goal':
        # Generation rejects missing wiring before the verify goal can write a report.
        require('SK009: bind' in log and 'conformance to verify' in log, 'Expected missing binding diagnostic')
        if not report.exists():
            return
    require(report.is_file(), 'Missing target/kernel-conformance/result.properties')
    result = report.read_text().replace(r'\:', ':')
    status = 'fail' if rule else 'pass'
    require(re.findall(r'^status=(.*)$', result, re.M) == [status], f'Expected status={status}')
    if rule:
        require(re.search(rf'^diagnostic=.*{rule}\b', result, re.M) and f'{rule}:' in log,
                f'Expected {rule} in both report and Maven diagnostics')
    if evidence.name == 'mismatched-hash':
        require(f'SK008: cannot match {CONTRACT}:' in log, 'Expected a test library identity failure')
    if not rule:
        require('origin=pinned' in result.splitlines() and all(
            f'{k}={v}' in result.splitlines() for k, v in identities.items()), 'Wrong producer identities')
        require(re.search(r'^verified-cases=[1-9]\d*$', result, re.M), 'No verified contract cases')
    if evidence.name == 'remodelled' or write:
        check_project(result, evidence)
    if rule == 'SK002':
        owner, method, _, _ = WRITES[write]
        site = re.escape(f'{owner}.{method}')
        table = 'project' if write == 'project' else 'shared_history'
        diagnostic = rf'SK002: .*{site}:\d+ calls JdbcTemplate\.update.*writes {table} .*use Kernel execution'
        require(re.search(diagnostic, log) and re.search(diagnostic, result),
                'Expected SK002 with the added write location, operation, table and remediation')


def regression(work, output, version, identities):
    base = work / 'ledgerling'
    pipeline = work / 'pipeline'
    shutil.copytree(base, pipeline)
    remodel(pipeline)
    settings = work / 'settings.xml'
    settings.write_text('<settings/>\n')
    baseline = None

    def run(name, rule=None, *, write=None, flag='true'):
        nonlocal baseline
        print(f'{name}: expecting {rule or "success"}', flush=True)
        evidence = output / name
        evidence.mkdir()
        app = work / name
        remodelled = name == 'remodelled' or write is not None
        shutil.copytree(pipeline if remodelled else base, app)  # no target or previous proof
        mutate(app, name, write)
        shutil.copyfile(app / 'pom.xml', evidence / 'pom.xml')
        expected = identities.copy()
        if name.startswith('mismatched-hash'):
            expected[CONTRACT] = '0' * 64
        identity_file = evidence / 'identities.properties'
        identity_file.write_text(''.join(f'{k}={v}\n' for k, v in expected.items()))
        command = [str(ROOT / 'mvnw'), '-B', '-ntp', '-o', '-s', str(settings), '-f', str(app / 'pom.xml'),
                   f'-Dmaven.repo.local={work / "repository"}', f'-Dkernel.conformance.identities={identity_file}',
                   '-Dstyle.color=never']
        if flag is not None:
            command.append(f'-Dkernel.conformance={flag}')
        if name == 'skipped':
            command.append('-DskipTests')
        command.append('verify')
        env = dict(os.environ, MAVEN_BASEDIR=str(app), MAVEN_SKIP_RC='true', MAVEN_ARGS='')
        log_file = evidence / 'maven.log'
        with log_file.open('w') as stream:
            print(shlex.join(command), file=stream, flush=True)
            code = subprocess.run(command, cwd=app, env=env, stdout=stream, stderr=subprocess.STDOUT).returncode
        (evidence / 'exit-code').write_text(f'{code}\n')
        log = log_file.read_text(errors='replace')
        target = app / 'target'
        check_result(target, evidence, log, code, flag, rule, write, identities)
        goals = re.findall(r'--- saas-kernel-taxi(?:-generator)?:' + re.escape(version) + r':(generate|conformance) ', log)
        wanted = ['generate'] if name == 'missing-goal' else ['generate', 'conformance']
        require(goals == wanted, f'Expected {wanted} from staged plugin, got {goals}')
        if name != 'missing-goal':
            check_boot(target, version, identities)
        if name == 'skipped':
            require(not list((target / 'surefire-reports').glob('TEST-*.xml')), 'Tests unexpectedly executed')
        elif name != 'missing-goal':
            suites = check_tests(target, flag == 'true')
            storage = GROUP + '.ledgerling.StorageLifecycleTests'
            if baseline is None:
                require(storage in suites, 'Missing opt-in storage tests')
                baseline = suites
            wanted = baseline.copy()
            if remodelled:
                # The only test delta is the domain vocabulary and one more
                # workflow proof. Require that proof even on disabled builds.
                wanted = {k: sorted(n.replace('Filing', 'Project') for n in names) for k, names in baseline.items()}
                wanted[WORKFLOW] = sorted(wanted[WORKFLOW] + [PROJECT_TEST])
            if flag != 'true':
                del wanted[storage]
            require(suites == wanted, f'{name}: passing test cases differ from expected baseline')
            (evidence / 'tests.txt').write_text(''.join(f'{k}: {len(v)}\n' for k, v in sorted(suites.items())))
            (evidence / 'cases.txt').write_text(''.join(
                f'{suite}.{case}\n' for suite, cases in sorted(suites.items()) for case in cases))
        print(f'  OK (Maven {code})', flush=True)
        shutil.rmtree(app)

    run('baseline')
    run('remodelled')
    with ThreadPoolExecutor(max_workers=3) as pool:
        jobs = [pool.submit(run, 'missing-goal', 'SK009'), pool.submit(run, 'skipped', 'SK009'),
                pool.submit(run, 'presentation'), pool.submit(run, 'mismatched-hash', 'SK008'),
                pool.submit(run, 'mismatched-hash-false', flag='false')]
        for write in WRITES:
            jobs.append(pool.submit(run, write, 'SK002', write=write))
            jobs.append(pool.submit(run, write + '-omitted', write=write, flag=None))
            jobs.append(pool.submit(run, write + '-false', write=write, flag='false'))
        for job in jobs:
            job.result()


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--repository', type=Path, required=True, help='populated local Maven repository (read only)')
    parser.add_argument('--output', type=Path, help='parent for a fresh evidence directory (default: system temp)')
    args = parser.parse_args()
    source = args.repository.resolve()
    require(source.is_dir(), f'Not a Maven repository: {source}')
    temp = Path(tempfile.gettempdir()).resolve()
    parent = args.output.resolve() if args.output else temp
    for directory in (temp, parent):
        for protected in (ROOT, source):
            require(directory != protected and protected not in directory.parents, f'Use a directory outside {protected}')
    parent.mkdir(parents=True, exist_ok=True)
    output = Path(tempfile.mkdtemp(prefix='conformance-', dir=parent))
    print(f'Evidence: {output}', flush=True)
    reactor = ET.parse(ROOT / 'pom.xml').getroot()
    version = reactor.findtext(POM + 'version')
    with tempfile.TemporaryDirectory(prefix='ledgerling-', dir=temp) as scratch:
        work = Path(scratch)
        consumer(work / 'ledgerling', reactor, version)
        repository = work / 'repository'
        seed(source, repository)
        identities = stage(repository, version, output)
        regression(work, output, version, identities)
    print('Ledgerling conformance regression passed.')


if __name__ == '__main__':
    try:
        main()
    except (OSError, ValueError, KeyError, ET.ParseError, BadZipFile) as error:
        sys.exit(f'Conformance regression failed: {error}')
