"""Operator-contract rehearsal only. Uses a throwaway synthetic authority and no admission destination."""
import argparse
from pathlib import Path
import runpy
import tempfile
import xml.etree.ElementTree as ET

from test_admission import MODULE, ROOT, launcher, synthetic_control
from conformance_fixtures import workflows
from release import ReleaseError


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ('maven', 'repository', 'identities'):
        parser.add_argument('--' + name, type=Path, required=True)
    args = parser.parse_args()
    harness = runpy.run_path(str(ROOT / 'scripts/test-conformance.py'))
    with tempfile.TemporaryDirectory() as tmp:
        base = Path(tmp)
        control, check = synthetic_control(base, args.identities.read_bytes(), 'workflows/1.2')
        app = base / 'candidate'
        harness['consumer'](app, ET.parse(ROOT / 'pom.xml').getroot(), '0.4.0')
        workflows(app, True)
        result = launcher.admit(app, MODULE, control, args.maven, args.repository, check)
        print('Synthetic Application check passed; not an admission receipt. Report SHA-256:', result['report'])
        (base / 'active').unlink()
        try:
            launcher.current(check, MODULE, result['selection'])
        except ReleaseError:
            print('Unavailable currency refused')
        else:
            raise AssertionError('Missing authority must not admit')


if __name__ == '__main__':
    main()
