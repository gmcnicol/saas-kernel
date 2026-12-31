#!/usr/bin/env python3
"""Prove the published coordinates with an empty Maven repository, not staged JARs."""
import argparse
import importlib.util
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET
from zipfile import BadZipFile, ZipFile

from conformance_cases import CASES, review_environment
from release import (CONTRACT, GROUP, LEGACY_ARTIFACTS, ROOT, ReleaseError, artifacts, digest,
                     external_directory, read_file, require, verify)

# Reuse the standalone fixture and assertions, never its local seed/stage paths.
spec = importlib.util.spec_from_file_location('conformance', ROOT / 'scripts/test-conformance.py')
fixture = importlib.util.module_from_spec(spec)
spec.loader.exec_module(fixture)

REGISTRIES = ('github', 'central')
EMPTY_SETTINGS = '<settings xmlns="http://maven.apache.org/SETTINGS/1.2.0"/>\n'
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


def prepare_consumer(destination: Path, version: str, registry='github') -> tuple[Path, Path]:
    require(registry in REGISTRIES, 'Unrecognised registry')
    destination.mkdir(mode=0o700)
    consumer = destination / 'application'
    source = ROOT / 'taxi-generator/src/it/adoption'
    text = (source / 'pom.xml').read_text()
    if text.count('@project.version@') != 1:
        raise ValueError('Adoption fixture must have one explicit Kernel version token')
    shutil.copytree(source / 'src', consumer / 'src')
    (consumer / 'pom.xml').write_text(text.replace('@project.version@', version))
    shutil.copytree(ROOT / '.mvn/wrapper', consumer / '.mvn/wrapper')
    settings = destination / 'settings.xml'
    settings.write_text(SETTINGS if registry == 'github' else EMPTY_SETTINGS)
    settings.chmod(0o600)
    (destination / 'global-settings.xml').write_text(EMPTY_SETTINGS)
    repository = destination / 'local-repository'
    if repository.exists():
        raise ValueError('Registry consumer requires a new empty local repository')
    return consumer, repository


def check_resolved(repository, receipt, coordinates, registry='github'):
    version = receipt['version']
    for artifact in coordinates:
        directory = repository / fixture.GROUP_PATH / artifact / version
        # Identical bytes on Central must not satisfy the GitHub Packages proof.
        tracking = read_file(directory / '_remote.repositories').decode('latin-1').splitlines()
        for suffix in ('.jar', '.pom'):
            name = f'{artifact}-{version}{suffix}'
            require(digest(read_file(directory / name)) == receipt['files'][name],
                    f'Registry consumer used the wrong {name} bytes')
            require([line for line in tracking if line.startswith(name + '>')] == [f'{name}>{registry}='],
                    f'Expected only {registry} as the Maven origin of {name}')


def maven(application, repository, *options, registry='github'):
    pom = application / 'pom.xml'
    require(not any(e.tag in (fixture.POM + 'repositories', fixture.POM + 'pluginRepositories')
                    for e in ET.parse(pom).iter()), 'Unexpected consumer repository override')
    home = repository.parent / 'home'
    tmp = application / 'tmp'
    home.mkdir(exist_ok=True)
    tmp.mkdir()
    # HOME alone does not change user.home in the wrapper or forked test JVMs.
    require('"' not in str(application), 'Unsupported quote in consumer path')
    env = dict(PATH=os.environ['PATH'], HOME=str(home), TMPDIR=str(tmp), LC_ALL='C.UTF-8',
               JDK_JAVA_OPTIONS=f'"-Duser.home={home}" "-Djava.io.tmpdir={tmp}"',
               MAVEN_USER_HOME=str(home / '.m2'), MAVEN_BASEDIR=str(application), MAVEN_SKIP_RC='true')
    if 'JAVA_HOME' in os.environ:
        env['JAVA_HOME'] = os.environ['JAVA_HOME']
    if registry == 'github':
        env.update(GITHUB_ACTOR=os.environ['GITHUB_ACTOR'], GITHUB_TOKEN=os.environ['GITHUB_TOKEN'])
    review_environment(env, 'remodelled', '-Dkernel.conformance=true' in options)
    return subprocess.run([str(ROOT / 'mvnw'), '--batch-mode', '--no-transfer-progress',
                           '--ignore-transitive-repositories', '--settings', str(repository.parent / 'settings.xml'),
                           '--global-settings', str(repository.parent / 'global-settings.xml'), '-f', str(pom),
                           f'-Dmaven.repo.local={repository}', '-Dstyle.color=never', *options, 'clean', 'verify'],
                          cwd=application, env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                          text=True, errors='replace')


def check_goals(log, version, expected):
    goals = re.findall(r'--- saas-kernel-taxi(?:-generator)?:' + re.escape(version) + r':(generate|conformance) ', log)
    require(goals == expected, f'Expected published plugin goals: {expected}')


def summary(case, code, names):
    status, rule, count = CASES[case]
    require(code == int(bool(rule)), f'{case}: unexpected Maven exit')
    require(len(names) == len(set(names)) == count, f'{case}: expected {count} distinct passing tests')
    inventory = ''.join(name + '\n' for name in sorted(names))
    return dict(status=status, rule=rule, exit=code, tests=count, tests_sha256=digest(inventory.encode()))


def prove_adoption(application, repository, receipt, registry):
    version = receipt['version']
    result = maven(application, repository, '-Dkernel.authorisation.read-evaluator=prepared',
                   '-DargLine=--enable-native-access=ALL-UNNAMED', registry=registry)
    check_resolved(repository, receipt, LEGACY_ARTIFACTS, registry)
    require(not (repository / fixture.GROUP_PATH / CONTRACT).exists(), 'Ordinary adoption resolved the test library')
    target = application / 'target'
    fixture.check_result(target, application, result.stdout, result.returncode, None, None, None, {})
    check_goals(result.stdout, version, ['generate'])
    with ZipFile(target / 'adoption-1.0.0.jar') as jar:
        index = jar.read('META-INF/saas-kernel/semantic-index.properties').decode().splitlines()
        require(all(f'{key}-version={version}' in index for key in ('generator', 'kernel')),
                'Wrong packaged semantic index version')
    names = fixture.standalone_tests(target)
    require('example.AdoptionIT.packagedConsumerStartsWithOnlyStagedKernelArtifacts' in names,
            'Missing packaged startup test')
    return summary('adoption', result.returncode, names)


def prove_contract(repository, receipt, registry='github'):
    version = receipt['version']
    identities = {a: receipt['files'][f'{a}-{version}.jar'] for a in artifacts(version)}
    pins = repository.parent / 'identities.properties'
    pins.write_text(''.join(f'{a}={value}\n' for a, value in identities.items()))
    source = repository.parent / 'ledgerling'
    fixture.consumer(source, ET.parse(ROOT / 'pom.xml').getroot(), version)
    fixture.remodel(source)
    baseline = None
    cases = {}
    for name, flag, case in (('remodelled', 'true', 'remodelled'), ('bypass', 'true', 'project'),
                             ('omitted', None, 'project-omitted'), ('disabled', 'false', 'project-false')):
        write = None if case == 'remodelled' else 'project'
        rule = CASES[case][1]
        app = repository.parent / name
        shutil.copytree(source, app)
        fixture.mutate(app, name, write)
        options = [f'-Dkernel.conformance.identities={pins}']
        if flag is not None:
            options.append(f'-Dkernel.conformance={flag}')
        if baseline is not None:
            options.append('--offline')
        print(f'Published conformance consumer: {name}', flush=True)
        result = maven(app, repository, *options, registry=registry)
        check_resolved(repository, receipt, identities, registry)
        target = app / 'target'
        fixture.check_result(target, app, result.stdout, result.returncode, flag, rule, write, identities)
        check_goals(result.stdout, version, ['generate', 'conformance'])
        fixture.check_boot(target, version, identities)
        suites = fixture.check_tests(target, flag == 'true')
        storage = GROUP + '.ledgerling.StorageLifecycleTests'
        if baseline is None:
            require(storage in suites and suites[fixture.WORKFLOW].count(fixture.PROJECT_TEST) == 1,
                    'Missing enabled storage or Project workflow tests')
            baseline = suites
        expected = baseline if flag == 'true' else {k: v for k, v in baseline.items() if k != storage}
        require(suites == expected, 'Passing consumer tests differ from baseline')
        names = [f'{suite}.{test}' for suite, tests in suites.items() for test in tests]
        cases[name] = summary(case, result.returncode, names)
    return cases


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('stage')
    parser.add_argument('destination')
    parser.add_argument('--registry', choices=REGISTRIES, default='github')
    args = parser.parse_args(argv)
    stage = external_directory(ROOT, args.stage)
    destination = external_directory(ROOT, args.destination, new=True)
    require(not destination.is_relative_to(stage), 'Consumer must be outside the staged payload')
    if args.registry == 'github' and (not os.environ.get('GITHUB_ACTOR') or not os.environ.get('GITHUB_TOKEN')):
        raise SystemExit('Registry credentials are required in GITHUB_ACTOR and GITHUB_TOKEN')
    receipt = verify(ROOT, stage)
    consumer, repository = prepare_consumer(destination, receipt['version'], args.registry)
    cases = {'adoption': prove_adoption(consumer, repository, receipt, args.registry)}
    if CONTRACT in artifacts(receipt['version']):
        repository = destination / 'contract-repository'
        require(not repository.exists(), 'Contract proof requires a fresh repository')
        cases.update(prove_contract(repository, receipt, args.registry))
    proof = dict(registry=args.registry, version=receipt['version'], source=receipt['sha'], tree=receipt['tree'],
                 files=receipt['files'], cases=cases)
    (destination / 'proof.json').write_text(json.dumps(proof, sort_keys=True, indent=2) + '\n')
    print('Fresh registry consumers verified: generated bindings, packaged application, prepared native startup, '
          'and exact published JAR and POM hashes.')


if __name__ == '__main__':
    os.umask(0o077)
    try:
        main()
    except (ReleaseError, ValueError) as error:
        sys.exit(f'Published consumer failed: {error}')
    except (OSError, KeyError, ET.ParseError, BadZipFile):
        sys.exit('Published consumer failed: invalid input or Maven failure')
