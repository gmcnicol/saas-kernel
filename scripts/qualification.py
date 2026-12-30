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

from conformance_cases import CASES, REQUIRED_DETAILS, review
from release import (CONTRACT, GENERATOR, GROUP, MAX_METADATA, ROOT, RUNTIME, ReleaseError, digest,
                     external_directory, properties, read_file, require, unique_object, verify)


def fresh_run(value, seen):
    require(isinstance(value, str) and str(uuid.UUID(value, version=4)) == value and value not in seen,
            'Missing or reused qualification run')
    seen.add(value)


def check_report(name, case, data, record, seen):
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
        operations = {'extra-proven': 6, 'multi-workflow': 5}.get(name, 4)
        scoped = identity['schema'] == '2'
        pending = set()
        if scoped:
            pins = properties(profile)
            require(report['profile.schema'] == '2' and report['profile.predecessors'] == pins['predecessors'],
                    'Wrong workflow profile: ' + name)
            pending = {(route, key.removeprefix('operations.')) for key, value in pins.items()
                       if key.startswith('operations.') for route in value.split(',')}
            exact = {'caller-proof.' + action: pins['owner.' + action].split('|')[0] + '|' + pins['events.' + action]
                     + '|caller-exact|transaction,actor,rollback,commit,receipts,replay,conflict,erasure'
                     for _, action in pending}
            require(exact == {k: v for k, v in report.items() if k.startswith('caller-proof.')},
                    'Missing or mismatched exact execution: ' + name)
        modes = []
        for i in range(operations):
            prefix = f'operation-proof.{i}.'
            modes.append(report[prefix + 'mode'])
            if scoped:
                parts = report[prefix + 'case'].split('|')
                require(len(parts) == 13 and (parts[0], parts[3]) in pending, 'Unreviewed workflow operation: ' + name)
                route, action = parts[0], parts[3]
                pending.remove((route, action))
                scope = pins['owner.' + action].split('|')[0]
                worker = route.startswith('POST ')
                tables = pins['scope.' + scope].split(',')[:2 if worker else 1]
                require(report[prefix + 'scope'] == scope == parts[4].split('@')[0]
                        and parts[2] == modes[-1] == ('accept-worker' if worker else 'present')
                        and [event.split('@')[0] for event in parts[6].split(',')] == pins['events.' + action].split(',')
                        and report[prefix + 'target'] == parts[12] == '[' + ', '.join(sorted(tables)) + ']'
                        and report[prefix + 'destination'] == ('HTTP:text/event-stream' if worker else 'HTTP:text/html'),
                        'Mismatched workflow operation: ' + name)
            require(report[prefix + 'observed'] == report[prefix + 'expected'] != ''
                    and modes[-1] in ('accept-worker', 'present')
                    and all(report[prefix + field] == report[field] for field in
                            ('module', 'run', 'application', 'test-classpath', 'semantic-index', 'profile.id',
                             'profile.version', 'profile.sha256', 'profile.approval', 'profile.provenance')),
                    'Mismatched operation inputs or checkpoints: ' + name)
        require(not pending and modes.count('accept-worker') == (3 if name == 'multi-workflow' else 2)
                and report['operation-proof.version'] == '2'
                and {key for key in report if key.endswith('.outcome')} ==
                {f'operation-proof.{i}.outcome' for i in range(operations)}
                and all(report[f'operation-proof.{i}.outcome'] == 'passed' for i in range(operations))
                and len({report[f'operation-proof.{i}.case'] for i in range(operations)}) == operations,
                'Missing operation proof: ' + name)
        count = int(report['verified-cases'])
        require('diagnostic' not in report and 0 < count <= len(report)
                and len({report[f'verified-case.{i}'] for i in range(count)}) == count, 'Incomplete proof: ' + name)
    else:
        diagnostic = report['diagnostic']
        require(case['detail'] == diagnostic and case['rule'] + ':' in diagnostic, 'Wrong rejection: ' + name)


def evidence(directory, stage, record, build, invocation=None):
    """Reconcile the same evidence at creation and promotion, not a claimed green summary."""
    files = {'results.json': read_file(directory / 'results.json', MAX_METADATA)}
    results = json.loads(files['results.json'], object_pairs_hook=unique_object)
    cases = results['cases']
    expected = {'schema': 1, 'source': record['sha'], 'tree': record['tree'],
                'invocation': invocation or results['invocation'], 'rules': 'SK001-SK009/' + record['version'],
                'receipt': digest(read_file(stage / 'release.json', MAX_METADATA)), 'cases': cases}
    require(type(results['schema']) is int and results == expected and isinstance(cases, dict) and cases.keys() == CASES.keys(),
            'Wrong qualification inputs, invocation or case matrix')
    require({p.name for p in directory.iterdir() if p.is_dir()} == set(CASES), 'Wrong qualification case directories')
    seen = set()
    fresh_run(results['invocation'], seen)
    for name, (status, rule, tests) in CASES.items():
        case = cases[name]
        code = int(status in ('fail', 'rejected'))
        require(set(case) == {'status', 'rule', 'tests', 'exit', 'detail', 'run', 'report'}
                and type(case['tests']) is int and type(case['exit']) is int
                and (case['status'], case['rule'], case['tests'], case['exit']) == (status, rule, tests, code)
                and isinstance(case['detail'], str), 'Unexpected outcome: ' + name)
        if code:
            require(all(s in case['detail'] for s in (rule, *REQUIRED_DETAILS[name])), 'Missing diagnostic: ' + name)
        else:
            require(not case['detail'], 'Unexpected diagnostic: ' + name)
        path = directory / name
        # Do not retain Maven logs, POMs, raw test reports or arbitrary harness output.
        allowed = {'exit-code', 'cases.txt', 'result.properties', 'fixture.patch'}
        retained = {}
        if name in ('baseline', 'remodelled', 'profile-upgrade', 'greenfield', 'multi-workflow', 'crm'):
            folder, _ = review(name)
            for key in ('approval.properties', 'profile.properties'):
                retained[key] = read_file(folder / key, MAX_METADATA)
                allowed.add(key)
        present = {p.name for p in path.iterdir()}
        require(invocation or present <= allowed, 'Unexpected retained evidence')
        data = {key: read_file(path / key, MAX_METADATA) for key in present & allowed}
        require(invocation or retained.items() <= data.items(), 'Missing or changed profile evidence')
        data.update(retained)
        passed = data.get('cases.txt', b'').splitlines()
        require(data['exit-code'].strip() == str(code).encode() and len(passed) == len(set(passed)) == tests
                and all(line.strip() for line in passed), 'Missing exit or passing tests: ' + name)
        if status in ('pass', 'fail'):
            check_report(name, case, data['result.properties'], record, seen)
        elif status == 'rejected' and tests:
            fresh_run(case['run'], seen)
            require(len(case['report']) == 64 and bytes.fromhex(case['report']).hex() == case['report']
                    and 'result.properties' not in data, 'Missing failure transcript: ' + name)
        else:
            require(case['run'] == case['report'] == '' and 'result.properties' not in data, 'Stale verdict: ' + name)
        files.update({name + '/' + key: value for key, value in data.items()})
    receipt = {'schema': 1, 'build': build, 'invocation': results['invocation'], 'rules': results['rules'],
               'source': record['sha'], 'tree': record['tree'], 'version': record['version'],
               'checksums': digest(read_file(stage / 'SHA256SUMS', MAX_METADATA)),
               'files': {key: digest(value) for key, value in files.items()}}
    files['qualification.json'] = (json.dumps(receipt, indent=2, sort_keys=True) + '\n').encode()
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
    failed = [failure_case(results / name, name) for name in CASES
              if (results / name).is_dir() and (not (results / name / 'cases.txt').exists()
                                               or str(error).endswith(': ' + name))]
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


def qualify(repository, stage, output, invoker_repository=None):
    stage = external_directory(ROOT, stage)
    output = external_directory(ROOT, output, new=True)
    require(not output.is_relative_to(stage), 'Evidence must be outside the payload')
    invocation = str(uuid.uuid4())
    with tempfile.TemporaryDirectory() as scratch:
        results = Path(scratch) / 'results'
        command = [sys.executable, 'scripts/test-conformance.py', '--repository', str(repository),
                   '--stage', str(stage), '--output', str(results), '--invocation', invocation]
        if invoker_repository is not None:
            command.extend(['--invoker-repository', str(invoker_repository)])
        phase, code = 'stage-verification', None
        try:
            record = verify(ROOT, stage)
            checksums = read_file(stage / 'SHA256SUMS', MAX_METADATA)
            build = None
            if os.environ.get('GITHUB_EVENT_NAME') == 'pull_request':
                build = {'repository': os.environ['GITHUB_REPOSITORY'], 'head': os.environ['PR_HEAD_SHA'],
                         'run': int(os.environ['GITHUB_RUN_ID']), 'attempt': int(os.environ['GITHUB_RUN_ATTEMPT'])}
                require(record['sha'] == os.environ['GITHUB_SHA'], 'Wrong PR checkout')
            phase = 'consumer'
            with (Path(scratch) / 'consumer.log').open('wb') as stream:
                code = subprocess.run(command, cwd=ROOT, stdout=stream, stderr=subprocess.STDOUT).returncode
            require(code == 0, 'External consumer qualification failed')
            phase = 'stage-recheck'
            require(verify(ROOT, stage) == record and read_file(stage / 'SHA256SUMS', MAX_METADATA) == checksums,
                    'Stage changed during qualification')
            phase = 'evidence-validation'
            files = evidence(results, stage, record, build, invocation)
            phase = 'evidence-write'
            checksum = digest(files['qualification.json'])
            with tempfile.TemporaryDirectory(dir=output.parent) as tmp:
                ready = Path(tmp) / 'ready'
                ready.mkdir(mode=0o700)
                for name, data in files.items():
                    path = ready / name
                    path.parent.mkdir(exist_ok=True)
                    with path.open('xb') as stream:
                        stream.write(data)
                if os.environ.get('GITHUB_OUTPUT'):
                    with open(os.environ['GITHUB_OUTPUT'], 'a', encoding='utf-8') as stream:
                        stream.write('checksum=' + checksum + '\n')
                ready.rename(output)
        except Exception as error:
            # Archive, XML and helper failures can contain untrusted data. Fail with a fixed phase only.
            record_failure(output, results, invocation, phase, code, error)
            raise ReleaseError('Failure in ' + phase + '; see sanitised failure.json') from None
    print(f'Validated {len(CASES)} external cases; qualification SHA-256: {checksum}')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--invoker-repository', type=Path)
    for option in ('--repository', '--stage', '--output'):
        parser.add_argument(option, type=Path, required=True)
    try:
        qualify(**vars(parser.parse_args()))
    except ReleaseError as error:
        sys.exit('Qualification refused: ' + str(error))
    except (OSError, KeyError, ValueError, TypeError):
        sys.exit('Qualification refused: missing or invalid evidence')
