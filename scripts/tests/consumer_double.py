"""Installed in disposable promotion test repos in place of the external Maven harness."""
import argparse
from hashlib import sha256
import json
import os
from pathlib import Path
import uuid

from conformance_cases import CASES, PIN_PROBES, PROBE_CONTROLS, REQUIRED_DETAILS, SHARDS, review
from evidence_double import proofs

parser = argparse.ArgumentParser()
for option in ('--repository', '--stage', '--output'):
    parser.add_argument(option, required=True, type=Path)
parser.add_argument('--invocation', required=True)
parser.add_argument('--shard')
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
    if args.shard and name not in SHARDS[args.shard]:
        continue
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
    control = PROBE_CONTROLS.get(name)
    if control:
        code = None
        original = sha256(control.encode()).hexdigest()
        mutation = sha256(name.encode()).hexdigest()
        if scenario == 'duplicate-mutation' and name == 'package-removed':
            mutation = sha256(b'package-changed').hexdigest()
        if scenario == 'wrong-original':
            original = 'f' * 64
        (directory / 'probe.json').write_text(json.dumps(dict(case=name, original=original, mutation=mutation)))
    else:
        (directory / 'exit-code').write_text(str(code) + '\n')
        inventory = [f'Test.method{i}' for i in range(tests)]
        if name not in ('adoption', 'crm') and tests >= 128:
            inventory = inventory[:128]
            if status != 'disabled':
                inventory.extend(f'io.github.gmcnicol.ledgerling.StorageLifecycleTests.check{i}' for i in range(7))
            if tests in (129, 136):
                inventory.append('io.github.gmcnicol.ledgerling.TypedWorkflowTests.approvesProjectAndStartsDeliveryWithSharedHistory')
            inventory = inventory[:tests]
            if name == 'logging' and scenario == 'changed-test-name':
                inventory[0] = 'Test.substituted'
        (directory / 'cases.txt').write_text(''.join(n + '\n' for n in inventory))
    run = report = ''
    if status in ('pass', 'fail'):
        run = cases[control]['run'] if control and scenario != 'wrong-probe-run' else str(uuid.uuid4())
        module = 'keep-in-touch-crm' if name == 'crm' else 'ledgerling'
        if scenario == 'reused-run' and name == 'remodelled':
            run = cases['baseline']['run']
        if scenario == 'wrong-module':
            module = 'other'
        fields = {'format-version': 1, 'origin': 'pinned', 'rules': rules, 'status': status, 'run': run,
                  'module': f'io.github.gmcnicol:{module}:jar:{version}'}
        for artifact in ('saas-kernel-taxi-generator', 'saas-kernel', 'saas-kernel-acceptance-contract'):
            fields[artifact] = record['files'][f'{artifact}-{version}.jar']
        if name in PIN_PROBES:
            artifact = PIN_PROBES[name]
            pins = {key: fields[key] for key in ('saas-kernel-taxi-generator', 'saas-kernel', 'saas-kernel-acceptance-contract')}
            pins[artifact] = '0' * 64
            detail = f'SK008: cannot match {artifact}:{version} expected={pins[artifact]} actual={fields[artifact]};'
            if scenario == 'bad-pin':
                pins[artifact] = fields[artifact]
            (directory / 'probe.json').write_text(json.dumps(dict(case=name, pins=pins)))
        folder, pin = review(name)
        identity = dict(line.split('=', 1) for line in (folder / 'approval.properties').read_text().splitlines())
        fields.update({'profile.' + k: v for k, v in identity.items()})
        fields.update({'profile.id': identity['profile'], 'profile.approval': pin, 'profile.claim': 'engineering-fixture-only', 'application': mutation if control else sha256(name.encode()).hexdigest(),
                       'test-classpath': 'classpath', 'semantic-index': 'index'})
        if scenario == 'wrong-profile':
            fields['profile.approval'] = '0' * 64
        if scenario == 'wrong-jar':
            fields['saas-kernel'] = '0' * 64
        if rule:
            fields['diagnostic'] = 'BUILD FAILURE' if scenario == 'generic' else detail
        else:
            pins = dict(line.split('=', 1) for line in (folder / 'profile.properties').read_text().splitlines()
                        if line and not line.startswith('#'))
            fields['boot.start-class'] = ('other.Launcher' if scenario == 'wrong-launcher' else
                                          'io.github.gmcnicol.ledgerling.LedgerlingApplication')
            proofs(fields, pins, scenario)
        data = ''.join(f'{k}={v}\n' for k, v in fields.items()).replace(':', r'\:').encode()
        (directory / 'result.properties').write_bytes(data)
        report = sha256(data).hexdigest()
    elif status == 'rejected' and tests:
        run = str(uuid.uuid4())
        report = sha256(detail.encode()).hexdigest()
    cases[name] = {'exit': code, 'status': status, 'rule': rule, 'tests': tests, 'detail': detail,
                   'run': run, 'report': report}
    if control:
        cases[name]['control'] = control

results = {'schema': 2, 'source': record['sha'], 'tree': record['tree'], 'invocation': args.invocation,
           'receipt': sha256(receipt).hexdigest(), 'rules': rules, 'cases': cases}
if scenario == 'wrong-control':
    cases['package-other-main']['control'] = 'baseline'
elif scenario == 'fake-probe-exit':
    cases['package-non-entry']['exit'] = 1
elif scenario == 'skipped':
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
