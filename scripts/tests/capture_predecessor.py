"""Generate proposed, unapproved historical data from the isolated V1 consumer, never from a live DB."""
import argparse
from pathlib import Path
import os
import runpy
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'scripts'))
from conformance_cases import review_environment
from conformance_fixtures import TEST, replace, workflows
from release import digest


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ('repository', 'identities', 'output'):
        parser.add_argument('--' + name, type=Path, required=True)
    args = parser.parse_args()
    harness = runpy.run_path(str(ROOT / 'scripts/test-conformance.py'))
    with tempfile.TemporaryDirectory() as tmp:
        app = Path(tmp) / 'previous'
        harness['consumer'](app, ET.parse(ROOT / 'pom.xml').getroot(), '0.4.7')
        workflows(app, False)
        anchor = '    public Scope scope() {'
        replace(app / TEST / 'StorageLifecycleTests.java', anchor,
                (ROOT / 'scripts/conformance/capture-history.java.inc').read_text() + anchor)
        env = review_environment(dict(os.environ, MAVEN_BASEDIR=str(app), MAVEN_SKIP_RC='true', MAVEN_ARGS=''),
                                 'greenfield', True)
        subprocess.run([ROOT / 'mvnw', '-o', '-B', '-ntp', f'-Dmaven.repo.local={args.repository.resolve()}',
                        '-Dkernel.conformance=true', f'-Dkernel.conformance.identities={args.identities.resolve()}',
                        '-Dtest=StorageLifecycleTests#captureHistory', 'test'], cwd=app, env=env, check=True)
        with args.output.open('xb') as output, (app / 'target/history-v1.tsv').open('rb') as source:
            shutil.copyfileobj(source, output)
        print('Proposed synthetic fixture:', digest(args.output.read_bytes()))


if __name__ == '__main__':
    main()
