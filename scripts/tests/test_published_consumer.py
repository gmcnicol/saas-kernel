import importlib.util
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
import xml.etree.ElementTree as ET
from zipfile import ZipFile

SPEC = importlib.util.spec_from_file_location('published_consumer', Path(__file__).parents[1] / 'verify-published-consumer.py')
consumer = importlib.util.module_from_spec(SPEC)
with patch.object(sys, 'path', [str(Path(__file__).resolve().parents[1]), *sys.path]):
    SPEC.loader.exec_module(consumer)

# The standalone fixture checks that its parent matches the tested release.
VERSION = ET.parse(consumer.ROOT / 'pom.xml').findtext('{http://maven.apache.org/POM/4.0.0}version')


class PublishedConsumerTests(unittest.TestCase):
    def test_new_consumer_has_pinned_version_empty_repository_and_no_secret_values(self):
        with tempfile.TemporaryDirectory() as temporary:
            destination = Path(temporary) / 'proof'
            with patch.dict('os.environ', {'GITHUB_TOKEN': 'not-a-real-token'}):
                application, repository = consumer.prepare_consumer(destination, '0.2.0')
            pom = (application / 'pom.xml').read_text()
            self.assertIn('<kernel.version>0.2.0</kernel.version>', pom)
            self.assertNotIn('@project.version@', pom)
            self.assertFalse(repository.exists())
            self.assertFalse((application / 'target').exists())
            settings = (destination / 'settings.xml').read_text()
            ET.fromstring(settings)
            self.assertIn('${env.GITHUB_TOKEN}', settings)
            self.assertNotIn('not-a-real-token', settings)
            self.assertEqual((destination / 'settings.xml').stat().st_mode & 0o777, 0o600)
            with self.assertRaises(FileExistsError):
                consumer.prepare_consumer(destination, '0.2.0')

    def resolved(self, repo):
        receipt = {'version': VERSION, 'files': {}}
        for artifact in consumer.artifacts(VERSION):
            path = repo / 'io/github/gmcnicol' / artifact / VERSION
            path.mkdir(parents=True)
            for suffix in ('.jar', '.pom'):
                name = f'{artifact}-{VERSION}{suffix}'
                receipt['files'][name] = consumer.digest(name.encode())
                (path / name).write_text(name)
        return receipt

    def test_resolved_jars_and_poms_must_match_for_all_three_coordinates(self):
        with tempfile.TemporaryDirectory() as temporary:
            repo = Path(temporary)
            receipt = self.resolved(repo)
            coordinates = consumer.artifacts(VERSION)
            consumer.check_resolved(repo, receipt, coordinates)
            for path in repo.rglob('*.jar'):
                for original in (path, path.with_suffix('.pom')):
                    original.write_text('wrong')
                    with self.assertRaisesRegex(consumer.ReleaseError, 'wrong'):
                        consumer.check_resolved(repo, receipt, coordinates)
                    original.write_text(original.name)
            next(repo.rglob('saas-kernel-acceptance-contract-*.jar')).unlink()
            with self.assertRaises(consumer.ReleaseError):
                consumer.check_resolved(repo, receipt, coordinates)

    def test_registry_proof_uses_standalone_consumer_and_receipt_pins_not_reactor_outputs(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            repo = root / 'local-repository'
            receipt = {'version': VERSION, 'files': {f'{a}-{VERSION}.jar': consumer.digest(a.encode())
                                                    for a in consumer.artifacts(VERSION)}}
            with patch.object(consumer.subprocess, 'run', return_value=subprocess.CompletedProcess([], 0, '')) as run:
                # No downloaded binaries: a successful Maven exit alone is not a pass.
                with self.assertRaisesRegex(consumer.ReleaseError, 'regular file'):
                    consumer.prove_contract(repo, receipt)
            command = run.call_args.args[0]
            app = root / 'remodelled'
            self.assertEqual(run.call_args.kwargs['cwd'], app)
            self.assertEqual(run.call_args.kwargs['env']['MAVEN_BASEDIR'], str(app))
            self.assertIn(f'-Dmaven.repo.local={repo}', command)
            self.assertFalse(repo.exists())
            self.assertIn('-Dkernel.conformance=true', command)
            self.assertEqual(command[-2:], ['clean', 'verify'])
            pins = root / 'identities.properties'
            self.assertIn(f'-Dkernel.conformance.identities={pins}', command)
            self.assertEqual(set(pins.read_text().splitlines()),
                             {f'{a}={consumer.digest(a.encode())}' for a in consumer.artifacts(VERSION)})
            model = ET.parse(app / 'pom.xml')
            ns = {'m': 'http://maven.apache.org/POM/4.0.0'}
            self.assertEqual(model.findtext('m:parent/m:artifactId', namespaces=ns), 'spring-boot-starter-parent')
            dependencies = model.findall('m:dependencies/m:dependency[m:artifactId="saas-kernel-acceptance-contract"]', ns)
            self.assertEqual(len(dependencies), 1)
            self.assertEqual(dependencies[0].findtext('m:scope', namespaces=ns), 'test')
            self.assertEqual(dependencies[0].findtext('m:version', namespaces=ns), '${project.version}')

    def test_published_proof_checks_enabled_failure_disabled_success_and_boot_isolation(self):
        def build(app, repo, *options, **kwargs):
            enabled = '-Dkernel.conformance=true' in options
            bypass = app.name != 'remodelled'
            self.assertEqual(bool(list(app.rglob('DirectProject.java'))), bypass)
            self.assertEqual('--offline' in options, bypass)
            log = f'--- saas-kernel-taxi:{VERSION}:generate (a)\n--- saas-kernel-taxi:{VERSION}:conformance (b)\n'
            target = app / 'target'
            reports = target / 'surefire-reports'
            reports.mkdir(parents=True)
            tests = {'TypedWorkflowTests': ['completesProjectsAndRecordsOrderedEventReceipts',
                                            'approvesProjectAndStartsDeliveryWithSharedHistory']}
            if enabled:
                tests['StorageLifecycleTests'] = ['storage']
                report = target / 'kernel-conformance/result.properties'
                report.parent.mkdir()
                body = 'semantic-index=a\nsemantic-pack.checksum=b\nauthorisation.checksum=c\n'
                roles = 'PROJECTOR:io.github.gmcnicol.ledgerling.'
                for i, table in enumerate(('project', 'shared_history')):
                    body += (f'operation.{i}.effect=write\noperation.{i}.target={table}\n'
                             f'operation.{i}.roles={roles}ProjectApprovedEventV1,{roles}DeliveryStartedEventV1\n')
                if bypass:
                    diagnostic = 'SK002: DirectProject.create:12 calls JdbcTemplate.update writes project use Kernel execution'
                    log += diagnostic
                    report.write_text(body + f'status=fail\ndiagnostic={diagnostic}\n')
                else:
                    log += 'Kernel conformance: checked'
                    report.write_text(body + 'status=pass\norigin=pinned\nverified-cases=3\n' +
                                      'boot.start-class=io.github.gmcnicol.ledgerling.LedgerlingApplication\n' +
                                      (repo.parent / 'identities.properties').read_text())
            for suite, cases in tests.items():
                (reports / f'TEST-{suite}.xml').write_text(
                    f'<testsuite name="io.github.gmcnicol.ledgerling.{suite}" errors="0" failures="0" skipped="0" tests="{len(cases)}">'
                    + ''.join(f'<testcase name="{name}"/>' for name in cases) + '</testsuite>')
            with ZipFile(target / f'ledgerling-{VERSION}.jar', 'w') as boot:
                boot.writestr(f'BOOT-INF/lib/saas-kernel-{VERSION}.jar', f'saas-kernel-{VERSION}.jar')
                if leak:
                    boot.writestr(f'BOOT-INF/lib/saas-kernel-acceptance-contract-{VERSION}.jar', b'test only')
            return subprocess.CompletedProcess([], int(enabled and bypass), log)

        for leak in (False, True):
            with tempfile.TemporaryDirectory() as temporary, patch.object(consumer, 'maven', side_effect=build) as run:
                repo = Path(temporary) / 'repository'
                receipt = self.resolved(repo)
                if leak:
                    with self.assertRaisesRegex(ValueError, 'Test/build dependencies'):
                        consumer.prove_contract(repo, receipt)
                else:
                    consumer.prove_contract(repo, receipt)
                    self.assertEqual([call.args[0].name for call in run.call_args_list],
                                     ['remodelled', 'bypass', 'omitted', 'disabled'])
                    self.assertNotIn('-Dkernel.conformance=false', run.call_args_list[2].args)
                    self.assertIn('-Dkernel.conformance=false', run.call_args_list[3].args)

    def test_missing_version_token_fails_instead_of_using_a_snapshot(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary) / 'source'
            fixture = root / 'taxi-generator/src/it/adoption'
            fixture.mkdir(parents=True)
            (fixture / 'pom.xml').write_text('<project/>')
            with patch.object(consumer, 'ROOT', root):
                with self.assertRaisesRegex(ValueError, 'one explicit Kernel version token'):
                    consumer.prepare_consumer(Path(temporary) / 'consumer', '0.2.0')


if __name__ == '__main__':
    unittest.main()
