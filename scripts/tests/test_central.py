"""Offline Portal transport and the two immutable registries. No production credentials."""
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import textwrap
import unittest
from unittest.mock import patch
import zipfile

from test_promotion import PromotionFixture
from test_release import FakeHTTP

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import central
import release
from release import ReleaseError

ID = "28570f16-da32-4c14-bd2e-c1acc0782365"
VERSION = "0.4.0"
PURLS = ["pkg:maven/io.github.gmcnicol/saas-kernel@" + VERSION,
         "pkg:maven/io.github.gmcnicol/saas-kernel-acceptance-contract@" + VERSION,
         "pkg:maven/io.github.gmcnicol/saas-kernel-taxi-generator@" + VERSION]


def status(state, urls=None):
    return json.dumps({"deploymentId": ID, "deploymentState": state,
                       "purls": urls or []}).encode()


class PublisherTests(unittest.TestCase):
    def test_authentication_uses_stdin_and_no_redirect_or_retry(self):
        response = subprocess.CompletedProcess([], 0, stdout=(ID + "\n201").encode())
        with patch.dict(os.environ, {"CENTRAL_TOKEN_USERNAME": "fake-name",
                                     "CENTRAL_TOKEN_PASSWORD": "fake-password"}), \
                patch.object(central.subprocess, "run", return_value=response) as run:
            self.assertEqual(central.upload(Path("/tmp/saas-kernel-0.4.0-central.zip"), VERSION), ID)
        args, kwargs = run.call_args
        self.assertIn("--header", args[0])
        self.assertIn("@-", args[0])
        self.assertIn("publishingType=AUTOMATIC", args[0][-1])
        self.assertIn("central.sonatype.com/api/v1/publisher/upload", args[0][-1])
        self.assertNotIn("--location", args[0])
        self.assertNotIn("--retry", args[0])
        self.assertNotIn("fake-password", str(args))
        self.assertTrue(kwargs["input"].startswith(b"Authorization: Bearer "))
        self.assertEqual(run.call_count, 1)

    def test_upload_failure_or_redirect_never_retries(self):
        for code, body in [(1, b""), (0, b"redirect\n302"), (0, b"error\n400")]:
            with self.subTest(code=code, body=body), \
                    patch.object(central, "auth_header", return_value="test"), \
                    patch.object(central.subprocess, "run", return_value=
                                 subprocess.CompletedProcess([], code, stdout=body)) as run:
                with self.assertRaises(ReleaseError):
                    central.upload(Path("/tmp/fixture.zip"), VERSION)
                self.assertEqual(run.call_count, 1)

    def test_published_must_match_exact_coordinates(self):
        with patch.object(central, "request", side_effect=[
                status("VALIDATING"), status("PUBLISHING"), status("PUBLISHED", PURLS)]), \
                patch.object(central.time, "sleep"):
            self.assertEqual(central.wait_published(ID, VERSION), sorted(PURLS))
        for response in (status("FAILED"), status("VALIDATED"), status("PUBLISHED", PURLS[:2]),
                         status("PUBLISHED", PURLS * 2), status("PUBLISHED", PURLS).replace(ID.encode(), b"stale")):
            with patch.object(central, "request", return_value=response), self.assertRaises(ReleaseError):
                central.wait_published(ID, VERSION)
        with patch.object(central, "request", return_value=status("PENDING")), self.assertRaises(ReleaseError):
            central.wait_published(ID, VERSION, wait_seconds=0)

    def test_published_status_with_optional_package_metadata(self):
        published = {"deploymentId": ID, "deploymentState": "PUBLISHED"}
        for metadata in ({}, {"purls": None}, {"purls": []}):
            with self.subTest(metadata=metadata), patch.object(central, "request", return_value=
                    json.dumps({**published, **metadata}).encode()):
                self.assertIsNone(central.wait_published(ID, VERSION))
        files = [p + suffix for p in PURLS for suffix in ("?type=jar", "?type=pom", "?classifier=sources&type=jar")]
        with patch.object(central, "request", return_value=status("PUBLISHED", files)):
            self.assertEqual(central.wait_published(ID, VERSION), sorted(PURLS))
        for urls in (PURLS + ["pkg:maven/other/project@1?type=jar"], [*PURLS[:2], PURLS[2] + "1?type=pom"],
                     [None], "invalid", [*PURLS, PURLS[0] + "?classifier=unknown"]):
            with self.subTest(urls=urls), patch.object(central, "request", return_value=status("PUBLISHED", urls)), \
                    self.assertRaises(ReleaseError):
                central.wait_published(ID, VERSION)

    def test_missing_portal_list_never_substitutes_for_verified_public_coordinates(self):
        identity = {"version": VERSION}
        with tempfile.TemporaryDirectory() as tmp, patch.object(central, "wait_published", return_value=None):
            work = Path(tmp)
            central.save(work / "deployment.json", {"candidate": identity, "deployment": ID})
            for urls in ([], PURLS[:2], PURLS + [PURLS[0]], [*PURLS[:2], PURLS[2] + "1"]):
                with self.subTest(urls=urls), patch.object(central, "wait_public", return_value=sorted(urls)), \
                        self.assertRaisesRegex(ReleaseError, "public POM coordinates"):
                    central.confirm(work, work, identity)
                self.assertFalse((work / "confirmed.json").exists())

    def test_long_publication_can_finish_after_the_old_timeout(self):
        with patch.object(central, "request", side_effect=[status("PUBLISHING"), status("PUBLISHED", PURLS)]), \
                patch.object(central.time, "monotonic", side_effect=[0, 901]), patch.object(central.time, "sleep"):
            self.assertEqual(central.wait_published(ID, VERSION), sorted(PURLS))
        self.assertEqual(central.WAIT_SECONDS, 45 * 60)

    def test_public_registry_propagation_waits_only_for_missing_files(self):
        with patch.object(central, "registry_files", side_effect=[
                iter([("a", None), ("b", b"present")]),
                iter([("a", b"present"), ("b", b"present")])]), \
                patch.object(central.time, "sleep"):
            central.wait_public(Path("/tmp/stage"))
        with patch.object(central, "registry_files", side_effect=ReleaseError("hash mismatch")), \
                self.assertRaises(ReleaseError):
            central.wait_public(Path("/tmp/stage"))

        with patch.object(central, "registry_files", return_value=[("a", None)]), self.assertRaises(ReleaseError):
            central.wait_public(Path("/tmp/stage"), wait_seconds=0)

    def test_ambiguous_attempt_is_never_repeated(self):
        identity = {"run": 123, "source": "reviewed"}
        with tempfile.TemporaryDirectory() as tmp, patch.dict(os.environ, GITHUB_RUN_ATTEMPT="2"), \
                patch.object(central, "upload") as upload:
            work = Path(tmp)
            for result in ("success", "cancelled", "failure", "skipped"):
                jobs = {"total_count": 1, "jobs": [{"name": "publish", "steps": [
                    {"name": central.SUBMIT_STEP, "conclusion": result}]}]}
                with patch.object(central, "api", side_effect=[{"total_count": 0, "artifacts": []}, jobs]):
                    if result == "skipped":
                        self.assertFalse(central.recover(work, identity))
                    else:
                        with self.assertRaisesRegex(ReleaseError, "do not resubmit"):
                            central.submit(work, work, {}, identity)
            upload.assert_not_called()

    def test_retry_uses_only_the_original_matching_deployment(self):
        identity = {"run": 123, "qualification": "reviewed"}
        item = {"name": "central-deployment-123", "expired": False}
        with tempfile.TemporaryDirectory() as tmp, patch.dict(os.environ, GITHUB_RUN_ATTEMPT="2"), \
                patch.object(central, "github") as download, patch.object(central, "api") as api:
            work = Path(tmp)
            previous = work / "previous-deployment"
            previous.mkdir()
            for items in ([item, item], [dict(item, expired=True)]):
                api.return_value = {"total_count": len(items), "artifacts": items}
                with self.assertRaises(ReleaseError):
                    central.recover(work, identity)
            download.assert_not_called()
            api.return_value = {"total_count": 1, "artifacts": [item]}
            path = previous / "deployment.json"
            checkpoint = {"deployment": ID, "candidate": identity, "attempt": 1}
            for change in ({"deployment": "bogus"}, {"candidate": dict(identity, qualification="other")}, {"attempt": 2}):
                path.write_text(json.dumps({**checkpoint, **change}))
                with self.assertRaises(ReleaseError):
                    central.recover(work, identity)
            path.write_text(json.dumps(checkpoint))
            with patch.object(central, "probe", return_value={"state": "complete"}), \
                    patch.dict(os.environ, GITHUB_OUTPUT=str(work / "output")):
                central.plan(work, work, identity)
            self.assertEqual((work / "output").read_text(), "resume=true\n")
            self.assertEqual(central.load(work / "deployment.json"), checkpoint)

    def test_first_attempt_never_overwrites_an_existing_release(self):
        with patch.dict(os.environ, GITHUB_RUN_ATTEMPT="1"), patch.object(central, "upload") as upload, \
                patch.object(central, "probe", return_value={"state": "complete"}), self.assertRaises(ReleaseError):
            central.plan(Path("."), Path("."), {"run": 3})
        upload.assert_not_called()


# Public IETF interoperability sample (not a credential): draft-bre-openpgp-samples-01 §2.2.
# https://www.ietf.org/archive/id/draft-bre-openpgp-samples-01.txt
ALICE = "EB85BB5FA33A75E15E944E63F231550C4F47E38E"
WORKFLOW = (central.ROOT / ".github/workflows/release.yml").read_text()


def shell_step(label):
    body = WORKFLOW.split("      - name: " + label, 1)[1].split("        run: |\n", 1)[1]
    return textwrap.dedent(body.split("\n      - name:", 1)[0])


class ReleaseWorkflowTests(unittest.TestCase):
    def test_secret_scope_and_missing_credentials_before_key_import(self):
        self.assertNotIn("workflow_dispatch", WORKFLOW)
        self.assertIn("github.ref == 'refs/heads/main'", WORKFLOW)
        self.assertIn(central.SUBMIT_STEP, WORKFLOW)
        self.assertNotIn("--send-keys", WORKFLOW)
        build = (central.ROOT / ".github/workflows/build.yml").read_text()
        self.assertNotIn("secrets.", build)
        self.assertIn("scripts/check_distribution.py", build)
        self.assertLess(WORKFLOW.index("Require both publishers"), WORKFLOW.index("reserve the tag"))
        credentials = ("CENTRAL_TOKEN_USERNAME", "CENTRAL_TOKEN_PASSWORD", "MAVEN_GPG_PRIVATE_KEY",
                       "MAVEN_GPG_PASSPHRASE", "GITHUB_TOKEN", "GITHUB_ACTOR")
        for key in credentials:
            env = {k: "fixture" for k in credentials if k != key}
            result = subprocess.run(["bash", "-c", shell_step("Require both publishers")],
                                    env=env, capture_output=True, text=True)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("Missing required release credential: " + key, result.stdout)

    def test_interrupted_release_metadata_never_exposes_a_partial_draft(self):
        script = """
        gh() {
          case "$2" in
            repos/*) echo sha ;;
            view) echo true ;;
            download) mkdir "$5"; touch "$5/release.json" ;;
            *) echo "unexpected mutation" >&2; exit 1 ;;
          esac
        }
        """
        with tempfile.TemporaryDirectory() as tmp:
            result = subprocess.run(["bash", "-c", script + shell_step("Publish versioned source")],
                                    env=dict(RUNNER_TEMP=tmp, VERSION=VERSION, GITHUB_REPOSITORY="example/repo",
                                             BUILD_SHA="sha"), capture_output=True, text=True)
            self.assertNotEqual(result.returncode, 0)
            self.assertTrue((Path(tmp) / "release-assets/release.json").exists())
            self.assertNotIn("unexpected mutation", result.stderr)


class DualPublicationTests(PromotionFixture):
    def build_files(self, changes=None):
        super().build_files(changes)
        for path in self.root.glob("*/.flattened-pom.xml"):
            path.write_text(path.read_text().replace("</project>",
                "<licenses><license><name>MIT License</name></license></licenses></project>"))

    def test_pull_request_cannot_contact_publishers_or_sign(self):
        self.candidate()
        self.run_git('checkout', '--detach', self.build_sha)
        with patch.object(central, "ROOT", self.root), patch.object(central, "api") as api, \
                patch.object(central, "verify_signature") as signing, patch.object(central, "request") as request, \
                patch.dict(os.environ, RUNNER_TEMP=str(self.base), GITHUB_EVENT_NAME="pull_request"), \
                patch.object(central, "probe") as probe:
            self.directory.rename(self.base / "kernel-release")
            for step in ("plan", "submit", "confirm", "finish"):
                with patch.object(sys, "argv", ["central.py", step]), self.assertRaisesRegex(ReleaseError, "matching promoted main release"):
                    central.main()
            for call in (api, signing, request, probe):
                call.assert_not_called()

    def test_simulated_release_from_qualified_stage_to_two_verified_registries(self):
        self.candidate('0.4.1')
        self.qualify()
        self.destination = self.base / "kernel-release"
        result = self.promote()
        self.assertEqual(result.returncode, 0, result.stderr)
        checksum = dict(line.split("=", 1) for line in self.output.read_text().splitlines())["qualification"]
        env = dict(GITHUB_WORKFLOW="release", GITHUB_EVENT_NAME="push", GITHUB_REF="refs/heads/main",
                   GITHUB_REPOSITORY="example/kernel", GITHUB_SHA=self.main_sha, GITHUB_RUN_ID="45",
                   GITHUB_RUN_ATTEMPT="1", GITHUB_OUTPUT=str(self.output), GITHUB_ACTOR="fixture",
                   GITHUB_TOKEN="not-real", QUALIFICATION=checksum, VERSION=self.version,
                   GNUPGHOME=str(self.base / "gnupg"))
        http = FakeHTTP()
        with patch.dict(os.environ, env), patch.object(central, "ROOT", self.root), \
                patch.object(central, "REPOSITORY", "example/kernel"), \
                patch.object(release, "registry_opener", return_value=http):
            record, identity = central.qualified(self.destination)
            central.plan(self.base, self.destination, identity)
            self.assertIn("resume=false", self.output.read_text())
            with patch.dict(os.environ, QUALIFICATION="0" * 64), self.assertRaises(ReleaseError):
                central.qualified(self.destination)
            Path(env["GNUPGHOME"]).mkdir(mode=0o700)
            subprocess.run(["gpg", "--batch", "--import", str(Path(__file__).with_name("ietf-alice.asc"))],
                           capture_output=True, check=True)
            self.addCleanup(subprocess.run, ["gpgconf", "--homedir", env["GNUPGHOME"], "--kill", "gpg-agent"])
            self.fake_github(http, record)
            published = self.base / "published"
            release.verify_published(self.root, self.destination, published)
            output = self.base / "original.zip"
            with self.assertRaisesRegex(ReleaseError, "authorised signer"):
                central.bundle(record, published, output)
            self.assertFalse(output.exists())
            with patch.object(central, "SIGNER", ALICE):
                self.bundle_controls(record, published, output)
                self.prove_completion(http, record, identity)
            self.assertEqual(release.verify(self.root, self.destination), record)

    def fake_github(self, http, record):
        for name, artifact in release.filenames(self.version).items():
            url = f"{release.REGISTRIES['github']}/io/github/gmcnicol/{artifact}/{self.version}/{name}"
            path = self.destination / name
            signature = self.base / (name + ".asc")
            subprocess.run(["gpg", "--batch", "--armor", "--detach-sign", "--output", str(signature), str(path)],
                           capture_output=True, check=True)
            http.payload[url] = path.read_bytes()
            self.assertEqual(release.digest(http.payload[url]), record["files"][name])
            http.payload[url + ".asc"] = signature.read_bytes()
            for algorithm in ("md5", "sha1"):
                http.payload[url + "." + algorithm] = hashlib.new(algorithm, http.payload[url]).hexdigest().encode()

    def bundle_controls(self, record, published, output):
        central.bundle(record, published, output)
        with self.assertRaises(ReleaseError):
            central.bundle(record, published, output)
        output.unlink()
        path = next(published.glob("*.pom"))
        signature = Path(str(path) + ".asc")
        data, sig = path.read_bytes(), signature.read_bytes()
        for mutation in ("tamper", "missing", "invalid", "licence"):
            changed = {**record, "files": record["files"].copy()}
            if mutation == "tamper":
                path.write_bytes(b"tampered")
            if mutation == "missing":
                signature.unlink()
            if mutation == "invalid":
                signature.write_bytes(b"not a signature")
            if mutation == "licence":
                path.write_bytes(data.replace(b"MIT License", b"Apache"))
                changed["files"][path.name] = release.digest(path.read_bytes())
            with self.subTest(mutation=mutation), self.assertRaises(ReleaseError):
                central.bundle(changed, published, output)
            self.assertFalse(output.exists())
            path.write_bytes(data)
            signature.write_bytes(sig)

    def simulate_portal(self, http, record, identity):
        def portal(endpoint, query, expected, extra=(), max_time=None):
            if endpoint == "/status":
                self.assertEqual(query, {"id": ID})
                return json.dumps({"deploymentId": ID, "deploymentState": "PUBLISHED"}).encode()
            self.assertEqual((endpoint, expected, query["publishingType"]), ("/upload", 201, "AUTOMATIC"))
            with zipfile.ZipFile(extra[1].split("@")[1].split(";")[0]) as archive:
                self.assertEqual(len(archive.namelist()), 72)
                for name, artifact in release.filenames(self.version).items():
                    key = f"io/github/gmcnicol/{artifact}/{self.version}/{name}"
                    data = archive.read(key)
                    self.assertEqual(data, (self.destination / name).read_bytes())
                    self.assertEqual(archive.read(key + ".asc"), (self.base / "published" / (name + ".asc")).read_bytes())
                    for algorithm in ("md5", "sha1", "sha256", "sha512"):
                        self.assertEqual(archive.read(key + "." + algorithm), hashlib.new(algorithm, data).hexdigest().encode())
                for name in archive.namelist():
                    http.payload[release.REGISTRIES["central"] + "/" + name] = archive.read(name)
            return ID.encode()

        with patch.object(central, "request", side_effect=portal) as transport:
            central.submit(self.base, self.destination, record, identity)
            with self.assertRaises(ReleaseError):
                central.submit(self.base, self.destination, record, identity)
            central.confirm(self.base, self.destination, identity)
            self.assertEqual(transport.call_count, 2)
        release.verify_published(self.root, self.destination, self.base / "central-published", "central")

    def prove_completion(self, http, record, identity):
        evidence = self.base / "kernel-release-qualification"
        for registry, directory in (("github", "registry-consumer"), ("central", "central-consumer")):
            path = self.base / directory
            path.mkdir()
            proof = dict(registry=registry, version=self.version, source=record["sha"], tree=record["tree"],
                         files=record["files"], cases=central.consumer_cases(evidence))
            if registry == "central":
                with self.assertRaisesRegex(ReleaseError, 'Expected a regular file'):
                    central.finish(self.base, record, identity)
                central.save(path / "proof.json", dict(proof, source="stale"))
                with self.assertRaises(ReleaseError):
                    central.finish(self.base, record, identity)
                (path / "proof.json").unlink()
                self.assertFalse((self.base / "publication.json").exists())
            if registry == "github":
                with patch.object(central, "upload") as upload, self.assertRaises(ReleaseError):
                    central.submit(self.base, self.destination, record, identity)
                upload.assert_not_called()
            central.save(path / "proof.json", proof)
            if registry == "github":
                self.simulate_portal(http, record, identity)
        central.finish(self.base, record, identity)
        receipt = central.load(self.base / "publication.json")
        self.assertEqual(receipt["deployment"], ID)
        self.assertEqual(receipt["coordinates"], sorted(p.replace(VERSION, self.version) for p in PURLS))
        self.assertEqual(receipt["files"], record["files"])
        self.assertEqual(receipt["native"], record["native"])
        self.assertEqual(set(receipt["consumers"]), {"github", "central"})
        self.assertEqual(len(receipt["signatures"]), 12)
