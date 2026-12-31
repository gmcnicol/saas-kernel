"""Offline distribution checks; no Maven output, repository, Docker or Cargo cache required."""

from io import BytesIO
from pathlib import Path
import sys
import tarfile
import tempfile
import tomllib
import unittest
from unittest.mock import patch
from zipfile import ZipFile

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import check_distribution as dist

sys.path.insert(0, str(dist.ROOT / 'kernel/native'))
import notices


def archive(entries):
    data = BytesIO()
    with ZipFile(data, 'w') as jar:
        for name, content in entries.items():
            jar.writestr(name, content)
    return data.getvalue()


class NativeNoticesTests(unittest.TestCase):
    def test_inventory_covers_every_locked_version(self):
        lock = (notices.HERE / 'Cargo.lock').read_bytes()
        inventory = (notices.HERE / 'NOTICE').read_text()
        self.assertIn(dist.digest(lock), inventory)
        rows = inventory.strip().split('\n\n')[-1].splitlines()
        self.assertEqual([row.split(' ', 2)[:2] for row in rows],
                         [[p['name'], p['version']] for p in tomllib.loads(lock.decode())['package']])
        self.assertEqual(sum(row.endswith(' lock-only') for row in rows), 68)

    def test_only_verified_crate_texts_including_nested_notices(self):
        with tempfile.TemporaryDirectory() as folder, patch.object(notices, 'CACHE', Path(folder)):
            archive = Path(folder) / 'cargo/registry/cache/index.crates.io-local/demo-1.crate'
            archive.parent.mkdir(parents=True)
            with tarfile.open(archive, 'w:gz') as crate:
                for name, data in [('Cargo.toml', b'[package]\nlicense="MIT"'), ('LICENSE', b'mit'),
                                   ('src/NOTICE.txt', b'notice'), ('src/lib.rs', b'code')]:
                    entry = tarfile.TarInfo('demo-1/' + name)
                    entry.size = len(data)
                    crate.addfile(entry, BytesIO(data))
            package = {'name': 'demo', 'version': '1', 'checksum': dist.digest(archive.read_bytes())}
            self.assertEqual(list(notices.crate_texts(package, 'MIT')),
                             [('demo-1/LICENSE', b'mit'), ('demo-1/src/NOTICE.txt', b'notice')])
            with self.assertRaisesRegex(ValueError, 'Licence changed'):
                list(notices.crate_texts(package, 'Apache-2.0'))
            archive.write_bytes(b'other')
            with self.assertRaisesRegex(ValueError, 'checksum mismatch'):
                list(notices.crate_texts(package, 'MIT'))


class DistributionTests(unittest.TestCase):
    def setUp(self):
        self.artifact = dist.GENERATOR
        self.version = dist.field(dist.pom((dist.ROOT / 'pom.xml').read_bytes()), 'version')
        self.module = dist.ROOT / 'taxi-generator'
        self.entries = {'META-INF/MANIFEST.MF': b'Manifest-Version: 1.0\n'}
        for name in dist.COMMON:
            self.entries['META-INF/' + name] = (dist.ROOT / name).read_bytes()

    def test_consumer_metadata_not_inherited_module_urls_or_profiles(self):
        project = dist.pom((self.module / 'pom.xml').read_bytes())
        root = dist.pom((dist.ROOT / 'pom.xml').read_bytes())
        project.remove(project.find('m:parent', dist.NS))
        for key in ('properties', 'build'):
            project.remove(project.find('m:' + key, dist.NS))
        dependencies = project.find('m:dependencies', dist.NS)
        for dependency in list(dependencies)[1:]:
            dependencies.remove(dependency)
        dist.ET.SubElement(dependencies[0], '{' + dist.NS['m'] + '}scope').text = 'compile'
        for key in ('groupId', 'version', 'licenses', 'developers'):
            project.append(root.find('m:' + key, dist.NS))
        data = dist.ET.tostring(project).replace(b'${project.version}', self.version.encode())
        dist.check_pom(data, self.artifact, self.version)
        dist.ET.SubElement(project, '{' + dist.NS['m'] + '}profiles')
        with self.assertRaisesRegex(dist.ReleaseError, 'consumer profiles'):
            dist.check_pom(dist.ET.tostring(project).replace(b'${project.version}', self.version.encode()),
                           self.artifact, self.version)
        for old, new in [(b'MIT License', b'Apache-2.0'), (b'/license/mit', b'/other'),
                         (b'.git', b'.git/child'), (b'Gareth McNicol', b''),
                         (dist.URL.encode(), b'https://example.com'), (b'description', b'other'),
                         (b'>*<', b'>other<')]:
            with self.subTest(field=old), self.assertRaises(dist.ReleaseError):
                dist.check_pom(data.replace(old, new), self.artifact, self.version)

    def test_plugin_descriptor_cannot_raise_java_floor_above_bytecode(self):
        java = self.module / 'src/main/java'
        for path in java.rglob('*.java'):
            self.entries[path.relative_to(java).with_suffix('.class').as_posix()] = bytes.fromhex('cafebabe00000041')
        maven = f'META-INF/maven/{dist.GROUP}/{self.artifact}/'
        gav = f'groupId={dist.GROUP}\nartifactId={self.artifact}\nversion={self.version}\n'
        self.entries.update({maven + 'pom.xml': b'consumer', maven + 'pom.properties': gav.encode(),
                             maven + 'plugin-help.xml': b'help'})

        def check(level):
            self.entries['META-INF/maven/plugin.xml'] = (
                f'<plugin><requiredJavaVersion>{level}</requiredJavaVersion><mojos>'
                '<mojo><goal>generate</goal></mojo><mojo><goal>conformance</goal></mojo></mojos></plugin>').encode()
            dist.check_archive(archive(self.entries), self.artifact, self.version, '.jar', b'consumer')

        check(21)
        with self.assertRaisesRegex(dist.ReleaseError, 'descriptor must target Java 21'):
            check(25)

    def test_sources_match_module_and_exclude_other_payloads(self):
        java = self.module / 'src/main/java'
        self.entries.update({p.relative_to(java).as_posix(): p.read_bytes() for p in java.rglob('*.java')})
        maven = f'META-INF/maven/{dist.GROUP}/{self.artifact}/'
        self.entries.update({maven + 'pom.xml': b'consumer', maven + 'pom.properties': b'properties'})

        def check(entries):
            dist.check_archive(archive(entries), self.artifact, self.version, '-sources.jar', b'consumer')

        check(self.entries)
        for name in ('META-INF/LICENSE', 'META-INF/profile.properties', 'META-INF/approval.properties',
                     'META-INF/services/org.junit.platform.launcher.TestExecutionListener',
                     'io/github/gmcnicol/kernel/contract/ContractListener.java', 'libkernel_cedar.so',
                     'io/github/gmcnicol/taxi/GenerateMojo.java', maven + 'pom.xml'):
            with self.subTest(name=name), self.assertRaises(dist.ReleaseError):
                check({**self.entries, name: b'changed'})

    def test_javadoc_requires_both_goals_and_all_notices(self):
        self.entries.update({'index.html': b'index', 'element-list': b'io.github.gmcnicol.taxi\n',
                             'io/github/gmcnicol/taxi/GenerateMojo.html': b'generate',
                             'io/github/gmcnicol/taxi/ConformanceMojo.html': b'verify'})
        for name in ('LICENSE', 'ASSEMBLY_EXCEPTION', 'ADDITIONAL_LICENSE_INFO', 'jqueryUI.md',
                     'jquery.md', 'dejavufonts.md'):
            self.entries['legal/' + name] = b'doclet'

        def check(entries):
            dist.check_archive(archive(entries), self.artifact, self.version, '-javadoc.jar', b'')

        check(self.entries)
        for missing in ('META-INF/LICENSE-APACHE', 'META-INF/THIRD-PARTY-NOTICES.md',
                        'io/github/gmcnicol/taxi/ConformanceMojo.html'):
            with self.subTest(missing=missing), self.assertRaises(dist.ReleaseError):
                check({name: data for name, data in self.entries.items() if name != missing})
        with self.assertRaises(dist.ReleaseError):
            check({**self.entries, 'qualification/profiles/profile.properties': b'bad'})

    def test_native_notices_cannot_be_replaced_with_an_inventory(self):
        self.entries['META-INF/NATIVE-NOTICES.txt'] = (dist.ROOT / 'kernel/native/NOTICE').read_bytes()
        for suffix in ('.jar', '-sources.jar', '-javadoc.jar'):
            with self.subTest(suffix=suffix), self.assertRaisesRegex(dist.ReleaseError, 'NATIVE-NOTICES'):
                dist.check_archive(archive(self.entries), dist.RUNTIME, self.version, suffix, b'')
