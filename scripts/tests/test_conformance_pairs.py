from pathlib import Path
import runpy
from tempfile import TemporaryDirectory
import unittest


class ProjectPairs(unittest.TestCase):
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
