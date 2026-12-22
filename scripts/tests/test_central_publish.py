"""Offline publisher transport, recovery, and workflow-boundary tests."""
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

SPEC = importlib.util.spec_from_file_location(
    "central_publish", Path(__file__).resolve().parents[1] / "central-publish.py")
import sys
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
central = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(central)
from release import ReleaseError

ID = "28570f16-da32-4c14-bd2e-c1acc0782365"
VERSION = "0.3.4"
PURLS = ["pkg:maven/io.github.gmcnicol/saas-kernel@" + VERSION,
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
            self.assertEqual(central.submit(Path("/tmp/saas-kernel-0.3.4-central.zip"), VERSION), ID)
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
                    central.submit(Path("/tmp/fixture.zip"), VERSION)
                self.assertEqual(run.call_count, 1)

    def test_published_must_match_exact_coordinates(self):
        with patch.object(central, "request", side_effect=[
                status("VALIDATING"), status("PUBLISHING"), status("PUBLISHED", PURLS)]), \
                patch.object(central.time, "sleep"):
            central.wait_published(ID, VERSION)
        for response in (status("FAILED"), status("VALIDATED"), status("PUBLISHED", PURLS[:1])):
            with patch.object(central, "request", return_value=response), self.assertRaises(ReleaseError):
                central.wait_published(ID, VERSION)
        with patch.object(central, "request", return_value=status("PENDING")), self.assertRaises(ReleaseError):
            central.wait_published(ID, VERSION, wait_seconds=0)

    def test_complete_registry_skips_upload(self):
        with patch.object(central, "verify", return_value={"version": VERSION}), \
                patch.object(central, "probe", return_value={"state": "complete"}), \
                patch.object(central, "submit") as submit:
            central.publish(Path("/tmp/stage"), Path("/tmp/bundle"))
            submit.assert_not_called()

    def test_rerun_refuses_upload_when_registry_empty(self):
        with patch.object(central, "verify", return_value={"version": VERSION}), \
                patch.object(central, "probe", return_value={"state": "empty"}), \
                patch.dict(os.environ, {"GITHUB_RUN_ATTEMPT": "2"}), \
                patch.object(central, "submit") as submit:
            with self.assertRaises(ReleaseError):
                central.publish(Path("/tmp/stage"), Path("/tmp/bundle"))
            submit.assert_not_called()

    def test_public_registry_propagation_waits_only_for_missing_files(self):
        with patch.object(central, "registry_files", side_effect=[
                iter([("a", None), ("b", b"present")]),
                iter([("a", b"present"), ("b", b"present")])]), \
                patch.object(central.time, "sleep"):
            central.wait_public(Path("/tmp/stage"))
        with patch.object(central, "registry_files", side_effect=ReleaseError("hash mismatch")), \
                self.assertRaises(ReleaseError):
            central.wait_public(Path("/tmp/stage"))

    def test_workflow_gates_publication_and_release_receipt(self):
        workflow = (Path(__file__).resolve().parents[2] / ".github/workflows/release.yml").read_text()
        self.assertLess(workflow.index("Ensure Central publisher credentials"),
                        workflow.index("reserve the tag"))
        self.assertLess(workflow.index("Assemble Maven Central bundle"), workflow.index("central-publish.py"))
        self.assertLess(workflow.index("central-publish.py"), workflow.index("Prove an anonymous consumer"))
        self.assertLess(workflow.index("Prove an anonymous consumer"), workflow.index("Publish versioned source and provenance receipt"))
        self.assertIn("--registry central", workflow)
        self.assertIn("github.ref == 'refs/heads/main'", workflow)


if __name__ == "__main__":
    unittest.main()
