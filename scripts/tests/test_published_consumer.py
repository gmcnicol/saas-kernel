import importlib.util
import json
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
            with patch.object(consumer.os, 'environ', {'GITHUB_TOKEN': 'not-a-real-token'}):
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

    def test_central_consumer_settings_have_no_server_credentials_or_extra_repositories(self):
        with tempfile.TemporaryDirectory() as temporary:
            destination = Path(temporary) / 'proof'
            application, repository = consumer.prepare_consumer(destination, VERSION, 'central')
            for filename in ('settings.xml', 'global-settings.xml'):
                settings = (destination / filename).read_text()
                self.assertEqual(len(ET.fromstring(settings)), 0)
                self.assertNotIn('github', settings)
            self.assertIn(f'<kernel.version>{VERSION}</kernel.version>', (application / 'pom.xml').read_text())
            self.assertFalse(repository.exists())

    def resolved(self, repo, registry='github', coordinates=None):
        receipt = {'version': VERSION, 'sha': 'a' * 40, 'tree': 'b' * 40, 'files': {}}
        for artifact in coordinates or consumer.artifacts(VERSION):
            path = repo / 'io/github/gmcnicol' / artifact / VERSION
            path.mkdir(parents=True)
            origins = '# Maven Resolver tracking\n'
            for suffix in ('.jar', '.pom'):
                name = f'{artifact}-{VERSION}{suffix}'
                receipt['files'][name] = consumer.digest(name.encode())
                (path / name).write_text(name)
                origins += f'{name}>{registry}=\n'
            (path / '_remote.repositories').write_text(origins)
        return receipt

    def test_matching_bytes_from_another_registry_or_local_install_do_not_count(self):
        for registry in ('github', 'central'):
            with tempfile.TemporaryDirectory() as temporary:
                repo = Path(temporary)
                receipt = self.resolved(repo, registry)
                for binary in repo.rglob('*.jar'):
                    path = binary.parent / '_remote.repositories'
                    markers = path.read_text()
                    for original in (binary, binary.with_suffix('.pom')):
                        key = original.name + '>'
                        marker = key + registry + '='
                        fallback = key + ('central=' if registry == 'github' else 'github=')
                        for wrong in ('', key + '=', key + 'other=', marker + '\n' + fallback, fallback):
                            path.write_text(markers.replace(marker, wrong))
                            with self.assertRaisesRegex(consumer.ReleaseError, 'origin'):
                                consumer.check_resolved(repo, receipt, consumer.artifacts(VERSION), registry)
                        path.write_text(markers)

    def test_consumer_cannot_override_the_registry_or_plugin_repository(self):
        with tempfile.TemporaryDirectory() as temporary, patch.object(consumer.subprocess, 'run') as run:
            app, repo = consumer.prepare_consumer(Path(temporary) / 'proof', VERSION, 'central')
            pom = app / 'pom.xml'
            original = pom.read_text()
            for tag in ('repositories', 'pluginRepositories'):
                pom.write_text(original.replace('</project>', f'<{tag}/></project>'))
                with self.assertRaisesRegex(consumer.ReleaseError, 'repository override'):
                    consumer.maven(app, repo, registry='central')
            run.assert_not_called()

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
            with patch.object(consumer.os, 'environ', {'PATH': '/bin'}), \
                    patch.object(consumer.subprocess, 'run', return_value=subprocess.CompletedProcess([], 0, '')) as run:
                # No downloaded binaries: a successful Maven exit alone is not a pass.
                with self.assertRaisesRegex(consumer.ReleaseError, 'regular file'):
                    consumer.prove_contract(repo, receipt, 'central')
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

    def contract(self, app, repo, options, leak):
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
        ordinary = consumer.CASES['project-omitted'][2]
        tests['OtherTests'] = [f'test{i}' for i in range(ordinary - 2)]
        if enabled:
            tests['StorageLifecycleTests'] = [f'storage{i}' for i in range(consumer.CASES['project'][2] - ordinary)]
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

    def test_published_proof_checks_enabled_failure_disabled_success_and_boot_isolation(self):
        def build(options, *, cwd, env, **kwargs):
            app = cwd
            repo = Path(next(arg.split('=', 1)[1] for arg in options if arg.startswith('-Dmaven.repo.local=')))
            self.assertEqual(repo.parent, destination)
            self.assertEqual(env['MAVEN_BASEDIR'], str(app))
            self.assertEqual(env['HOME'], str(destination / 'home'))
            self.assertEqual(env['MAVEN_USER_HOME'], str(destination / 'home/.m2'))
            self.assertEqual(env['TMPDIR'], str(app / 'tmp'))
            self.assertIn('-Duser.home=' + env['HOME'], env['JDK_JAVA_OPTIONS'])
            self.assertEqual(env['MAVEN_SKIP_RC'], 'true')
            self.assertNotIn('ambient', str(env))
            self.assertEqual('GITHUB_TOKEN' in env, registry == 'github')
            self.assertEqual('GITHUB_ACTOR' in env, registry == 'github')
            self.assertEqual('KERNEL_CONFORMANCE_FIXTURE_SHA256' in env, '-Dkernel.conformance=true' in options)
            self.assertIn('--ignore-transitive-repositories', options)
            for flag, file in (('--settings', 'settings.xml'), ('--global-settings', 'global-settings.xml')):
                self.assertEqual(options[options.index(flag) + 1], str(destination / file))
            self.assertEqual(options[-2:], ['clean', 'verify'])
            if app.name == 'application':
                self.assertFalse(repo.exists())
                self.assertEqual(repo.name, 'local-repository')
                self.assertNotIn('--offline', options)
                self.assertIn('-Dkernel.authorisation.read-evaluator=prepared', options)
                self.assertIn('-DargLine=--enable-native-access=ALL-UNNAMED', options)
                self.resolved(repo, registry, consumer.LEGACY_ARTIFACTS)
                return self.adoption(app)
            self.assertEqual(repo.name, 'contract-repository')
            if app.name == 'remodelled':
                self.assertFalse(repo.exists())
                self.resolved(repo, registry)
            return self.contract(app, repo, options, leak)

        ambient = dict.fromkeys(('GH_TOKEN', 'CENTRAL_TOKEN_PASSWORD', 'MAVEN_ARGS', 'MAVEN_OPTS', 'JAVA_TOOL_OPTIONS',
                                 'JDK_JAVA_OPTIONS', 'MAVEN_USER_HOME', 'LD_LIBRARY_PATH', 'KERNEL_CONFORMANCE_REVIEW'),
                                'ambient')
        ambient.update(PATH='/bin', GITHUB_ACTOR='example', GITHUB_TOKEN='test-token')
        for registry, leak in (('github', False), ('central', False), ('central', True)):
            with self.subTest(registry=registry, leak=leak), tempfile.TemporaryDirectory() as temporary:
                stage = Path(temporary) / 'stage'
                destination = Path(temporary) / 'proof'
                receipt = self.resolved(stage)
                args = [str(stage), str(destination)] + (['--registry', 'central'] if registry == 'central' else [])
                proof = destination / 'proof.json'
                with patch.object(consumer.os, 'environ', ambient), patch.object(consumer, 'verify', return_value=receipt), \
                        patch.object(consumer.subprocess, 'run', side_effect=build) as run:
                    if leak:
                        with self.assertRaisesRegex(ValueError, 'Test/build dependencies'):
                            consumer.main(args)
                        self.assertFalse(proof.exists())
                        continue
                    consumer.main(args)
                self.assertEqual([call.kwargs['cwd'].name for call in run.call_args_list],
                                 ['application', 'remodelled', 'bypass', 'omitted', 'disabled'])
                self.assertNotIn('-Dkernel.conformance=false', run.call_args_list[3].args[0])
                self.assertIn('-Dkernel.conformance=false', run.call_args_list[4].args[0])
                result = json.loads(proof.read_text())
                cases = result.pop('cases')
                self.assertEqual(result, dict(registry=registry, version=VERSION, source=receipt['sha'],
                                              tree=receipt['tree'], files=receipt['files']))
                self.assertEqual({k: v['tests'] for k, v in cases.items()},
                                 dict(adoption=5, remodelled=136, bypass=136, omitted=129, disabled=129))
                self.assertEqual(cases['bypass']['rule'], 'SK002')
                self.assertEqual([k for k, v in cases.items() if v['exit'] != 0], ['bypass'])
                self.assertEqual(cases['bypass']['tests_sha256'], cases['remodelled']['tests_sha256'])
                self.assertEqual(cases['omitted'], cases['disabled'])
                for value in (temporary, 'test-token', 'ambient', 'DirectProject'):
                    self.assertNotIn(value, proof.read_text())

    def adoption(self, app):
        reports = app / 'target/failsafe-reports'
        reports.mkdir(parents=True)
        with ZipFile(app / 'target/adoption-1.0.0.jar', 'w') as jar:
            jar.writestr('META-INF/saas-kernel/semantic-index.properties',
                         f'generator-version={VERSION}\nkernel-version={VERSION}\n')
        names = ['packagedConsumerStartsWithOnlyStagedKernelArtifacts', 'a', 'b', 'c', 'd']
        (reports / 'TEST-example.AdoptionIT.xml').write_text(
            '<testsuite errors="0" failures="0" skipped="0" tests="5">'
            + ''.join(f'<testcase classname="example.AdoptionIT" name="{name}"/>' for name in names) + '</testsuite>')
        return subprocess.CompletedProcess([], 0, f'--- saas-kernel-taxi:{VERSION}:generate (a)\n')

    def test_anonymous_adoption_requires_startup_report_and_no_contract(self):
        with tempfile.TemporaryDirectory() as temporary, patch.object(consumer.os, 'environ', {'PATH': '/bin'}):
            stage = Path(temporary) / 'stage'
            receipt = self.resolved(stage)
            for fault in ('contract', 'startup'):
                destination = Path(temporary) / fault

                def build(*args, cwd, **kwargs):
                    self.resolved(destination / 'local-repository', 'central',
                                  None if fault == 'contract' else consumer.LEGACY_ARTIFACTS)
                    result = self.adoption(cwd)
                    if fault == 'startup':
                        path = cwd / 'target/failsafe-reports/TEST-example.AdoptionIT.xml'
                        path.write_text(path.read_text().replace('packagedConsumer', 'other'))
                    return result

                with patch.object(consumer, 'verify', return_value=receipt), \
                        patch.object(consumer.subprocess, 'run', side_effect=build), \
                        self.assertRaisesRegex(consumer.ReleaseError, 'test library' if fault == 'contract' else 'startup'):
                    consumer.main([str(stage), str(destination), '--registry', 'central'])
                self.assertFalse((destination / 'proof.json').exists())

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
