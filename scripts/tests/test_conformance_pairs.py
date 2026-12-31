from pathlib import Path
import runpy
from tempfile import TemporaryDirectory
import unittest


class ProjectPairs(unittest.TestCase):
    def test_invoker_supplies_missing_third_party_jars_but_never_kernel_or_conflicting_bytes(self):
        harness = runpy.run_path(str(Path(__file__).parents[1] / 'test-conformance.py'))
        with TemporaryDirectory() as directory:
            root = Path(directory)
            main, invoker, isolated = root / 'main', root / 'invoker', root / 'isolated'
            kotlin = Path('org/jetbrains/kotlin/kotlin-reflect/2.3.21/kotlin-reflect-2.3.21.jar')
            for source in (main, invoker):
                cached = source / 'io/github/gmcnicol/saas-kernel/0.4.0/saas-kernel-0.4.0.jar'
                cached.parent.mkdir(parents=True)
                cached.write_bytes(b'not staged')
            (invoker / kotlin).parent.mkdir(parents=True)
            (invoker / kotlin).write_bytes(b'invoker')
            harness['seed'](main, isolated, invoker)
            self.assertEqual((isolated / kotlin).read_bytes(), b'invoker')
            self.assertFalse((isolated / harness['GROUP_PATH']).exists())
            (isolated / kotlin).write_bytes(b'changed')
            self.assertEqual((invoker / kotlin).read_bytes(), b'invoker')
            (main / kotlin).parent.mkdir(parents=True)
            (main / kotlin).write_bytes(b'conflict')
            with self.assertRaisesRegex(ValueError, 'Conflicting'):
                harness['seed'](main, root / 'other', invoker)

    def test_each_bypass_must_preserve_its_own_projector_bytes(self):
        check = runpy.run_path(str(Path(__file__).parents[1] / 'test-conformance.py'))['check_project']
        roles = ','.join('PROJECTOR:io.github.gmcnicol.ledgerling.' + event
                         for event in ('DeliveryStartedEventV1', 'ProjectApprovedEventV1'))
        report = 'semantic-index=same\nauthorisation.checksum=same\n' + ''.join(
            f'operation.{i}.effect=write\noperation.{i}.target={table}\noperation.{i}.roles={roles}\n'
            for i, table in enumerate(('project', 'shared_history')))
        with TemporaryDirectory() as directory:
            root = Path(directory)
            for name, pack in [('remodelled', 'local'), ('dependency-positive', 'external')]:
                (root / name).mkdir()
                result = report + 'semantic-pack.checksum=' + pack
                check(result, root / name)
                (root / name / 'result.properties').write_text(result)
            for name, pack in [('project', 'local'), ('dependency-history', 'external')]:
                check(report + 'semantic-pack.checksum=' + pack, root / name)
                with self.assertRaisesRegex(ValueError, 'semantic-pack.checksum'):
                    check(report + 'semantic-pack.checksum=changed', root / name)
