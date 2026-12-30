"""Installed in disposable promotion test repos in place of the external Maven harness."""
import argparse
from hashlib import sha256
import json
import os
from pathlib import Path
import uuid

from conformance_cases import CASES, REQUIRED_DETAILS, review

parser = argparse.ArgumentParser()
for option in ('--repository', '--stage', '--output'):
    parser.add_argument(option, required=True, type=Path)
parser.add_argument('--invocation', required=True)
args = parser.parse_args()
scenario = os.environ['SCENARIO']
print('raw consumer output')
args.output.mkdir()
receipt = (args.stage / 'release.json').read_bytes()
record = json.loads(receipt)
version = record['version']
rules = 'SK001-SK009/' + version
cases = {}
for name, (status, rule, tests) in CASES.items():
    directory = args.output / name
    directory.mkdir()
    code = int(bool(rule))
    detail = rule + ': ' + ' '.join(REQUIRED_DETAILS[name]) if rule else ''
    (directory / 'maven.log').write_text('raw consumer output')
    if (scenario, name) in {('cache-miss', 'adoption'), ('unexpected-pass', 'project'), ('wrong-rule', 'baseline')}:
        message = {'cache-miss': 'Cannot access central in offline mode', 'unexpected-pass': 'BUILD SUCCESS',
                   'wrong-rule': '[ERROR] SK003: synthetic data'}[scenario]
        (directory / 'maven.log').write_text('password=never-retain-this\n' + message)
        (directory / 'exit-code').write_text('0' if scenario == 'unexpected-pass' else '1')
        raise SystemExit('raw consumer output never-retain-this')
    (directory / 'exit-code').write_text(str(code) + '\n')
    (directory / 'cases.txt').write_text(''.join(f'Test.method{i}\n' for i in range(tests)))
    run = report = ''
    if status in ('pass', 'fail'):
        run = str(uuid.uuid4())
        module = 'keep-in-touch-crm' if name == 'crm' else 'ledgerling'
        if scenario == 'reused-run' and name == 'remodelled':
            run = cases['baseline']['run']
        if scenario == 'wrong-module':
            module = 'other'
        fields = {'format-version': 1, 'origin': 'pinned', 'rules': rules, 'status': status, 'run': run,
                  'module': f'io.github.gmcnicol:{module}:jar:{version}'}
        for artifact in ('saas-kernel-taxi-generator', 'saas-kernel', 'saas-kernel-acceptance-contract'):
            fields[artifact] = record['files'][f'{artifact}-{version}.jar']
        folder, pin = review(name)
        identity = dict(line.split('=', 1) for line in (folder / 'approval.properties').read_text().splitlines())
        fields.update({'profile.' + k: v for k, v in identity.items()})
        fields.update({'profile.id': identity['profile'], 'profile.approval': pin, 'profile.claim': 'engineering-fixture-only', 'application': 'jar',
                       'test-classpath': 'classpath', 'semantic-index': 'index'})
        if scenario == 'wrong-profile':
            fields['profile.approval'] = '0' * 64
        if scenario == 'wrong-jar':
            fields['saas-kernel'] = '0' * 64
        if rule:
            fields['diagnostic'] = 'BUILD FAILURE' if scenario == 'generic' else detail
        else:
            fields.update({'verified-cases': 1, 'verified-case.0': 'WorkflowTest#passed', 'operation-proof.version': 2})
            pins = dict(line.split('=', 1) for line in (folder / 'profile.properties').read_text().splitlines()
                        if line and not line.startswith('#'))
            pairs = [(route, k.removeprefix('operations.')) for k, v in pins.items()
                     if k.startswith('operations.') for route in v.split(',')]
            fields['profile.predecessors'] = pins['predecessors']
            for i in range(len(pairs) or (6 if name == 'extra-proven' else 4)):
                prefix = f'operation-proof.{i}.'
                for key in ('module', 'run', 'application', 'test-classpath', 'semantic-index', 'profile.id',
                            'profile.version', 'profile.sha256', 'profile.approval', 'profile.provenance'):
                    fields[prefix + key] = fields[key]
                fields[prefix + 'mode'] = 'accept-worker' if i < 2 else 'present'
                fields[prefix + 'expected'] = 'anonymous'
                fields[prefix + 'observed'] = '' if scenario == 'missing-checkpoint' else 'anonymous'
                fields[prefix + 'case'] = f'operation-{i}'
                if pairs:
                    route, action = pairs[i]
                    scope = pins['owner.' + action].split('|')[0]
                    worker = route.startswith('POST ')
                    tables = pins['scope.' + scope].split(',')[:2 if worker else 1]
                    fields[prefix + 'target'] = target = '[' + ', '.join(sorted(tables)) + ']'
                    fields[prefix + 'scope'] = 'wrong' if scenario == 'wrong-scope' else scope
                    fields[prefix + 'mode'] = mode = 'accept-worker' if worker else 'present'
                    fields[prefix + 'destination'] = 'HTTP:text/event-stream' if worker else 'HTTP:text/html'
                    events = pins['events.' + action].split(',')
                    if scenario != 'missing-exact':
                        fields['caller-proof.' + action] = (scope + '|' + ','.join(events)
                                + '|caller-exact|transaction,actor,rollback,commit,receipts,replay,conflict,erasure')
                    if scenario == 'wrong-event-order':
                        events.reverse()
                    fields[prefix + 'case'] = '|'.join([route, 'handler', mode, action, scope, 'input',
                                                        ','.join(events), 'policy', 'callback', 'projector', 'pack', 'bundle', target])
                fields[f'operation-proof.{i}.outcome'] = 'unverified' if scenario == 'partial-operation' else 'passed'
        data = ''.join(f'{k}={v}\n' for k, v in fields.items()).replace(':', r'\:').encode()
        (directory / 'result.properties').write_bytes(data)
        report = sha256(data).hexdigest()
    elif status == 'rejected' and tests:
        run = str(uuid.uuid4())
        report = sha256(detail.encode()).hexdigest()
    cases[name] = {'exit': code, 'status': status, 'rule': rule, 'tests': tests, 'detail': detail,
                   'run': run, 'report': report}

results = {'schema': 1, 'source': record['sha'], 'tree': record['tree'], 'invocation': args.invocation,
           'receipt': sha256(receipt).hexdigest(), 'rules': rules, 'cases': cases}
if scenario == 'skipped':
    del cases['history-false']
elif scenario == 'failure':
    cases['baseline']['status'] = 'fail'
elif scenario == 'wrong-exit':
    (args.output / 'project/exit-code').write_text('0')
elif scenario == 'count-only':
    (args.output / 'history/cases.txt').unlink()
elif scenario == 'stale':
    (args.output / 'incremental-disabled/result.properties').touch()
elif scenario == 'wrong-invocation':
    results['invocation'] = str(uuid.uuid4())
elif scenario == 'wrong-receipt':
    results['receipt'] = '0' * 64
elif scenario == 'changed-stage':
    next(args.stage.glob('*-sources.jar')).write_bytes(b'changed')
(args.output / 'results.json').write_text(json.dumps(results))
if scenario == 'nonzero':
    raise SystemExit(1)
