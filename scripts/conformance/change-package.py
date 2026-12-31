"""Maven pre-integration-test hook for disposable, already tested Boot applications."""
from io import BytesIO
from pathlib import Path
import sys
from zipfile import ZipFile


def change(jar, variant):
    resources = {'policy': 'BOOT-INF/classes/authorisation/policies.cedar',
                 'resource': 'BOOT-INF/classes/application.properties',
                 'index': 'META-INF/saas-kernel/semantic-index.properties'}
    replacement = jar.with_suffix('.changed')
    with ZipFile(jar) as source, ZipFile(replacement, 'w') as dest:
        library, = [n for n in source.namelist() if n.startswith('BOOT-INF/lib/spring-jdbc-')]
        launchers = {'non-entry': b'LedgerlingPresentation', 'other-main': b'OtherLauncher'}
        target = 'META-INF/MANIFEST.MF' if variant in launchers else resources.get(variant, library)
        if source.namelist().count(target) != 1:
            raise ValueError(f'Expected one {target}')
        for entry in source.infolist():
            data = source.read(entry)
            if entry.filename == target:
                if variant == 'removed':
                    continue
                if variant in launchers:
                    prefix = b'Start-Class: io.github.gmcnicol.ledgerling.'
                    original = prefix + b'LedgerlingApplication\r\n'
                    replacement_class = launchers[variant]
                    if data.count(original) != 1 or ('BOOT-INF/classes/io/github/gmcnicol/ledgerling/'
                                                    + replacement_class.decode() + '.class') not in source.namelist():
                        raise ValueError('Expected Ledgerling launcher and compiled replacement')
                    data = data.replace(original, prefix + replacement_class + b'\r\n')
                elif variant in resources:
                    data += b'\n# modified after tests\n'
                elif variant == 'changed':
                    nested = BytesIO(data)
                    with ZipFile(nested, 'a') as archive:
                        archive.writestr('changed-after-tests', b'changed')
                    data = nested.getvalue()
                elif variant == 'renamed':
                    entry.filename = 'BOOT-INF/lib/renamed-spring-jdbc.jar'
                elif variant == 'added':
                    dest.writestr('BOOT-INF/lib/unexpected.jar', data)
                elif variant == 'duplicate':
                    dest.writestr(target, data)
                else:
                    raise ValueError(variant)
            dest.writestr(entry, data)
    replacement.replace(jar)
    print(f'Changed packaged {target}: {variant}')


if __name__ == '__main__':
    change(Path(sys.argv[1]), sys.argv[2])
