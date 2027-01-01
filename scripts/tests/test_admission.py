"""Disposable authority and Maven boundary; no production credentials, pins or admission."""
from pathlib import Path
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'scripts'))
import admit_application as launcher
from evidence_double import proofs
from release import CONTRACT, GENERATOR, RUNTIME, ReleaseError, digest, properties

MODULE = 'io.github.gmcnicol:ledgerling:jar:0.4.4'


def synthetic_control(base, producers, profile='filing/1.0'):
    control = base / 'operator'
    pair = control / 'review'
    shutil.copytree(ROOT / 'qualification/profiles' / profile, pair)
    approval = pair / 'approval.properties'
    approval.write_text(approval.read_text().replace('purpose=fixture', 'purpose=application')
                        .replace('synthetic-reviewer', 'disposable-test-authority')
                        .replace('engineering-fixture-', 'synthetic-admission-'))
    (control / 'producers.properties').write_bytes(producers)
    identity = properties(approval.read_bytes())
    selection = control / 'selection.properties'
    selection.write_text(f"module={MODULE}\nauthority={identity['authority']}\nprovenance={identity['provenance']}\n"
                         f"approval={digest(approval.read_bytes())}\nproducers={digest(producers)}\n")
    # The independent channel is emulated outside both the proposed pair and the build directory.
    (base / 'active').write_text(digest(selection.read_bytes()))
    check = base / 'currency'
    check.write_text(f'''#!/usr/bin/env python3
from pathlib import Path
import sys
if sys.argv[1] != {MODULE!r}: sys.exit(1)
print(sys.argv[2], Path('active').read_text())
''')
    check.chmod(0o700)
    return control, check


class AdmissionTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.base = Path(tmp.name)
        self.app = self.base / 'candidate'
        self.app.mkdir()
        self.pins = {k: digest(k.encode()) for k in (RUNTIME, GENERATOR, CONTRACT)}
        self.control, self.check = synthetic_control(self.base, ''.join(f'{k}={v}\n' for k, v in self.pins.items()).encode())
        self.maven = self.base / 'maven'
        self.override = {}
        self.withdraw = False
        self.run_process = subprocess.run

    def build(self, args, **kwargs):
        if args[0] != self.maven:
            return self.run_process(args, **kwargs)
        self.assertEqual(args[-2:], ['clean', 'verify'])
        env = kwargs['env']
        self.assertNotIn('KERNEL_CONFORMANCE_FIXTURE_SHA256', env)
        self.assertNotIn('MAVEN_ARGS', env)
        review = self.control / 'review'
        identity = properties((review / 'approval.properties').read_bytes())
        profile = properties((review / 'profile.properties').read_bytes())
        fields = {'profile.' + k: v for k, v in identity.items()}
        fields.update(self.pins, module=MODULE, run=env['KERNEL_CONFORMANCE_ADMISSION_RUN'], origin='pinned',
                      application=digest(b'jar'), rules=identity['rules'], status='pass')
        fields.update({'profile.claim': 'application', 'profile.id': identity['profile'], 'format-version': '1',
                       'profile.approval': env['KERNEL_CONFORMANCE_APPROVAL_SHA256'], 'test-classpath': 'd' * 64})
        proofs(fields, profile)
        if self.override.get('wrong-handler'):
            fields['operation-proof.0.case'] = fields['operation-proof.0.case'].replace('.html(', '.other(')
        fields.update(self.override)
        target = self.app / 'target'
        (target / 'kernel-conformance').mkdir(parents=True)
        (target / 'ledgerling-0.4.4.jar').write_bytes(b'jar')
        (target / 'kernel-conformance/result.properties').write_text(''.join(f'{k}={v}\n' for k, v in fields.items()))
        if self.withdraw:
            (self.base / 'active').unlink()
        return subprocess.CompletedProcess(args, 0)

    def launch(self):
        with patch.object(subprocess, 'run', self.build):
            return launcher.admit(self.app, MODULE, self.control, self.maven, self.base / 'repo', self.check)

    def test_fresh_qualification_and_no_reuse(self):
        with patch.dict(os.environ, KERNEL_CONFORMANCE_FIXTURE_SHA256='fixture', MAVEN_ARGS='-DskipTests'):
            self.assertEqual(self.launch()['application'], digest(b'jar'))
        with self.assertRaises(ReleaseError):
            self.launch()

    def test_condition_handler_and_distinct_proof_are_required_for_shared_paths(self):
        other = self.base / 'aliases'
        other.mkdir()
        self.control, self.check = synthetic_control(other, (self.control / 'producers.properties').read_bytes(),
                                                     'filing-alias/1.0')
        self.launch()
        fields = properties((self.app / 'target/kernel-conformance/result.properties').read_bytes())
        pins = properties((self.control / 'review/profile.properties').read_bytes())
        for condition, changed, handler, sibling in (
                (';p=fragment;', ';p=other;', '.fragment(', '.html('),
                (';c=application/json;', ';c=text/plain;', '.invokeJson(', '.invoke(')):
            key = next(k for k, v in fields.items() if k.endswith('.case') and condition in v)
            case = fields[key]
            other_case = next(v for k, v in fields.items() if k.endswith('.case') and sibling in v
                              and v.split('|')[3] == case.split('|')[3])
            for value in (case.replace(condition, changed), case.replace(handler, sibling), other_case):
                with self.subTest(case=value), self.assertRaises(ReleaseError):
                    launcher.check_operations(MODULE, {**fields, key: value}, pins)
            without = {k: v for k, v in fields.items() if not k.startswith(key.removesuffix('case'))}
            with self.assertRaises(ReleaseError):
                launcher.check_operations(MODULE, without, pins)

    def test_unavailable_changed_or_withdrawn_currency(self):
        self.withdraw = True
        with self.assertRaisesRegex(ReleaseError, 'defer admission'):
            self.launch()
        shutil.rmtree(self.app / 'target')
        for value in (None, '0' * 64):
            if value:
                (self.base / 'active').write_text(value)
            with self.assertRaisesRegex(ReleaseError, 'defer admission'):
                self.launch()
            self.assertFalse((self.app / 'target').exists())

    def test_foreign_or_expired_selection(self):
        with self.assertRaises(ReleaseError):
            launcher.admit(self.app, MODULE, self.app, self.maven, self.base / 'repo', self.check)
        with self.assertRaises(ReleaseError):
            launcher.admit(self.app, MODULE + '1', self.control, self.maven, self.base / 'repo', self.check)
        with patch.object(launcher, 'datetime', wraps=launcher.datetime) as clock:
            clock.now.return_value = launcher.datetime.fromisoformat('2028-01-01T00:00:00Z')
            with self.assertRaisesRegex(ReleaseError, 'validity'):
                self.launch()

    def test_active_selection_cannot_authorise_fixture_or_substituted_producers(self):
        path = self.control / 'review/approval.properties'
        path.write_text(path.read_text().replace('purpose=application', 'purpose=fixture'))
        selection = self.control / 'selection.properties'
        fields = properties(selection.read_bytes())
        fields['approval'] = digest(path.read_bytes())
        selection.write_text(''.join(f'{k}={v}\n' for k, v in fields.items()))
        (self.base / 'active').write_text(digest(selection.read_bytes()))
        with self.assertRaisesRegex(ReleaseError, 'Inapplicable'):
            self.launch()
        (self.control / 'producers.properties').write_text(''.join(f'{k}={"a" * 64}\n' for k in self.pins))
        with self.assertRaisesRegex(ReleaseError, 'Wrong protected selection'):
            self.launch()
        self.assertFalse((self.app / 'target').exists())

    def test_report_cannot_substitute_approval_run_module_or_artifacts(self):
        for key, value in {'profile.claim': 'engineering-fixture-only', 'profile.purpose': 'fixture',
                           'profile.provenance': 'other', 'profile.authority': 'other', 'profile.approval': '0' * 64,
                           'profile.sha256': '0' * 64, 'application': '0' * 64, 'module': MODULE + '1',
                           'run': 'previous', 'status': 'fail', 'operation-proof.0.run': 'previous',
                           'operation-proof.0.outcome': 'unverified', CONTRACT: '0' * 64,
                           'operation-proof.0.mode': 'accept-worker', 'wrong-handler': True,
                           'operation-proof.0.destination': 'file', 'operation-proof.0.HANDLER': '',
                           'verified-case.8': 'Contract#other', 'profile.export': 'product'}.items():
            with self.subTest(field=key), self.assertRaises(ReleaseError):
                self.override = {key: value}
                self.launch()
            shutil.rmtree(self.app / 'target')
