#!/usr/bin/env python3
"""Prove the published coordinates with an empty Maven repository, not staged JARs."""
import importlib.util
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET
from zipfile import BadZipFile

from conformance_cases import review_environment
from release import (CONTRACT, GROUP, LEGACY_ARTIFACTS, ROOT, ReleaseError, artifacts, digest,
                     external_directory, read_file, require, verify)

SETTINGS = """<settings xmlns="http://maven.apache.org/SETTINGS/1.2.0">
  <servers><server><id>github</id><username>${env.GITHUB_ACTOR}</username>
    <password>${env.GITHUB_TOKEN}</password></server></servers>
  <profiles><profile><id>registry-proof</id>
    <repositories><repository><id>github</id>
      <url>https://maven.pkg.github.com/gmcnicol/saas-kernel</url>
      <snapshots><enabled>false</enabled></snapshots>
    </repository></repositories>
    <pluginRepositories><pluginRepository><id>github</id>
      <url>https://maven.pkg.github.com/gmcnicol/saas-kernel</url>
      <snapshots><enabled>false</enabled></snapshots>
    </pluginRepository></pluginRepositories>
  </profile></profiles><activeProfiles><activeProfile>registry-proof</activeProfile></activeProfiles>
</settings>
"""


def prepare_consumer(destination: Path, version: str) -> tuple[Path, Path]:
    destination.mkdir(mode=0o700)
    consumer = destination / 'application'
    shutil.copytree(ROOT / 'taxi-generator/src/it/adoption', consumer,
                    ignore=shutil.ignore_patterns('target', '.git'))
    pom = consumer / 'pom.xml'
    text = pom.read_text()
    if text.count('@project.version@') != 1:
        raise ValueError('Adoption fixture must have one explicit Kernel version token')
    pom.write_text(text.replace('@project.version@', version))
    shutil.copytree(ROOT / '.mvn/wrapper', consumer / '.mvn/wrapper')
    settings = destination / 'settings.xml'
    settings.write_text(SETTINGS)
    settings.chmod(0o600)
    repository = destination / 'local-repository'
    if repository.exists():
        raise ValueError('Registry consumer requires a new empty local repository')
    return consumer, repository


def check_resolved(repository, receipt, coordinates):
    version = receipt['version']
    for artifact in coordinates:
        for suffix in ('.jar', '.pom'):
            name = f'{artifact}-{version}{suffix}'
            path = repository / GROUP.replace('.', '/') / artifact / version / name
            require(digest(read_file(path)) == receipt['files'][name], f'Registry consumer used the wrong {name} bytes')


def maven(application, repository, *options, **kwargs):
    env = review_environment(dict(os.environ), 'remodelled', '-Dkernel.conformance=true' in options)
    return subprocess.run([str(ROOT / 'mvnw'), '--batch-mode', '--no-transfer-progress',
                           '--settings', str(repository.parent / 'settings.xml'), '-f', str(application / 'pom.xml'),
                           f'-Dmaven.repo.local={repository}', '-Dstyle.color=never', *options, 'clean', 'verify'],
                          cwd=application, env=dict(env, MAVEN_BASEDIR=str(application),
                                                    MAVEN_SKIP_RC='true', MAVEN_ARGS=''), **kwargs)


def prove_contract(repository, receipt):
    # Reuse the standalone fixture and assertions, not its local seed/stage paths.
    spec = importlib.util.spec_from_file_location('conformance', ROOT / 'scripts/test-conformance.py')
    fixture = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(fixture)
    version = receipt['version']
    identities = {a: receipt['files'][f'{a}-{version}.jar'] for a in artifacts(version)}
    pins = repository.parent / 'identities.properties'
    pins.write_text(''.join(f'{a}={value}\n' for a, value in identities.items()))
    source = repository.parent / 'ledgerling'
    fixture.consumer(source, ET.parse(ROOT / 'pom.xml').getroot(), version)
    fixture.remodel(source)
    baseline = None
    for name, flag, write, rule in (('remodelled', 'true', None, None), ('bypass', 'true', 'project', 'SK002'),
                                    ('omitted', None, 'project', None), ('disabled', 'false', 'project', None)):
        app = repository.parent / name
        shutil.copytree(source, app)
        fixture.mutate(app, name, write)
        options = [f'-Dkernel.conformance.identities={pins}']
        if flag is not None:
            options.append(f'-Dkernel.conformance={flag}')
        if baseline is not None:
            options.append('--offline')
        print(f'Published conformance consumer: {name}', flush=True)
        result = maven(app, repository, *options, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                       text=True, errors='replace')
        check_resolved(repository, receipt, identities)
        target = app / 'target'
        fixture.check_result(target, app, result.stdout, result.returncode, flag, rule, write, identities)
        goals = re.findall(r'--- saas-kernel-taxi(?:-generator)?:' + re.escape(version) + r':(generate|conformance) ',
                           result.stdout)
        require(goals == ['generate', 'conformance'], 'Expected both published plugin goals exactly once')
        fixture.check_boot(target, version, identities)
        suites = fixture.check_tests(target, flag == 'true')
        storage = GROUP + '.ledgerling.StorageLifecycleTests'
        if baseline is None:
            require(storage in suites and suites[fixture.WORKFLOW].count(fixture.PROJECT_TEST) == 1,
                    'Missing enabled storage or Project workflow tests')
            baseline = suites
        expected = baseline if flag == 'true' else {k: v for k, v in baseline.items() if k != storage}
        require(suites == expected, 'Passing consumer tests differ from baseline')


def main():
    os.umask(0o077)
    if len(sys.argv) != 3:
        raise SystemExit('Usage: verify-published-consumer.py RELEASE_DIRECTORY NEW_CONSUMER_DIRECTORY')
    stage = external_directory(ROOT, sys.argv[1])
    destination = external_directory(ROOT, sys.argv[2], new=True)
    require(not destination.is_relative_to(stage), 'Consumer must be outside the staged payload')
    if not os.environ.get('GITHUB_ACTOR') or not os.environ.get('GITHUB_TOKEN'):
        raise SystemExit('Registry credentials are required in GITHUB_ACTOR and GITHUB_TOKEN')
    receipt = verify(ROOT, stage)
    consumer, repository = prepare_consumer(destination, receipt['version'])
    maven(consumer, repository, '-Dkernel.authorisation.read-evaluator=prepared',
          '-DargLine=--enable-native-access=ALL-UNNAMED', check=True)
    check_resolved(repository, receipt, LEGACY_ARTIFACTS)
    if CONTRACT in artifacts(receipt['version']):
        require(not (repository / GROUP.replace('.', '/') / CONTRACT).exists(),
                'Ordinary adoption resolved the test library')
        prove_contract(repository, receipt)
    print('Fresh registry consumers verified: generated bindings, packaged application, prepared native startup, '
          'and exact published JAR and POM hashes.')


if __name__ == '__main__':
    try:
        main()
    except (ReleaseError, ValueError) as error:
        sys.exit(f'Published consumer failed: {error}')
    except (OSError, KeyError, ET.ParseError, BadZipFile, subprocess.CalledProcessError):
        sys.exit('Published consumer failed: invalid input or Maven failure')
