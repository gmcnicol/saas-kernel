"""Release qualification is separate from the reviewed payload and precedes publication."""
import json
import shutil
import subprocess
import sys
import tempfile
import textwrap
import unittest
import uuid

from test_promotion import PromotionFixture, ROOT, release


class QualificationTests(PromotionFixture):
    def refused(self):
        result = self.promote()
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse(self.output.exists())
        self.assertEqual(self.run_git('rev-parse', 'HEAD'), self.main_sha)
        calls = (self.base / 'calls.jsonl').read_text().splitlines()
        for call in map(json.loads, calls):
            self.assertTrue(call[:2] == ['run', 'download'] or (call[0] == 'api' and len(call) == 2))
        return result.stderr

    def test_040_is_eligible_but_cannot_promote_without_qualification(self):
        self.candidate()
        base = self.run_git('rev-parse', 'HEAD^1^1')
        result = subprocess.run(['python3', 'scripts/release.py', 'check-version', base, '--for-publication'],
                                cwd=self.root, env=self.environment, capture_output=True, text=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(json.loads(result.stdout), {'version': '0.4.0', 'previous': '0.2.0', 'release': True})
        self.output.unlink()
        self.assertIn('qualification', self.refused())

    def test_unsuccessful_qualification_retains_only_safe_non_promotable_outcomes(self):
        self.candidate('0.4.1')
        for scenario, name, category, rule, observed in (
                ('cache-miss', 'adoption', 'infrastructure', '', []),
                ('unexpected-pass', 'project', 'conformance', 'SK002', []),
                ('wrong-rule', 'baseline', 'conformance', '', ['SK003'])):
            with self.subTest(scenario=scenario):
                self.qualify(scenario)
                directory = self.base / 'evidence-failure'
                self.assertEqual([p.name for p in directory.iterdir()], ['failure.json'])
                raw = (directory / 'failure.json').read_text()
                self.assertNotIn('never-retain-this', raw)
                report = json.loads(raw)
                self.assertEqual(report['status'], 'failed')
                case, = report['cases']
                self.assertEqual((case['case'], case['category'], case['expected']['rule'], case['observed']['rules']),
                                 (name, category, rule, observed))
                self.assertNotEqual(case['expected']['exit'], case['observed']['exit'])
                (directory / 'failure.json').unlink()
                directory.rmdir()

    def test_invalid_stage_is_evidence_failure_before_consumer_launch(self):
        self.candidate('0.4.1')
        (self.directory / 'saas-kernel-0.4.1.jar').write_bytes(b'changed')
        self.qualify('invalid-stage')
        report = json.loads((self.base / 'evidence-failure/failure.json').read_text())
        self.assertEqual((report['phase'], report['category'], report['consumer-exit']),
                         ('stage-verification', 'evidence', None))

    def test_no_receipt_on_missing_failed_or_unrelated_consumer_proof(self):
        self.candidate('0.4.1')
        for scenario in ('nonzero', 'failure', 'skipped', 'generic', 'wrong-exit', 'count-only', 'stale',
                         'partial-operation', 'wrong-scope', 'wrong-event-order', 'missing-exact', 'missing-checkpoint',
                         'wrong-history', 'short-proof', 'wrong-launcher', 'missing-isolation',
                         'bad-pin', 'changed-test-name', 'wrong-control', 'wrong-probe-run', 'wrong-original', 'duplicate-mutation', 'fake-probe-exit',
                         'wrong-profile', 'wrong-module', 'wrong-jar', 'wrong-invocation', 'wrong-receipt', 'reused-run', 'changed-stage'):
            with self.subTest(scenario=scenario):
                self.qualify(scenario)
                failure = self.base / 'evidence-failure/failure.json'
                self.assertEqual(json.loads(failure.read_text())['status'], 'failed')
                failure.unlink()
                failure.parent.rmdir()

    def test_packaging_probes_share_only_their_control_and_never_claim_an_extra_test_run(self):
        self.candidate('0.4.1')
        self.qualify()
        cases = json.loads((self.evidence / 'results.json').read_text())['cases']
        probes = {name for name, case in cases.items() if 'control' in case}
        self.assertEqual(probes, {'package-' + kind for kind in (
            'non-entry', 'other-main', 'changed', 'removed', 'added', 'renamed', 'duplicate', 'policy', 'index', 'resource')}
                         | {'mismatched-hash', 'wrong-runtime', 'wrong-generator'})
        for name in probes:
            case = cases[name]
            control = 'package-second-main' if name == 'package-other-main' else 'baseline'
            self.assertEqual((case['control'], case['run'], case['exit'], case['tests']),
                             (control, cases[control]['run'], None, 0))
            self.assertEqual({p.name for p in (self.evidence / name).iterdir()}, {'probe.json', 'result.properties'})

    def test_shards_are_disjoint_and_only_a_complete_same_attempt_can_qualify(self):
        self.candidate('0.4.1')
        parts = self.base / 'parts'
        parts.mkdir()
        run = str(uuid.uuid4())
        env = dict(self.environment, GITHUB_SHA=self.build_sha, GITHUB_RUN_ID='123', GITHUB_RUN_ATTEMPT='1',
                   GITHUB_EVENT_NAME='pull_request', PR_HEAD_SHA=self.metadata['pulls'][0]['head']['sha'], SCENARIO='')
        self.run_git('checkout', '--detach', self.build_sha)
        def invoke(output, *args, ok=True, **overrides):
            result = subprocess.run([sys.executable, 'scripts/qualification.py', '--stage', str(self.directory),
                                     '--output', str(output), '--invocation', run, *args], cwd=self.root,
                                    env={**env, **overrides}, capture_output=True, text=True)
            self.assertEqual(result.returncode == 0, ok, result.stdout + result.stderr)
            self.assertEqual(output.exists(), ok)
        try:
            names = set()
            for shard in ('controls', 'projects', 'workflows', 'operations', 'disclosure'):
                path = parts / shard
                invoke(path, '--repository', str(self.base), '--shard', shard)
                self.assertFalse((path / 'qualification.json').exists())
                self.assertFalse(list(path.rglob('*.log')))
                selected = set(json.loads((path / 'results.json').read_text())['cases'])
                self.assertFalse(names.intersection(selected))
                names.update(selected)
            self.assertEqual(len(names), 65)
            merge = ('--combine', str(parts))
            invoke(self.base / 'wrong-attempt', *merge, ok=False, GITHUB_RUN_ATTEMPT='2')
            invoke(self.base / 'mixed', *merge, '--invocation', str(uuid.uuid4()), ok=False)
            shutil.copytree(parts / 'controls', parts / 'duplicate')
            invoke(self.base / 'extra', *merge, ok=False)
            shutil.rmtree(parts / 'duplicate')
            final = self.base / 'combined'
            invoke(final, *merge)
            self.assertEqual(set(json.loads((final / 'results.json').read_text())['cases']), names)
            self.assertTrue((final / 'qualification.json').is_file())
            (parts / 'controls/baseline/cases.txt').write_text('stale')
            invoke(self.base / 'stale', *merge, ok=False)
            shutil.rmtree(parts / 'controls')
            invoke(self.base / 'missing', *merge, ok=False)
        finally:
            self.run_git('checkout', '--detach', self.main_sha)

    def test_only_original_exact_qualification_allows_retry_on_fresh_runner(self):
        self.candidate('0.4.1')
        self.qualify()
        artifacts = self.metadata['artifacts']['artifacts']
        original = artifacts.pop()
        self.refused()
        artifacts.append(original)
        receipt = self.evidence / 'qualification.json'
        data = receipt.read_bytes()
        report = self.evidence / 'project/result.properties'
        report_bytes = report.read_bytes()
        for scenario in ('expired', 'duplicate', 'hash', 'source', 'stage', 'run', 'attempt', 'local', 'missing', 'report'):
            with self.subTest(scenario=scenario):
                self.destination = self.base / scenario
                artifacts[1:] = [original.copy()]
                receipt.write_bytes(data)
                record = json.loads(data)
                if scenario == 'expired':
                    artifacts[1]['expired'] = True
                elif scenario == 'duplicate':
                    artifacts.append(original)
                elif scenario == 'hash':
                    receipt.write_bytes(data + b' ')
                elif scenario == 'missing':
                    receipt.unlink()
                elif scenario == 'report':
                    report.write_bytes(b'status=fail')
                else:
                    if scenario == 'source':
                        record['source'] = self.main_sha
                    elif scenario == 'stage':
                        record['checksums'] = '0' * 64
                    elif scenario == 'local':
                        record['build'] = None
                    else:
                        record['build'][scenario] += 1
                    receipt.write_text(json.dumps(record, sort_keys=True, indent=2) + '\n')
                    artifacts[1]['name'] = original['name'][:-64] + release.digest(receipt.read_bytes())
                self.refused()
        # Restore the original pre-merge artifact, not a second qualification or rebuild.
        self.destination = self.base / 'retry'
        report.write_bytes(report_bytes)
        result = self.promote()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(release.verify(self.root, self.destination), release.verify(self.root, self.directory))


class QualificationWorkflowTests(unittest.TestCase):
    def test_required_job_refuses_missing_shards_before_issuing_a_receipt(self):
        build = (ROOT / '.github/workflows/build.yml').read_text()
        self.assertIn('needs: [producer, consumers]', build)
        self.assertIn('fail-on-cache-miss: true', build)
        self.assertIn('shard: [controls, projects, workflows, operations, disclosure]', build)
        gate = build.split('Require successful production and every applicable partition', 1)[1]
        script = textwrap.dedent(gate.split('        run: |\n', 1)[1].split('      - uses:', 1)[0])
        for producer, consumers, release, expected in (
                ('success', 'success', 'true', True), ('success', 'skipped', 'false', True),
                ('failure', 'skipped', '', False), ('success', 'skipped', 'true', False),
                ('success', 'failure', 'true', False), ('success', 'cancelled', 'true', False)):
            result = subprocess.run(['bash', '-eu', '-c', script],
                                    env=dict(PRODUCER=producer, CONSUMERS=consumers, RELEASE=release))
            self.assertEqual(result.returncode == 0, expected)
        self.assertLess(gate.index('--combine'), gate.index('name: kernel-qualification-'))

    def test_failure_stops_before_upload_tag_sign_deploy_and_release(self):
        build = (ROOT / '.github/workflows/build.yml').read_text()
        publish = (ROOT / '.github/workflows/release.yml').read_text()
        for workflow, order in (
            (build, ('clean install', 'scripts/release.py stage', 'scripts/qualification.py',
                     'steps.qualification.outputs.checksum', 'name: kernel-release-')),
            (publish, ('--for-publication', 'needs: version', 'scripts/promote.py', 'scripts/release.py verify ',
                       'scripts/check_distribution.py', 'gpg --batch --import', 'Unexpected release signer',
                       'central.py plan', 'scripts/release.py probe', 'gh api --method POST',
                       'sign-and-deploy-file', 'verify-published', 'verify-published-consumer.py',
                       'central.py submit', 'name: central-deployment-', 'central.py confirm',
                       'central-published" --registry central', 'central-consumer" --registry central',
                       'central.py finish', 'gh release create', 'gh release download', 'gh release edit')),
        ):
            offsets = [workflow.index(step) for step in order]
            self.assertEqual(offsets, sorted(offsets))
            self.assertNotIn('continue-on-error', workflow)
            self.assertNotIn('always()', workflow[:offsets[-1]])
        self.assertIn("if: failure() && steps.qualification.outcome == 'failure'", build)
        self.assertIn('kernel-qualification-failure/failure.json', build)
        self.assertIn("if: steps.registry.outputs.state == 'empty'", publish)
        self.assertNotIn('scripts/qualification.py', publish)

    def test_existing_tag_never_moves_and_matching_completed_registry_never_redeploys(self):
        workflow = (ROOT / '.github/workflows/release.yml').read_text()
        body = workflow.split('id: registry', 1)[1].split('        run: |\n', 1)[1].split('\n      - name:', 1)[0]
        # Execute only preflight, replacing the registry probe and all GitHub calls.
        script = '''
        python3() {
          if [[ "$1" == -c ]]; then command python3 "$@"; else echo "{\\"state\\":\\"$STATE\\"}"; fi
        }
        gh() {
          if [[ "$2" == --method ]]; then echo "$3" >&2; return; fi
          if [[ "$TAG" == absent ]]; then echo 'HTTP 404' >&2; return 1; fi
          echo "$TAG"
        }
        '''
        with tempfile.TemporaryDirectory() as root:
            for state, tag, ok, reserve in (('empty', 'absent', True, True), ('empty', 'same', True, False),
                                            ('complete', 'same', True, False), ('empty', 'other', False, False),
                                            ('complete', 'absent', False, False)):
                with self.subTest(state=state, tag=tag):
                    env = dict(STATE=state, TAG=tag, BUILD_SHA='same', VERSION='0.4.1', RUNNER_TEMP=root,
                               GITHUB_OUTPUT=root + '/out', GITHUB_REPOSITORY='example/kernel')
                    result = subprocess.run(['bash', '-euo', 'pipefail', '-c', script + textwrap.dedent(body)],
                                            env=env, cwd=root, capture_output=True, text=True)
                    self.assertEqual(result.returncode == 0, ok, result.stderr)
                    self.assertEqual('POST' in result.stderr, reserve)
