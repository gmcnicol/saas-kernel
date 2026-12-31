"""Collect notices offline after build.sh, without modifying its inputs or cache."""

import hashlib
import io
import os
from pathlib import Path
import re
import subprocess
import sys
import tarfile
import tomllib

HERE = Path(__file__).resolve().parent
CACHE = Path(os.environ.get('KERNEL_NATIVE_CACHE', HERE.parent / 'target/native-cache'))
NOTICE = re.compile(r'licen[cs]e|notice|copyright|copying|authors|patents|credits', re.I)


def crate_texts(package, declared):
    key = package['name'] + '-' + package['version']
    archive, = (CACHE / 'cargo/registry/cache').glob(f'index.crates.io-*/{key}.crate')
    data = archive.read_bytes()
    if hashlib.sha256(data).hexdigest() != package['checksum']:
        raise ValueError(f'Cargo.lock checksum mismatch: {key}')
    with tarfile.open(fileobj=io.BytesIO(data), mode='r:gz') as crate:
        manifest = tomllib.load(crate.extractfile(key + '/Cargo.toml'))['package']
        if manifest['license'] != declared:
            raise ValueError(f'Licence changed: {key}')
        for member in crate:
            if member.isfile() and NOTICE.search(Path(member.name).name):
                yield member.name, crate.extractfile(member).read()


def collect(out):
    properties = out / 'saas-kernel/native/build.properties'
    build = dict(line.split('=', 1) for line in properties.read_text().splitlines())
    inventory = (HERE / 'NOTICE').read_bytes()
    lock = (HERE / 'Cargo.lock').read_bytes()
    if (hashlib.sha256(lock).hexdigest() != build['cargo.lock.sha256']
            or build['cargo.lock.sha256'].encode() not in inventory):
        raise ValueError('Reconcile native NOTICE with Cargo.lock')
    rows = inventory.decode().strip().split('\n\n')[-1].splitlines()
    texts = [inventory]

    def add(name, data):
        texts.extend([f'\n===== {name} =====\n'.encode(), data])

    base = build['cedar.source'].split('+')[0]
    for repo in [*CACHE.glob('cargo/git/db/*'), CACHE / 'cedar-base.git']:
        git = ['git', f'--git-dir={repo}', 'cat-file']
        if subprocess.run([*git, '-e', base + '^{commit}'], stderr=subprocess.DEVNULL).returncode == 0:
            break
    else:
        raise ValueError('Missing pinned Cedar checkout')
    for name in ('LICENSE', 'NOTICE', 'THIRD_PARTY_LICENSES.txt'):
        add('cedar/' + base + '/' + name, subprocess.check_output([*git, 'blob', base + ':' + name]))

    for package, row in zip(tomllib.loads(lock.decode())['package'], rows, strict=True):
        name, version, declared = row.split(' ', 2)
        if (name, version) != (package['name'], package['version']):
            raise ValueError(f'Wrong inventory entry: {row}')
        if 'source' not in package or declared == 'lock-only':
            continue
        files = list(crate_texts(package, declared))
        if not files and name not in {'jni-sys-macros', 'rustc_lexer'}:
            raise ValueError(f'Missing licence files: {name}')
        for path, data in files:
            add(path, data)

    # Include the standard library, which is not part of Cargo.lock.
    docker = ['docker', 'run', '--rm', '--pull=never', '--network=none', '--read-only',
              '--user', f'{os.getuid()}:{os.getgid()}', '--platform', 'linux/amd64', build['toolchain'], 'sh', '-ec']
    doc = 'cd "$(rustc --print sysroot)/share/doc/rust"; '
    add('Rust standard library', subprocess.check_output([*docker, doc +
        'cat licenses/MIT.txt licenses/Apache-2.0.txt licenses/BSD-2-Clause.txt licenses/Unicode-3.0.txt']))
    (out / 'COPYRIGHT-library.html').write_bytes(subprocess.check_output([*docker, doc + 'cat COPYRIGHT-library.html']))
    (out / 'NATIVE-NOTICES.txt').write_bytes(b'\n'.join(texts))


if __name__ == '__main__':
    collect(Path(sys.argv[1]))
