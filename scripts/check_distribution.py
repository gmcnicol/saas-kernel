"""Check the staged distribution against this checkout, without rebuilding or publishing."""

import argparse
from io import BytesIO
from pathlib import Path
import re
import stat
import xml.etree.ElementTree as ET
from zipfile import BadZipFile, ZipFile

from release import (ARTIFACTS, CONTRACT, GENERATOR, GROUP, MAX_FILE, MAX_METADATA, NATIVE, NS,
                     ROOT, RUNTIME, ReleaseError, check_jar, digest, field, filenames, flat_pom,
                     native_provenance, pom, read_file, require)

URL = 'https://github.com/gmcnicol/saas-kernel'
COMMON = ('LICENSE', 'LICENSE-APACHE', 'THIRD-PARTY-NOTICES.md')
# Offline verification must not depend on a producer cache being present or trustworthy.
NATIVE_TEXTS = {
    'NATIVE-NOTICES.txt': '826a04422cb701c301955e98365d5e277f229b392e96cb1f05980127f5ef36a0',
    'COPYRIGHT-library.html': '025c0dd1236493fcd5b6386b68453852e6528722bd5f8dce5949e94d225e7a60',
}
DOCS = {RUNTIME: ['kernel/application/Kernel'], GENERATOR: ['taxi/GenerateMojo', 'taxi/ConformanceMojo'],
        CONTRACT: ['kernel/contract/ContractListener']}


def check_pom(data, artifact, version):
    flat_pom(data, artifact, version)
    node = pom(data)
    module = pom((ROOT / ARTIFACTS[artifact] / 'pom.xml').read_bytes())
    expected = {
        'name': field(module, 'name'), 'description': field(module, 'description'), 'url': URL,
        'licenses/license/name': 'MIT License', 'licenses/license/url': 'https://opensource.org/license/mit',
        'licenses/license/distribution': 'repo', 'developers/developer/name': 'Gareth McNicol',
        'developers/developer/url': 'https://github.com/gmcnicol',
        'developers/developer/email': '1968845+gmcnicol@users.noreply.github.com',
        'scm/connection': f'scm:git:{URL}.git',
        'scm/developerConnection': 'scm:git:ssh://git@github.com/gmcnicol/saas-kernel.git',
        'scm/url': URL, 'scm/tag': 'v' + version,
    }
    for key, value in expected.items():
        matches = node.findall('m:' + key.replace('/', '/m:'), NS)
        require(value and len(matches) == 1 and field(node, key) == value, f'{artifact}: invalid {key}')
    require(node.find('m:profiles', NS) is None, f'{artifact}: consumer profiles')
    if artifact == GENERATOR:
        runtime = [d for d in node.findall('m:dependencies/m:dependency', NS) if field(d, 'groupId') == GROUP]
        require(len(runtime) == 1 and field(runtime[0], 'scope') == 'compile' and
                all(field(runtime[0], 'exclusions/exclusion/' + key) == '*' for key in ('groupId', 'artifactId')),
                'Plugin must exclude runtime transitive dependencies')


def check_docs(jar, names, artifact, sources):
    packages = {name.rsplit('/', 1)[0] for name in sources}
    pages = {'io/github/gmcnicol/' + page + '.html' for page in DOCS[artifact]}
    legal = {'legal/' + n for n in ('LICENSE', 'ASSEMBLY_EXCEPTION', 'ADDITIONAL_LICENSE_INFO',
                                    'jqueryUI.md', 'jquery.md', 'dejavufonts.md')}
    require(pages | legal | {'index.html', 'element-list'} <= names, f'{artifact}: missing Javadoc')
    require(set(jar.read('element-list').decode().splitlines()) == {p.replace('/', '.') for p in packages},
            f'{artifact}: wrong Javadoc packages')
    for name in names - legal:
        if name.startswith('io/'):
            package, page = name.replace('/class-use/', '/').rsplit('/', 1)
            require(package in packages and page.endswith('.html') and
                    (page.startswith('package-') or package + '/' + page.split('.')[0] + '.java' in sources),
                    f'Foreign Javadoc: {name}')
        else:
            require(re.fullmatch(r'[^/]+\.(html|js)|element-list|(?:resource|script)-files/[^/]+\.(css|js|svg)', name),
                    f'Unexpected Javadoc resource: {name}')


def check_archive(data, artifact, version, suffix, consumer):
    module = ROOT / ARTIFACTS[artifact]
    java = module / 'src/main/java'
    sources = {p.relative_to(java).as_posix(): p for p in java.rglob('*.java')}
    with ZipFile(BytesIO(data)) as jar:
        entries = jar.infolist()
        require(len(entries) == len(set(jar.namelist())), 'Duplicate archive member')
        require(sum(i.file_size for i in entries) <= MAX_FILE, 'Oversized archive')
        names = {i.filename for i in entries if not i.is_dir()}
        for i in entries:
            require(i.is_dir() or (i.file_size and stat.S_IFMT(i.external_attr >> 16) in {0, stat.S_IFREG}),
                    f'Empty or non-file entry: {i.filename}')
        require(jar.testzip() is None, 'Corrupt archive')
        notices = {name: digest((ROOT / name).read_bytes()) for name in COMMON}
        if artifact == RUNTIME:
            notices.update(NATIVE_TEXTS)
        for name, sha in notices.items():
            path = 'META-INF/' + name
            require(path in names and digest(jar.read(path)) == sha, f'Missing or changed {path}')
            names.remove(path)
        names.remove('META-INF/MANIFEST.MF')
        if suffix == '-javadoc.jar':
            return check_docs(jar, names, artifact, sources)

        maven = f'META-INF/maven/{GROUP}/{artifact}/'
        require(jar.read(maven + 'pom.xml') == consumer, 'Embedded POM differs from staged POM')
        expected = {maven + 'pom.xml', maven + 'pom.properties'}
        resources = module / 'src/main/resources'
        static = set()
        provenance = None
        if artifact == CONTRACT:
            static.add('META-INF/services/org.junit.platform.launcher.TestExecutionListener')
        if artifact == RUNTIME:
            static.update({'META-INF/saas-kernel/standard.taxi',
                           'META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports'})
            static.update(p.relative_to(resources).as_posix() for p in resources.glob('db/kernel/migration/*.sql'))
            provenance = native_provenance(ROOT, data)
            version_file = 'META-INF/saas-kernel/version.properties'
            declared = version if suffix == '.jar' else '@project.version@'
            require(jar.read(version_file).strip() == f'version={declared}'.encode(), 'Runtime version mismatch')
            expected.add(version_file)
            expected.update(NATIVE + n for n in ('build.properties', 'Cargo.lock', 'linux-x86_64/libkernel_cedar.so',
                                                 'linux-x86_64/libkernel_cedar.so.sha256'))
            for name in ('Cargo.lock', 'Cargo.toml', 'build.sh', 'src/lib.rs', 'patches/prepared-condition.patch'):
                path = NATIVE + 'source/' + name
                require(jar.read(path) == (module / 'native' / name).read_bytes(), f'Changed native source: {name}')
                expected.add(path)
        for name in static:
            require(jar.read(name) == (resources / name).read_bytes(), f'Changed resource: {name}')
        expected.update(static)
        if suffix == '.jar':
            check_jar(data, artifact, version)
            if artifact == GENERATOR:
                descriptor = ET.fromstring(jar.read('META-INF/maven/plugin.xml'))
                require(descriptor.findtext('requiredJavaVersion') == '21', 'Plugin descriptor must target Java 21')
                expected.update({'META-INF/maven/plugin.xml', maven + 'plugin-help.xml'})
            expected.update(n.removesuffix('.java') + '.class' for n in sources)
            names = {re.sub(r'\$[^/]+\.class$', '.class', n) for n in names}
        else:
            for name, path in sources.items():
                require(jar.read(name) == path.read_bytes(), f'Changed source: {name}')
            expected.update(sources)
        require(names == expected, f'{artifact}{suffix}: unexpected or missing entries: {sorted(names ^ expected)[:3]}')
        return provenance


def check(stage):
    version = field(pom((ROOT / 'pom.xml').read_bytes()), 'version')
    originals = {p.name for p in stage.iterdir() if p.suffix in {'.jar', '.pom'}}
    require(originals == set(filenames(version)), 'Unexpected or missing staged JAR/POM')
    for artifact in ARTIFACTS:
        base = f'{artifact}-{version}'
        consumer = read_file(stage / (base + '.pom'), MAX_METADATA)
        check_pom(consumer, artifact, version)
        def inspect(suffix):
            return check_archive(read_file(stage / (base + suffix)), artifact, version, suffix, consumer)

        require(inspect('.jar') == inspect('-sources.jar'), 'Native library differs between runtime and sources')
        inspect('-javadoc.jar')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('stage', type=Path)
    try:
        check(parser.parse_args().stage)
    except (ReleaseError, OSError, KeyError, BadZipFile, ET.ParseError, ValueError) as error:
        parser.exit(1, f'distribution: {error}\n')
    print('Verified three consumer POMs and nine archives, including licences and native notices.')
