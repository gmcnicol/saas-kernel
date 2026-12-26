#!/usr/bin/env python3
"""Assemble a Central Portal repository-layout ZIP from verified release bytes."""

import argparse
import hashlib
from pathlib import Path
import sys
import zipfile

from release import (
    GROUP, ROOT, MAX_FILE, MAX_METADATA, MAX_SIGNATURE, ReleaseError,
    digest, external_directory, field, filenames, pom, read_file, require, verify,
)


def bundle(record, published, output):
    version = record["version"]
    names = filenames(version)
    expected = set(names) | {name + ".asc" for name in names}
    require(set(record["files"]) == set(names), "Unexpected receipt file set")
    require({p.name for p in published.iterdir()} == expected,
            "Central bundle requires exactly the verified files and signatures")
    require(not output.exists(), "Refusing to overwrite Central bundle")
    # All original bytes must match the signed release receipt; never rebuild them.
    payload = {}
    for name, artifact in names.items():
        original = read_file(published / name, MAX_METADATA if name.endswith(".pom") else MAX_FILE)
        require(digest(original) == record["files"][name], "Central bundle original hash mismatch")
        if name.endswith(".pom"):
            node = pom(original)
            require(field(node, "licenses/license/name") == "MIT License",
                    "New Central release must declare MIT in its consumer POM")
        signature = read_file(published / (name + ".asc"), MAX_SIGNATURE)
        require(bool(signature), "Missing detached signature")
        prefix = GROUP.replace(".", "/") + "/" + artifact + "/" + version + "/"
        payload[prefix + name] = original
        payload[prefix + name + ".asc"] = signature
        for kind in ("md5", "sha1", "sha256", "sha512"):
            # MD5/SHA-1 are Central-required transport sidecars, not trust checks.
            payload[prefix + name + "." + kind] = hashlib.new(kind, original).hexdigest().encode("ascii")
    require(sum(map(len, payload.values())) < 1024 ** 3, "Central bundle exceeds size limit")
    with zipfile.ZipFile(output, "x", compression=zipfile.ZIP_DEFLATED) as archive:
        for name, data in sorted(payload.items()):
            archive.writestr(name, data)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("release_directory", type=Path)
    parser.add_argument("published_directory", type=Path)
    parser.add_argument("bundle_directory", type=Path)
    args = parser.parse_args()
    try:
        record = verify(ROOT, args.release_directory)
        published = external_directory(ROOT, args.published_directory)
        target = external_directory(ROOT, args.bundle_directory, new=True)
        require(not target.is_relative_to(published) and
                not target.is_relative_to(args.release_directory.resolve()),
                "Bundle must be outside the original release and download directories")
        target.mkdir(mode=0o700)
        output = target / ("saas-kernel-" + record["version"] + "-central.zip")
        bundle(record, published, output)
        print("Central bundle assembled from verified registry downloads:", output.name)
    except (ReleaseError, OSError, ValueError, KeyError, zipfile.BadZipFile):
        raise SystemExit("Central bundle refused: invalid release or incomplete verified files") from None


if __name__ == "__main__":
    main()
