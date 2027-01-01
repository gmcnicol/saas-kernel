#!/usr/bin/env python3
"""Run the isolated consumer on a verified stage; never put evidence in the payload."""
import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import uuid

from conformance_cases import (CASES, PIN_PROBES, PROBE_CONTROLS, REQUIRED_DETAILS, SHARDS,
                               check_inventories, review)
from release import (CONTRACT, GENERATOR, GROUP, MAX_METADATA, ROOT, RUNTIME, ReleaseError, digest,
                     external_directory, properties, read_file, require, unique_object, verify)


def fresh_run(value, seen):
    require(isinstance(value, str) and str(uuid.UUID(value, version=4)) == value and value not in seen,
            'Missing or reused qualification run')
    seen.add(value)


def check_report(name, case, data, record, seen):
    if name not in PROBE_CONTROLS:
        fresh_run(case['run'], seen)
    report = properties(data.replace(rb'\:', b':').replace(rb'\=', b'='))
    version = record['version']
    module = 'keep-in-touch-crm' if name == 'crm' else 'ledgerling'
    expected = {'module': f'{GROUP}:{module}:jar:{version}', 'format-version': '1',
                'rules': 'SK001-SK009/' + version, 'status': case['status'], 'run': case['run'], 'origin': 'pinned'}
    for artifact in (GENERATOR, RUNTIME, CONTRACT):
        expected[artifact] = record['files'][f'{artifact}-{version}.jar']
    require(case['report'] == digest(data) and expected.items() <= report.items(), 'Wrong report identity: ' + name)
    if case['status'] == 'pass' or name in ('crm', 'multi-unproved', 'multi-cross-scope'):
        folder, pin = review(name)
        approval = read_file(folder / 'approval.properties', MAX_METADATA)
        profile = read_file(folder / 'profile.properties', MAX_METADATA)
        identity = properties(approval)
        require(digest(approval) == pin == report['profile.approval']
                and digest(profile) == identity['sha256'] == report['profile.sha256']
                and report['profile.id'] == identity['profile'] and identity['purpose'] == 'fixture'
                and report['profile.claim'] == 'engineering-fixture-only'
                and all(report['profile.' + field] == identity[field] for field in
                        ('application', 'purpose', 'authority', 'version', 'provenance', 'from', 'until')),
                'Wrong profile or approval: ' + name)
    if case['status'] == 'pass':
        require(report.get('boot.start-class') == GROUP + '.ledgerling.LedgerlingApplication',
                'Wrong tested launcher: ' + name)
        check_operations(name, report, properties(profile))
    else:
        diagnostic = report['diagnostic']
        require(case['detail'] == diagnostic and case['rule'] + ':' in diagnostic, 'Wrong rejection: ' + name)
    return report


def check_operations(name, report, pins):
    scoped = pins['schema'] == '2'
    for key in ('schema', 'predecessors', 'lifecycle', 'export', 'erasure', 'downstream'):
        require(report['profile.' + key] == pins[key], 'Wrong lifecycle scope: ' + name)
    require(report['authorisation.checksum'] == pins['policy'] and report['semantic-index'] == pins['index']
            and re.fullmatch('[0-9a-f]{64}', report['semantic-pack.checksum']), 'Wrong semantic inputs: ' + name)
    routes = [route.rsplit(' ', 1) for route in pins['routes'].split(',')]
    handlers = dict(routes)
    require(len(handlers) == len(routes), 'Ambiguous handler: ' + name)
    exact = {}
    if scoped:
        pairs = [(route, key.removeprefix('operations.')) for key, value in pins.items()
                 if key.startswith('operations.') for route in value.split(',')]
        exact = {'caller-proof.' + action: pins['owner.' + action].split('|')[0] + '|' + pins['events.' + action]
                 + '|caller-exact|transaction,actor,rollback,commit,receipts,replay,conflict,queued-isolation,erasure'
                 for _, action in pairs}
        for key, value in pins.items():
            if key.startswith(('history.', 'scope.', 'operations.', 'events.')):
                require(report['profile.' + key] == value, 'Wrong workflow profile: ' + name)
    else:
        pairs = [(route, action) for route in handlers for action in pins if '.' in action]
    pending = set(pairs)
    require(pending and len(pending) == len(pairs) and {route for route, _ in pending} == handlers.keys()
            and {action for route, action in pending if route.startswith('POST ')} == {action for _, action in pending},
            'Missing or ambiguous reviewed operations: ' + name)
    require(exact == {k: v for k, v in report.items() if k.startswith('caller-proof.')},
            'Missing or mismatched exact execution: ' + name)
    require(report['operation-proof.version'] == '2'
            and {key.split('.')[1] for key in report if key.startswith('operation-proof.')} ==
            {'version', *map(str, range(len(pairs)))}
            and {key for key in report if key.endswith('.outcome')} ==
            {f'operation-proof.{i}.outcome' for i in range(len(pairs))},
            'Missing or extra operation proof: ' + name)
    for i in range(len(pairs)):
        prefix = f'operation-proof.{i}.'
        parts = report[prefix + 'case'].split('|')
        require(len(parts) == 13 and all(parts) and (parts[0], parts[3]) in pending, 'Unreviewed operation: ' + name)
        route, action = parts[0], parts[3]
        pending.remove((route, action))
        scope = pins['owner.' + action].split('|')[0] if scoped else pins['projection']
        worker = route.startswith('POST ')
        tables = pins['scope.' + scope if scoped else 'scope'].split(',')[:2 if worker else 1]
        events = [event.split('@')[0] for event in parts[6].split(',')]
        if scoped:
            require(report[prefix + 'scope'] == scope and events == pins['events.' + action].split(','),
                    'Mismatched workflow scope or Events: ' + name)
        require(parts[1].split('(')[0] == handlers[route] and parts[4].split('@')[0] == scope
                and parts[2] == report[prefix + 'mode'] == ('accept-worker' if worker else 'present')
                and parts[10:12] == [report['semantic-pack.checksum'], report['authorisation.checksum']]
                and report[prefix + 'target'] == parts[12] == '[' + ', '.join(sorted(tables)) + ']'
                and report[prefix + 'destination'] == ('HTTP:text/event-stream' if worker else 'HTTP:text/html')
                and all(report[prefix + role] for role in ('APPLICABILITY', 'HANDLER', 'PROJECTOR')),
                'Mismatched operation: ' + name)
        checkpoints = ('anonymous,tenant,actor,tenant-only,changed-authority,stale-source,stale-retry,'
                       'obsolete-authority-retry,exact-output,no-extra-effects,replay,conflict,live-lease,reclaim,'
                       'projection-rollback,retry,commit,audit,idempotent' if worker else
                       'anonymous,tenant,actor,stale-pack,stale-source,exact-output,no-extra-effects,fresh-bound-offer')
        require(report[prefix + 'observed'] == report[prefix + 'expected'] == checkpoints
                and report[prefix + 'outcome'] == 'passed'
                and all(report[prefix + field] == report[field] for field in
                        ('module', 'run', 'application', 'test-classpath', 'semantic-index', 'profile.id',
                         'profile.version', 'profile.sha256', 'profile.approval', 'profile.provenance')),
                'Mismatched operation inputs or checkpoints: ' + name)
    count = int(report['verified-cases'])
    require('diagnostic' not in report and 0 < count <= len(report), 'Incomplete proof: ' + name)
    cases = {report[f'verified-case.{i}'].replace(r'\#', '#') for i in range(count)}
    required = {'cleanInstallAndSupportedPredecessorsMatchReviewedStorage', 'storageOnlyLifecycleHasNoUnverifiedEndpoint',
                'promotesPendingInputAndRetainsOnlyReferencesAfterErasure', 'staleInputIsRemovedWithoutHistory',
                'delayedWorkerRetryRechecksTheOriginalLineageBeforeAnySecondEffect',
                *(f'boundedDestinations()[{i}]' for i in range(1, 5))}
    require(len(cases) == count and required <= {case.partition('#')[2] for case in cases},
            'Incomplete lifecycle or disclosure evidence: ' + name)


def evidence(directory, stage, record, build, invocation=None, shard=None):
    selected = SHARDS[shard] if shard else set(CASES)
    """Reconcile the same evidence at creation and promotion, not a claimed green summary."""
    files = {'results.json': read_file(directory / 'results.json', MAX_METADATA)}
    results = json.loads(files['results.json'], object_pairs_hook=unique_object)
    cases = results['cases']
    expected = {'schema': 2, 'source': record['sha'], 'tree': record['tree'],
                'invocation': invocation or results['invocation'], 'rules': 'SK001-SK009/' + record['version'],
                'receipt': digest(read_file(stage / 'release.json', MAX_METADATA)), 'cases': cases}
    require(type(results['schema']) is int and results == expected and isinstance(cases, dict) and cases.keys() == selected,
            'Wrong qualification inputs, invocation or case matrix')
    require({p.name for p in directory.iterdir() if p.is_dir()} == selected, 'Wrong qualification case directories')
    seen = set()
    fresh_run(results['invocation'], seen)
    controls = {}
    mutations = set()
    for name, (status, rule, tests) in CASES.items():
        if name not in selected:
            continue
        case = cases[name]
        control = PROBE_CONTROLS.get(name)
        code = None if control else int(status in ('fail', 'rejected'))
        keys = {'status', 'rule', 'tests', 'exit', 'detail', 'run', 'report'}
        if control:
            keys.add('control')
        require(set(case) == keys and type(case['tests']) is int and type(case['exit']) is type(code)
                and (case['status'], case['rule'], case['tests'], case['exit']) == (status, rule, tests, code)
                and isinstance(case['detail'], str), 'Unexpected outcome: ' + name)
        if rule:
            require(all(s in case['detail'] for s in (rule, *REQUIRED_DETAILS[name])), 'Missing diagnostic: ' + name)
        else:
            require(not case['detail'], 'Unexpected diagnostic: ' + name)
        path = directory / name
        # Do not retain Maven logs, POMs, raw test reports or arbitrary harness output.
        allowed = {'result.properties', 'probe.json'} if control else {
            'exit-code', 'cases.txt', 'result.properties', 'fixture.patch'}
        retained = {}
        if name in ('baseline', 'remodelled', 'profile-upgrade', 'greenfield', 'multi-workflow', 'extra-proven', 'crm'):
            folder, _ = review(name)
            for key in ('approval.properties', 'profile.properties'):
                retained[key] = read_file(folder / key, MAX_METADATA)
                allowed.add(key)
        if name == 'multi-workflow':
            history = read_file(ROOT / 'scripts/conformance/history-v1.tsv', MAX_METADATA)
            require(digest(history) == properties(retained['profile.properties'])['history.1'].split()[0],
                    'Wrong synthetic historical rows')
            retained['history-v1.tsv'] = history
            allowed.add('history-v1.tsv')
        present = {p.name for p in path.iterdir()}
        require(invocation or present <= allowed, 'Unexpected retained evidence')
        data = {key: read_file(path / key, MAX_METADATA) for key in present & allowed}
        require(invocation or retained.items() <= data.items(), 'Missing or changed profile evidence')
        data.update(retained)
        if not control:
            passed = data.get('cases.txt', b'').splitlines()
            require(data['exit-code'].strip() == str(code).encode() and len(passed) == len(set(passed)) == tests
                    and all(line.strip() for line in passed), 'Missing exit or passing tests: ' + name)
        if status in ('pass', 'fail'):
            report = check_report(name, case, data['result.properties'], record, seen)
            if name in PROBE_CONTROLS.values():
                require(re.fullmatch('[0-9a-f]{64}', report['application']) and report['application'] not in controls.values(),
                        'Invalid packaging control: ' + name)
                controls[name] = report['application']
            if control:
                proof = json.loads(data['probe.json'], object_pairs_hook=unique_object)
                require(not present.intersection({'exit-code', 'cases.txt'}) and case['control'] == control
                        and case['run'] == cases[control]['run'] and case['detail'].startswith('SK008:'),
                        'Wrong probe control: ' + name)
                if name in PIN_PROBES:
                    artifact = PIN_PROBES[name]
                    pins = {key: report[key] for key in (GENERATOR, RUNTIME, CONTRACT)}
                    pins[artifact] = '0' * 64
                    diagnostic = f"SK008: cannot match {artifact}:{record['version']} expected={pins[artifact]} actual={report[artifact]};"
                    require(proof == {'case': name, 'pins': pins} and case['detail'].startswith(diagnostic),
                            'Wrong producer hash probe: ' + name)
                else:
                    mutation = report['application']
                    require(re.fullmatch('[0-9a-f]{64}', mutation) and mutation not in mutations
                            and mutation not in controls.values()
                            and proof == {'case': name, 'original': controls[control], 'mutation': mutation},
                            'Wrong packaging probe: ' + name)
                    mutations.add(mutation)
                mutations.add(mutation)
        elif status == 'rejected' and tests:
            fresh_run(case['run'], seen)
            require(len(case['report']) == 64 and bytes.fromhex(case['report']).hex() == case['report']
                    and 'result.properties' not in data, 'Missing failure transcript: ' + name)
        else:
            require(case['run'] == case['report'] == '' and 'result.properties' not in data, 'Stale verdict: ' + name)
        files.update({name + '/' + key: value for key, value in data.items()})
    if not shard:
        check_inventories(directory)
    receipt = {'schema': 1, 'build': build, 'invocation': results['invocation'], 'rules': results['rules'],
               'source': record['sha'], 'tree': record['tree'], 'version': record['version'],
               'checksums': digest(read_file(stage / 'SHA256SUMS', MAX_METADATA)),
               'files': {key: digest(value) for key, value in files.items()}}
    files['part.json' if shard else 'qualification.json'] = (json.dumps(receipt, indent=2, sort_keys=True) + '\n').encode()
    return files


def verify_qualification(directory, stage, record, build, checksum):
    require({p.name for p in directory.iterdir()} == set(CASES) | {'results.json', 'qualification.json'},
            'Missing or unexpected qualification evidence')
    receipt = read_file(directory / 'qualification.json', MAX_METADATA)
    require(digest(receipt) == checksum and receipt == evidence(directory, stage, record, build)['qualification.json'],
            'Qualification does not match the successful build, stage and external results')


def failure_case(path, name):
    """Never copy logs, exception text, commands, paths or arbitrary Maven properties into CI evidence."""
    status, rule, tests = CASES[name]
    if name in PROBE_CONTROLS:
        return {'case': name, 'category': 'conformance', 'reason': 'invalid-verifier-probe',
                'expected': {'control': PROBE_CONTROLS[name], 'rule': rule, 'exit': None, 'tests': 0}}
    code = (path / 'exit-code').read_text().strip() if (path / 'exit-code').is_file() else ''
    log = (path / 'maven.log').read_text(errors='replace') if (path / 'maven.log').is_file() else ''
    rules = sorted(set(re.findall(r'\bSK00[1-9](?=[: ])', log)))
    totals = re.findall(r'^\[INFO\] Tests run: (\d{1,6}), Failures: 0, Errors: 0, Skipped: 0\s*$', log, re.M)
    observed = {'exit': int(code) if re.fullmatch(r'-?\d{1,3}', code) else None, 'rules': rules,
                'passing-suite-totals': [int(n) for n in totals[:10]]}
    category, reason = 'conformance', 'unexpected-verdict-or-proof'
    if not rules and code != '0':
        category, reason = 'infrastructure', 'maven-not-completed'
        for marker, cause in (('offline mode', 'offline-dependency'), ('Could not resolve', 'dependency-resolution'),
                              ('Non-resolvable parent', 'parent-pom'), ('No space left', 'disk-full'),
                              ('Disk quota exceeded', 'disk-quota'), ('Permission denied', 'permission'),
                              ('valid Docker environment', 'docker'), ('ContainerLaunchException', 'container'),
                              ('Cannot load packaged Cedar', 'native-cedar'), ('UnsupportedClassVersion', 'jdk'),
                              ('COMPILATION ERROR', 'compile'), ('There are test failures', 'test-failure')):
            if marker in log:
                reason = cause
                break
        # Only identify public Maven inputs independently present in the Invoker repository.
        cache = ROOT / 'taxi-generator/target/local-repository'
        missing = set()
        for group, artifact, ext, version in re.findall(
                r'\b([a-z][a-z0-9.]+):([a-z][a-z0-9.-]+):(jar|pom):([0-9][0-9.]+)\b', log):
            if (cache / group.replace('.', '/') / artifact / version / f'{artifact}-{version}.{ext}').is_file():
                missing.add(f'{group}:{artifact}:{ext}:{version}')
        if missing:
            observed['invoker-inputs'] = sorted(missing)[:10]
    return {'case': name, 'category': category, 'reason': reason,
            'expected': {'exit': int(bool(rule)), 'rule': rule, 'status': status, 'tests': tests}, 'observed': observed}


def record_failure(output, results, invocation, phase, code, error):
    # A gate may reject even complete-looking cases. Never reflect an exception's contents.
    failed = []
    for name in CASES:
        path = results / name
        marker = 'result.properties' if name in PROBE_CONTROLS else 'cases.txt'
        if path.is_dir() and (not (path / marker).exists() or str(error).endswith(': ' + name)):
            failed.append(failure_case(path, name))
    report = {'status': 'failed', 'phase': phase, 'invocation': invocation, 'consumer-exit': code, 'cases': failed,
              'category': 'evidence' if phase != 'consumer' else 'infrastructure' if not failed else 'case-failure'}
    transcript = results.parent / 'consumer.log'
    if transcript.is_file():
        summary = transcript.read_text(errors='replace')
        for token, reason in (('FileNotFoundError', 'missing-file'), ('No such file', 'missing-file'),
                              ('No space left', 'disk-full'), ('Permission denied', 'permission'),
                              ('Invalid cross-device link', 'cross-device'), ('SyntaxError', 'python-syntax'),
                              ('Missing Invoker repository', 'missing-invoker'), ('Conflicting third-party', 'seed-conflict'),
                              ('Traceback', 'harness-exception'), ('Unexpected', 'unexpected-result'),
                              ('Passing test', 'test-inventory'), ('changed', 'changed-input'),
                              ('resolve', 'dependency-resolution'), ('Conformance regression failed', 'case-assertion')):
            if token in summary:
                report['consumer-signal'] = reason
                break
    directory = external_directory(ROOT, output.with_name(output.name + '-failure'), new=True)
    directory.mkdir(mode=0o700)
    (directory / 'failure.json').write_text(json.dumps(report, indent=2, sort_keys=True) + '\n')
    print('Qualification failure: ' + json.dumps(report, sort_keys=True), file=sys.stderr)


def write_files(directory, files):
    directory.mkdir(mode=0o700)
    for name, data in files.items():
        path = directory / name
        path.parent.mkdir(exist_ok=True)
        with path.open('xb') as stream:
            stream.write(data)


def combine_parts(parts, results, stage, record, build, invocation):
    require({p.name for p in parts.iterdir()} == SHARDS.keys(), 'Wrong qualification partitions')
    combined = {}
    files = {}
    for shard, selected in SHARDS.items():
        folder = parts / shard
        require({p.name for p in folder.iterdir()} == selected | {'part.json', 'results.json'}, 'Wrong shard contents')
        part = evidence(folder, stage, record, build, shard=shard)
        require(part.pop('part.json') == read_file(folder / 'part.json', MAX_METADATA), 'Wrong shard receipt')
        summary = json.loads(part.pop('results.json'), object_pairs_hook=unique_object)
        cases = summary.pop('cases')
        require(summary['invocation'] == invocation and not combined.keys() & cases.keys(), 'Mixed or repeated shard')
        combined.update(cases)
        files.update(part)
    summary['cases'] = combined
    files['results.json'] = (json.dumps(summary, indent=2, sort_keys=True) + '\n').encode()
    write_files(results, files)


def qualify(stage, output, repository=None, invoker_repository=None, shard=None, combine=None, invocation=None):
    stage = external_directory(ROOT, stage)
    output = external_directory(ROOT, output, new=True)
    require(not output.is_relative_to(stage), 'Evidence must be outside the payload')
    require(not (shard and combine), 'Cannot combine and run a partition together')
    require(bool(shard or combine) == bool(invocation), 'Only partitioned runs take a common invocation')
    invocation = invocation or str(uuid.uuid4())
    with tempfile.TemporaryDirectory() as scratch:
        results = Path(scratch) / 'results'
        command = [sys.executable, 'scripts/test-conformance.py', '--repository', str(repository),
                   '--stage', str(stage), '--output', str(results), '--invocation', invocation]
        if invoker_repository is not None:
            command.extend(['--invoker-repository', str(invoker_repository)])
        if shard:
            command.extend(['--shard', shard])
        phase, code = 'stage-verification', None
        try:
            record = verify(ROOT, stage)
            checksums = read_file(stage / 'SHA256SUMS', MAX_METADATA)
            build = None
            if os.environ.get('GITHUB_EVENT_NAME') == 'pull_request':
                build = {'repository': os.environ['GITHUB_REPOSITORY'], 'head': os.environ['PR_HEAD_SHA'],
                         'run': int(os.environ['GITHUB_RUN_ID']), 'attempt': int(os.environ['GITHUB_RUN_ATTEMPT'])}
                require(record['sha'] == os.environ['GITHUB_SHA'], 'Wrong PR checkout')
            if combine:
                phase = 'combine'
                combine_parts(combine, results, stage, record, build, invocation)
            else:
                phase = 'consumer'
                log = Path(scratch) / 'consumer.log'
                with log.open('wb') as stream:
                    code = subprocess.run(command, cwd=ROOT, stdout=stream, stderr=subprocess.STDOUT).returncode
                for line in log.read_text(errors='replace').splitlines():
                    if re.fullmatch(r'[a-z0-9-]+: OK \(Maven [01], \d+ passing tests, \d+\.\ds\)', line):
                        print(line)
                require(code == 0, 'External consumer qualification failed')
            phase = 'stage-recheck'
            require(verify(ROOT, stage) == record and read_file(stage / 'SHA256SUMS', MAX_METADATA) == checksums,
                    'Stage changed during qualification')
            phase = 'evidence-validation'
            files = evidence(results, stage, record, build, invocation, shard)
            phase = 'evidence-write'
            checksum = digest(files['part.json' if shard else 'qualification.json'])
            with tempfile.TemporaryDirectory(dir=output.parent) as tmp:
                ready = Path(tmp) / 'ready'
                write_files(ready, files)
                if not shard and os.environ.get('GITHUB_OUTPUT'):
                    with open(os.environ['GITHUB_OUTPUT'], 'a', encoding='utf-8') as stream:
                        stream.write('checksum=' + checksum + '\n')
                ready.rename(output)
        except Exception as error:
            # Archive, XML and helper failures can contain untrusted data. Fail with a fixed phase only.
            record_failure(output, results, invocation, phase, code, error)
            raise ReleaseError('Failure in ' + phase + '; see sanitised failure.json') from None
    print(f'Validated {len(SHARDS[shard]) if shard else len(CASES)} external cases; evidence SHA-256: {checksum}')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--invoker-repository', type=Path)
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument('--repository', type=Path)
    source.add_argument('--combine', type=Path)
    parser.add_argument('--shard', choices=SHARDS)
    parser.add_argument('--invocation')
    for option in ('--stage', '--output'):
        parser.add_argument(option, type=Path, required=True)
    try:
        qualify(**vars(parser.parse_args()))
    except ReleaseError as error:
        sys.exit('Qualification refused: ' + str(error))
    except (OSError, KeyError, ValueError, TypeError):
        sys.exit('Qualification refused: missing or invalid evidence')
