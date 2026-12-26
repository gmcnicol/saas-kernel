"""Offline tests of the exact-byte Central bundle contract."""
import hashlib
import importlib.util
from pathlib import Path
import sys
import tempfile
import unittest
import zipfile

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from release import ReleaseError, filenames, digest
SPEC = importlib.util.spec_from_file_location(
    "central_bundle", Path(__file__).resolve().parents[1] / "central-bundle.py")
central = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(central)


class CentralBundleTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.published = self.root / "published"
        self.published.mkdir()
        self.output = self.root / "bundle.zip"
        self.version = "0.3.4"
        self.record = {"version": self.version, "files": {}}
        for name, artifact in filenames(self.version).items():
            data = (b'<project xmlns="http://maven.apache.org/POM/4.0.0">'
                    b'<licenses><license><name>MIT License</name></license></licenses>'
                    b'</project>' if name.endswith(".pom") else name.encode())
            (self.published / name).write_bytes(data)
            (self.published / (name + ".asc")).write_bytes(b"signature fixture")
            self.record["files"][name] = digest(data)

    def test_repository_layout_and_checksums(self):
        central.bundle(self.record, self.published, self.output)
        with zipfile.ZipFile(self.output) as archive:
            self.assertEqual(len(archive.namelist()), 48)
            for name, artifact in filenames(self.version).items():
                path = f"io/github/gmcnicol/{artifact}/{self.version}/{name}"
                data = (self.published / name).read_bytes()
                self.assertEqual(archive.read(path), data)
                self.assertEqual(archive.read(path + ".asc"), b"signature fixture")
                for algorithm in ("md5", "sha1", "sha256", "sha512"):
                    self.assertEqual(archive.read(path + "." + algorithm),
                                     hashlib.new(algorithm, data).hexdigest().encode())
        with self.assertRaises(ReleaseError):
            central.bundle(self.record, self.published, self.output)

    def test_tampered_original_is_refused(self):
        (self.published / next(iter(self.record["files"]))).write_bytes(b"tampered")
        with self.assertRaises(ReleaseError):
            central.bundle(self.record, self.published, self.output)
        self.assertFalse(self.output.exists())

    def test_missing_signature_is_refused(self):
        next(self.published.glob("*.asc")).unlink()
        with self.assertRaises(ReleaseError):
            central.bundle(self.record, self.published, self.output)
        self.assertFalse(self.output.exists())

    def test_non_mit_pom_is_refused_even_if_hash_matches(self):
        path = next(self.published.glob("*.pom"))
        path.write_bytes(path.read_bytes().replace(b"MIT License", b"Apache License"))
        self.record["files"][path.name] = digest(path.read_bytes())
        with self.assertRaises(ReleaseError):
            central.bundle(self.record, self.published, self.output)
        self.assertFalse(self.output.exists())


if __name__ == "__main__":
    unittest.main()
