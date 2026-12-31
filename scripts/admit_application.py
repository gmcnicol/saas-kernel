#!/usr/bin/env python3
"""Protected operator entry point, installed independently of the Application under test."""
import argparse
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import uuid

from qualification import check_operations
from release import (CONTRACT, GENERATOR, MAX_METADATA, ROOT, RUNTIME, ReleaseError, digest,
                     external_directory, no_symlinks, properties, read_file, require)


def current(check, module, selection):
    # Only the protected custodian can establish currency. Never pass it the answer from the build.
    nonce = str(uuid.uuid4())
    result = subprocess.run([check, module, nonce], cwd=check.parent, capture_output=True, timeout=60)
    require(result.returncode == 0 and result.stdout == f'{nonce} {selection}\n'.encode('ascii'),
            'Approval withdrawn, changed or currency unavailable; defer admission')


def inputs(control, module):
    selection = read_file(control / 'selection.properties', MAX_METADATA)
    selected = properties(selection)
    pair = control / 'review'
    approval = read_file(pair / 'approval.properties', MAX_METADATA)
    profile = read_file(pair / 'profile.properties', MAX_METADATA)
    identities = read_file(control / 'producers.properties', MAX_METADATA)
    producers = properties(identities)
    require(set(producers) == {RUNTIME, GENERATOR, CONTRACT}
            and all(re.fullmatch('[0-9a-f]{64}', value) for value in producers.values()), 'Invalid producer identities')
    a, p = properties(approval), properties(profile)
    require(selected == {'module': module, 'approval': digest(approval), 'producers': digest(identities),
                         'authority': a['authority'], 'provenance': a['provenance']}, 'Wrong protected selection')
    require(a['purpose'] == 'application' and a['application'] == module.split(':jar:')[0]
            and a['sha256'] == digest(profile) and a['schema'] in ('1', '2')
            and all(a[k] == p[k] for k in ('schema', 'application', 'profile', 'version', 'rules')),
            'Inapplicable Application review')
    require(datetime.fromisoformat(a['from']) <= datetime.now(timezone.utc) < datetime.fromisoformat(a['until']),
            'Approval outside validity window')
    return digest(selection), selected, producers, a, p


def admit(app, module, control, maven, repository, check):
    require(re.fullmatch(r'[\w.-]+:[\w.-]+:jar:[\w.-]+', module, re.ASCII), 'Expected one versioned JAR module')
    app = external_directory(ROOT, app)
    control = external_directory(app, control)
    for path in (maven, repository, check):
        no_symlinks(path)
        require(path.is_absolute() and not path.resolve().is_relative_to(app), 'Use external operator inputs')
    target = app / 'target'
    require(not target.exists() and not target.is_symlink(), 'Use a fresh workspace without target')
    selection, selected, producers, approval, profile = inputs(control, module)
    current(check, module, selection)
    run = str(uuid.uuid4())
    # Do not forward operator credentials, Maven overrides or fixture pins to the build.
    env = {k: os.environ[k] for k in ('HOME', 'JAVA_HOME', 'PATH', 'LANG', 'TMPDIR') if k in os.environ}
    env.update(KERNEL_CONFORMANCE_REVIEW=str(control / 'review'), KERNEL_CONFORMANCE_ADMISSION_RUN=run,
               KERNEL_CONFORMANCE_APPROVAL_SHA256=selected['approval'], MAVEN_SKIP_RC='true')
    result = subprocess.run([maven, '-o', '-B', '-ntp', f'-Dmaven.repo.local={repository}',
                             '-Dkernel.conformance=true', f'-Dkernel.conformance.identities={control / "producers.properties"}',
                             'clean', 'verify'], env=env, cwd=app, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    require(result.returncode == 0, 'Application verification failed')
    data = read_file(target / 'kernel-conformance/result.properties', MAX_METADATA)
    report = properties(data.replace(rb'\:', b':').replace(rb'\=', b'='))
    _, artifact, _, version = module.split(':')
    jar = digest(read_file(target / f'{artifact}-{version}.jar'))
    expected = {'module': module, 'run': run, 'format-version': '1', 'status': 'pass', 'origin': 'pinned',
                'rules': approval['rules'], 'application': jar, 'semantic-index': profile['index'],
                'authorisation.checksum': profile['policy'], 'profile.approval': selected['approval'],
                'profile.id': approval['profile'], 'profile.claim': 'application', **producers}
    for key in ('application', 'schema', 'purpose', 'authority', 'provenance', 'version', 'from', 'until', 'sha256'):
        expected['profile.' + key] = approval[key]
    require(expected.items() <= report.items() and re.fullmatch('[0-9a-f]{64}', report['test-classpath']),
            'Mismatched Application evidence')
    check_operations(module, report, profile)
    current(check, module, selection)
    require(inputs(control, module)[0] == selection, 'Review changed during verification')
    return {'module': module, 'run': run, 'selection': selection, 'approval': selected['approval'],
            'provenance': selected['provenance'], 'application': jar, 'report': digest(data)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ('app', 'control', 'maven', 'repository', 'check'):
        parser.add_argument('--' + name, type=Path, required=True)
    parser.add_argument('--module', required=True)
    try:
        print(json.dumps(admit(**vars(parser.parse_args())), sort_keys=True))
    except (OSError, KeyError, ValueError, TypeError, ReleaseError, subprocess.SubprocessError):
        sys.exit('Application not admitted: verify current operator inputs and fresh qualification evidence')


if __name__ == '__main__':
    main()
