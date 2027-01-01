#!/usr/bin/env python3
"""Run Ledgerling and its disposable Project pipeline against packaged checkout artefacts.

Requires the cached Maven wrapper/distribution, JDK 25, Docker and a populated
third-party Maven cache. No reactor build, install, signing or publication.

python3 scripts/test-conformance.py --repository ~/.m2/repository --output /tmp/kc
"""
import argparse
from concurrent.futures import ThreadPoolExecutor, as_completed
import hashlib
import json
import os
import uuid
from pathlib import Path
import re
import shlex
import shutil
import subprocess
import sys
import tempfile
import time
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


def seed(source, repository, invoker=None):
    # Follow directory symlinks in the seed, but never link Maven's writable
    # metadata back to it. Other io/github groups are real dependencies.
    def ignore(directory, names):
        if Path(directory) == source / GROUP_PATH.parent:
            return {'gmcnicol'}
        return {n for n in names if n == '_remote.repositories' or n.endswith('.lastUpdated')}

    shutil.copytree(source, repository, ignore=ignore, copy_function=shutil.copyfile)
    # Invoker resolves the standalone adoption POM in a separate repository.
    # Import only third-party payloads, not its producer builds or resolver metadata.
    if invoker is not None:
        require(invoker.is_dir(), 'Missing Invoker repository')
        for path in invoker.rglob('*'):
            relative = path.relative_to(invoker)
            if relative.is_relative_to(GROUP_PATH) or path.suffix not in ('.pom', '.jar') or not path.is_file():
                continue
            target = repository / relative
            if target.exists():
                require(target.read_bytes() == path.read_bytes(), f'Conflicting third-party inputs: {relative}')
            else:
                target.parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(path, target)
    require(not (repository / GROUP_PATH).exists(), 'Seed contains Kernel artefacts')


def stage(repository, version, output, bundle=None):
    identities = {}
    sums = []
    for module, artifact in MODULES.items():
        base = f'{artifact}-{version}'
        pom = bundle / (base + '.pom') if bundle else ROOT / module / '.flattened-pom.xml'
        jar = (bundle or ROOT / module / 'target') / (base + '.jar')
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


def consumer(directory, reactor, version, application='ledgerling'):
    source = ROOT / 'applications' / application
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
        # The pack includes the compiled projector factory. Moving the helper changes that
        # factory; adding a bypass to the same multi-module fixture must not change it again.
        paired = evidence.name in ('dependency-project', 'dependency-history')
        control = evidence.parent / ('dependency-positive' if paired else 'remodelled') / 'result.properties'
        reference = control.read_text().splitlines()
        keys = ['semantic-index', 'authorisation.checksum']
        if evidence.name != 'dependency-positive':
            keys.append('semantic-pack.checksum')
        for key in keys:
            require(f'{key}={fields[key]}' in reference, f'{evidence.name}: {key} differs from {control.parent.name}')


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
    if not rule:
        require('origin=pinned' in result.splitlines() and all(
            f'{k}={v}' in result.splitlines() for k, v in identities.items()), 'Wrong producer identities')
        require('boot.start-class=io.github.gmcnicol.ledgerling.LedgerlingApplication' in result.splitlines(),
                'Expected the tested Ledgerling launcher')
        require(re.search(r'^verified-cases=[1-9]\d*$', result, re.M), 'No verified contract cases')
    if evidence.name == 'remodelled' or write:
        check_project(result, evidence)
    if rule == 'SK002' and write:
        owner, method, _, _ = WRITES[write]
        site = re.escape(f'{owner}.{method}')
        table = 'project' if write == 'project' else 'shared_history'
        diagnostic = rf'SK002: .*{site}:\d+ calls JdbcTemplate\.update.*writes {table} .*use Kernel execution'
        require(re.search(diagnostic, log) and re.search(diagnostic, result),
                'Expected SK002 with the added write location, operation, table and remediation')


def standalone_tests(target):
    names = []
    for path in target.glob('*-reports/TEST-*.xml'):
        suite = ET.parse(path).getroot()
        require(all(suite.get(k) == '0' for k in ('errors', 'failures', 'skipped')), f'Unclean suite: {path.name}')
        names.extend(case.get('classname') + '.' + case.get('name') for case in suite.findall('testcase'))
    return sorted(names)


def rejected(name, target, log, details):
    if name.startswith('profile-'):
        require(all(item in log for item in details) and 'Tests run:' not in log,
                f'{name}: expected profile refusal at generation')
        return ' '.join(details)
    if name == 'missing-goal':
        require('SK009: bind' in log and 'conformance to verify' in log, 'Missing binding was not diagnosed')
        return 'SK009: bind generate to generate-sources and conformance to verify once each'
    suite = 'StorageLifecycleTests' if name in ('migration-tamper', 'history-tamper', 'second-owner') else 'ApplicationBootTests'
    report = target / 'surefire-reports' / f'TEST-{GROUP}.ledgerling.{suite}.xml'
    root = ET.parse(report).getroot()
    failed, = root.findall('testcase[failure]')
    message = failed.find('failure').get('message', '')
    require(all(token in message and token in log for token in details),
            f'{name}: expected explicit contract assertion in {report.name}')
    run = root.find("properties/property[@name='kernel.conformance.runId']").get('value')
    proof = target / 'kernel-conformance/proof' / run / f'{GROUP}.ledgerling.{suite}.sha256'
    require(re.fullmatch('[a-f0-9]{64}', proof.read_text()), 'Missing failing suite transcript')
    # Do not retain the actual response, arbitrary assertion text or raw test XML.
    return f'{GROUP}.ledgerling.{suite}.{failed.get("name")}: ' + ' '.join(details), run, proof.read_text()


def package_listener(work, repository):
    # Compile outside the consumer and load only in the two control Maven processes.
    classes = work / 'package-listener'
    api = repository / 'org/apache/maven'
    jars = [api / f'maven-{module}/3.9.11/maven-{module}-3.9.11.jar'
            for module in ('core', 'plugin-api', 'artifact', 'model')]
    subprocess.run(['javac', '-proc:none', '-cp', os.pathsep.join(map(str, jars)), '-d', str(classes),
                    str(ROOT / 'scripts/conformance/PackageProbes.java')], check=True)
    descriptor = classes / 'META-INF/plexus/components.xml'
    descriptor.parent.mkdir(parents=True)
    descriptor.write_text('''<component-set><components><component>
      <role>org.apache.maven.execution.MojoExecutionListener</role><role-hint>packaging-probes</role-hint>
      <implementation>qualification.PackageProbes</implementation>
    </component></components></component-set>''')
    return classes


def regression(work, output, version, identities, reactor, library, shard=None):
    import conformance_fixtures as fixtures
    from conformance_cases import (CASES, PIN_PROBES, PROBE_CONTROLS, REQUIRED_DETAILS, SHARDS,
                                   check_inventories, review_environment)
    selected = SHARDS[shard] if shard else CASES

    base = work / 'ledgerling'
    pipeline = work / 'pipeline'
    shutil.copytree(base, pipeline)
    remodel(pipeline)
    settings = work / 'settings.xml'
    settings.write_text('<settings/>\n')
    repository = work / 'local-repository'
    listener = package_listener(work, repository) if set(selected) & PROBE_CONTROLS.keys() else None
    results = {}

    def run(name):
        if name not in selected:
            return
        status, rule, count = CASES[name]
        details = REQUIRED_DETAILS.get(name, ())
        print(f'{name}: expecting {rule or status}', flush=True)
        evidence = output / name
        evidence.mkdir()
        variant = name.removesuffix('-false').removesuffix('-omitted')
        flag = None if name.endswith('-omitted') or name == 'adoption' else ('false' if status == 'disabled' else 'true')
        write = variant if variant in WRITES else None
        dependency = variant.startswith('dependency-')
        remodelled = name == 'remodelled' or write is not None or dependency
        source = pipeline if remodelled else base
        directory = work / {'incremental-disabled': 'baseline', 'stale': 'presentation'}.get(name, name)
        app = directory / 'application'
        if name == 'adoption':
            shutil.copytree(ROOT / 'taxi-generator/src/it/adoption', app, ignore=shutil.ignore_patterns('target'))
            fixtures.replace(app / 'pom.xml', '@project.version@', version)
            shutil.copytree(base / '.mvn', app / '.mvn')
        elif name == 'crm':
            consumer(app, reactor, version, 'keep-in-touch-crm')
        elif name not in ('incremental-disabled', 'stale'):
            shutil.copytree(source, app)
            mutate(app, variant, write)
            if dependency:
                fixtures.external_module(app, WRITES.get(variant.removeprefix('dependency-')))
            fixtures.mutate(app, variant)
            fixtures.evidence_diff(source, app, evidence / 'fixture.patch')
        shutil.copyfile(app / 'pom.xml', evidence / 'pom.xml')
        expected = identities.copy()
        if name == 'mismatched-hash-false':
            expected[CONTRACT] = '0' * 64
        pins = evidence / 'identities.properties'
        pins.write_text(''.join(f'{k}={v}\n' for k, v in expected.items()))
        command = [str(ROOT / 'mvnw'), '-B', '-ntp', '-o', '-s', str(settings), '-f',
                   str((directory if dependency else app) / 'pom.xml'), f'-Dmaven.repo.local={repository}', '-Dstyle.color=never']
        if name == 'adoption':
            command += ['-Dkernel.authorisation.read-evaluator=prepared', '-DargLine=--enable-native-access=ALL-UNNAMED']
        else:
            command.append(f'-Dkernel.conformance.identities={pins}')
        if flag is not None:
            command.append(f'-Dkernel.conformance={flag}')
        if name in ('skipped', 'stale'):
            command.append('-DskipTests')
        command.append('verify')
        env = dict(os.environ, MAVEN_BASEDIR=str(app), MAVEN_SKIP_RC='true', MAVEN_ARGS='')
        probes = [probe for probe, control in PROBE_CONTROLS.items() if control == name]
        for probe in probes:
            if probe in PIN_PROBES:
                directory_proof = output / probe
                directory_proof.mkdir()
                artifact = PIN_PROBES[probe]
                changed = {**identities, artifact: '0' * 64}
                (directory_proof / 'identities.properties').write_text(''.join(f'{k}={v}\n' for k, v in changed.items()))
                (directory_proof / 'probe.json').write_text(json.dumps({'case': probe, 'pins': changed}))
        if probes:
            command.append(f'-Dmaven.ext.class.path={listener}')
            env.update(PACKAGE_PROBES=','.join(probes), PROBE_OUTPUT=str(output),
                       PROBE_SCRIPT=str(ROOT / 'scripts/conformance/change-package.py'))
        review_environment(env, name, flag == 'true')
        if name == 'profile-modified':
            modified = directory / 'changed-review'
            shutil.copytree(env['KERNEL_CONFORMANCE_REVIEW'], modified)
            with (modified / 'profile.properties').open('a') as profile:
                profile.write('# changed after review\n')
            env['KERNEL_CONFORMANCE_REVIEW'] = str(modified)
        log_file = evidence / 'maven.log'
        start = time.monotonic()
        with log_file.open('w') as stream:
            print(shlex.join(command), file=stream, flush=True)
            code = subprocess.run(command, cwd=app, env=env, stdout=stream, stderr=subprocess.STDOUT).returncode
        (evidence / 'exit-code').write_text(f'{code}\n')
        log = log_file.read_text(errors='replace')
        target = app / 'target'
        report = target / 'kernel-conformance/result.properties'
        require(code == (1 if rule else 0), f'{name}: unexpected Maven exit {code}, expected {rule or status}')
        goals = re.findall(r'--- saas-kernel-taxi(?:-generator)?:' + re.escape(version) + r':(generate|conformance) ', log)
        wanted = ['generate'] if name == 'adoption' or status == 'rejected' else ['generate', 'conformance']
        require(goals == wanted, f'{name}: expected {wanted} from staged plugin, got {goals}')
        detail = run_id = report_hash = ''
        if status == 'rejected':
            require(not report.exists() and CLAIM not in log, f'{name}: unexpected verdict')
            failure = rejected(name, target, log, (rule, *details))
            if not count:
                detail = failure
            else:
                detail, run_id, report_hash = failure
        else:
            check_result(target, evidence, log, code, flag, rule, write, identities)
            if report.exists():
                text = report.read_text().replace(r'\:', ':').replace(r'\=', '=')
                fields = dict(line.split('=', 1) for line in text.splitlines() if '=' in line)
                run_id = fields['run']
                report_hash = hashlib.sha256(report.read_bytes()).hexdigest()
                detail = fields.get('diagnostic', '')
                require(all(fragment in detail and fragment in log for fragment in details),
                        f'{name}: expected site, target and remediation {details}')
                if name == 'crm':
                    require('storedProjection' not in detail and detail.count('SK002:') == 2 and detail.count('SK003:') == 1,
                            'Expected only the known direct inserts and raw CRM listing')
                if dependency:
                    check_project(text, evidence)
                    require('acceptance.fixture:operation-helper:1' in text, 'External dependency was not inventoried')
            if name == 'adoption':
                require(not (repository / GROUP_PATH / CONTRACT).exists(), 'Ordinary adoption resolved the test library')
            elif name != 'crm':
                check_boot(target, version, identities)
            for probe in probes:
                directory_proof = output / probe
                data = (directory_proof / 'result.properties').read_bytes()
                diagnostic = (directory_proof / 'diagnostic.txt').read_text()
                require(diagnostic.startswith('SK008:') and all(part in diagnostic for part in REQUIRED_DETAILS[probe]),
                        f'{probe}: wrong packaging refusal')
                results[probe] = dict(status='fail', rule='SK008', tests=0, exit=None, detail=diagnostic,
                                      run=run_id, report=hashlib.sha256(data).hexdigest(), control=name)
                print(f'{probe}: SK008 from {name} (no additional Maven lifecycle)', flush=True)
        names = []
        if name in ('skipped', 'stale'):
            require('Tests run:' not in log and bool(list((target / 'surefire-reports').glob('TEST-*.xml'))) == (name == 'stale'),
                    'Expected skipped tests with prior reports only for the incremental case')
        elif name in ('adoption', 'crm'):
            names = standalone_tests(target)
            if name == 'crm':
                require(sum('.ApplicationAssemblyIT.' in n for n in names) == 12, 'Missing CRM integration tests')
        elif status == 'rejected' and count:
            cases = [case for path in target.glob('surefire-reports/TEST-*.xml')
                     for case in ET.parse(path).findall('testcase')]
            require(len(cases) == count + 1, f'{name}: unexpected test inventory')
            names = sorted(case.get('classname') + '.' + case.get('name') for case in cases
                           if not any(case.find(tag) is not None for tag in ('failure', 'error', 'skipped')))
        elif status != 'rejected':
            suites = check_tests(target, flag == 'true')
            names = sorted(f'{suite}.{case}' for suite, cases in suites.items() for case in cases)
            storage = GROUP + '.ledgerling.StorageLifecycleTests'
            if name == 'baseline':
                require(storage in suites, 'Missing opt-in storage tests')
            (evidence / 'tests.txt').write_text(''.join(f'{k}: {len(v)}\n' for k, v in sorted(suites.items())))
        require(len(names) == len(set(names)) == count, f'{name}: expected {count} distinct passing tests, got {len(names)}')
        (evidence / 'cases.txt').write_text(''.join(n + '\n' for n in names))
        results[name] = dict(status=status, rule=rule, tests=len(names), exit=code, detail=detail, run=run_id, report=report_hash)
        print(f'{name}: OK (Maven {code}, {len(names)} passing tests, {time.monotonic() - start:.1f}s)', flush=True)
        if name == 'presentation':
            run('stale')
        elif name == 'baseline':
            run('incremental-disabled')
        else:
            shutil.rmtree(directory)

    # Before any opted-in run the acceptance library is physically absent, even from the local cache.
    run('adoption')
    library.rename(repository / GROUP_PATH / CONTRACT)
    with ThreadPoolExecutor(max_workers=3) as pool:
        # Start independent work while the remodelled control prepares the projector comparisons.
        first = ('baseline', 'crm') if 'baseline' in selected else ('project-omitted', 'history-false')
        jobs = [pool.submit(run, name) for name in first if name in selected]
        run('remodelled')
        scheduled = {'adoption', 'incremental-disabled', 'remodelled', 'stale', *first,
                     'dependency-positive', 'dependency-project', 'dependency-history', *PROBE_CONTROLS}
        external = pool.submit(run, 'dependency-positive')
        jobs.extend(pool.submit(run, name) for name in CASES if name in selected and name not in scheduled)
        try:
            external.result()
            jobs.extend(pool.submit(run, name) for name in ('dependency-project', 'dependency-history') if name in selected)
            for job in as_completed(jobs):
                job.result()
        finally:
            for job in jobs:
                job.cancel()
    require(results.keys() == set(selected), 'Incomplete consumer partition')
    if not shard:
        check_inventories(output)
    return results


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--repository', type=Path, required=True, help='populated third-party Maven cache (read only)')
    parser.add_argument('--shard')
    parser.add_argument('--invoker-repository', type=Path, help='same-build standalone third-party dependencies')
    parser.add_argument('--stage', type=Path, help='verified immutable release directory instead of checkout outputs')
    parser.add_argument('--invocation', type=uuid.UUID, help='fresh qualification runner ID')
    parser.add_argument('--output', type=Path, help='new evidence directory with --stage, otherwise parent directory')
    args = parser.parse_args()
    source = args.repository.resolve()
    require(source.is_dir(), f'Not a Maven repository: {source}')
    temp = Path(tempfile.gettempdir()).resolve()
    parent = args.output.resolve() if args.output else temp
    for directory in (temp, parent):
        for protected in (ROOT, source):
            require(directory != protected and protected not in directory.parents, f'Use a directory outside {protected}')
    reactor = ET.parse(ROOT / 'pom.xml').getroot()
    version = reactor.findtext(POM + 'version')
    if args.stage:
        import release
        record = release.verify(ROOT, args.stage.resolve())
        require(args.output and not parent.is_relative_to(args.stage.resolve()), 'Use a new external --output')
        output = parent
        output.mkdir(mode=0o700, parents=True)
    else:
        require(not args.invocation, '--invocation requires --stage')
        parent.mkdir(parents=True, exist_ok=True)
        output = Path(tempfile.mkdtemp(prefix='conformance-', dir=parent))
    print(f'Evidence: {output}', flush=True)
    with tempfile.TemporaryDirectory(prefix='ledgerling-', dir=temp) as scratch:
        work = Path(scratch)
        consumer(work / 'ledgerling', reactor, version)
        repository = work / 'local-repository'
        seed(source, repository, args.invoker_repository)
        identities = stage(repository, version, output, args.stage)
        library = work / 'test-library'
        (repository / GROUP_PATH / CONTRACT).rename(library)
        results = regression(work, output, version, identities, reactor, library, args.shard)
        if args.stage:
            require(release.verify(ROOT, args.stage.resolve()) == record, 'Stage changed during qualification')
            for line in (output / 'SHA256SUMS').read_text().splitlines():
                digest, path = line.split()
                require(digest == record['files'][Path(path).name] == release.digest((repository / path).read_bytes()),
                        'Consumer resolved bytes other than the verified staged artefacts')
            payload = dict(schema=2, source=record['sha'], tree=record['tree'], invocation=str(args.invocation or uuid.uuid4()),
                           receipt=release.digest((args.stage / 'release.json').read_bytes()), rules='SK001-SK009/' + version,
                           cases=results)
            (output / 'results.json').write_text(json.dumps(payload, sort_keys=True, indent=2) + '\n')
    print('Ledgerling conformance regression passed.')


if __name__ == '__main__':
    try:
        main()
    except (OSError, ValueError, KeyError, ET.ParseError, BadZipFile) as error:
        sys.exit(f'Conformance regression failed: {error}')
