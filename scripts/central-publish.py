#!/usr/bin/env python3
"""Submit one exact signed bundle to Central for automatic publication."""

import argparse
import base64
import json
import os
from pathlib import Path
import re
import subprocess
import time
from urllib.parse import urlencode
import uuid

from release import ROOT, ARTIFACTS, GROUP, ReleaseError, external_directory, probe, registry_files, require, verify

HOST = "https://central.sonatype.com/api/v1/publisher"
MAX_RESPONSE = 1024 * 1024
WAIT_SECONDS = 900
POLL_INTERVAL = 15


def auth_header():
    user = os.environ.get("CENTRAL_TOKEN_USERNAME")
    password = os.environ.get("CENTRAL_TOKEN_PASSWORD")
    require(user and password, "Central publishing credentials must be configured")
    encoded = base64.b64encode((user + ":" + password).encode()).decode("ascii")
    return "Authorization: Bearer " + encoded + "\n"


def request(endpoint, query, expected, extra=(), max_time=60):
    url = HOST + endpoint + "?" + urlencode(query)
    # --disable ignores ~/.curlrc; credentials are sent via stdin, never argv.
    # No redirects and no retry on upload: the mutation may have succeeded.
    response = subprocess.run(
        ["curl", "--disable", "--silent", "--show-error", "--request", "POST",
         "--proto", "=https", "--connect-timeout", "15", "--max-time", str(max_time),
         "--max-filesize", str(MAX_RESPONSE), "--header", "@-",
         "--write-out", "\n%{http_code}", *extra, url],
        input=auth_header().encode("ascii"), capture_output=True,
    )
    require(response.returncode == 0, "Central API request failed; inspect Portal before resubmitting")
    data, separator, status = response.stdout.rpartition(b"\n")
    require(separator and status == str(expected).encode("ascii") and len(data) <= MAX_RESPONSE,
            "Unexpected Central API response; inspect Portal before resubmitting")
    return data


def deployment_id(value):
    require(isinstance(value, str) and re.fullmatch(r"[0-9a-fA-F-]{36}", value) is not None,
            "Invalid Central deployment ID")
    try:
        canonical = str(uuid.UUID(value))
    except ValueError:
        raise ReleaseError("Invalid Central deployment ID") from None
    require(canonical == value.lower(), "Invalid Central deployment ID")
    return canonical


def submit(bundle, version):
    name = "saas-kernel-" + version
    body = request(
        "/upload", {"name": name, "publishingType": "AUTOMATIC"}, 201,
        extra=("--form", "bundle=@" + str(bundle) + ";type=application/octet-stream"),
        max_time=300,
    )
    identifier = deployment_id(body.decode("ascii").strip())
    # This is a non-secret identifier needed to recover an interrupted publication.
    print("Central deployment ID: " + identifier, flush=True)
    if output := os.environ.get("GITHUB_OUTPUT"):
        with open(output, "a", encoding="utf-8") as stream:
            stream.write("deployment_id=" + identifier + "\n")
    return identifier


def wait_published(identifier, version, wait_seconds=WAIT_SECONDS):
    expected = {"pkg:maven/" + GROUP + "/" + artifact + "@" + version for artifact in ARTIFACTS}
    deadline = time.monotonic() + wait_seconds
    while True:
        body = request("/status", {"id": identifier}, 200)
        status = json.loads(body)
        require(isinstance(status, dict) and status.get("deploymentId") == identifier,
                "Central deployment identity mismatch")
        state = status.get("deploymentState")
        if state == "PUBLISHED":
            require(isinstance(status.get("purls"), list) and set(status["purls"]) == expected,
                    "Central returned unexpected published coordinates")
            return
        require(state in {"PENDING", "VALIDATING", "PUBLISHING"},
                "Central deployment did not publish; inspect its Portal validation results")
        print("Central deployment: " + state, flush=True)
        require(time.monotonic() < deadline, "Central publication not yet complete; inspect Portal")
        time.sleep(POLL_INTERVAL)


def wait_public(stage, wait_seconds=300):
    # Central can report PUBLISHED before its consumer-facing CDN serves every
    # file. Poll only missing files; a hash mismatch or other error is fatal.
    deadline = time.monotonic() + wait_seconds
    while True:
        present = [data is not None for _, data in registry_files(ROOT, stage, "central")]
        if all(present):
            return
        require(time.monotonic() < deadline, "Central release is not yet fully visible; inspect Portal")
        print("Waiting for Central registry propagation", flush=True)
        time.sleep(POLL_INTERVAL)


def publish(stage, bundle_dir):
    record = verify(ROOT, stage)
    version = record["version"]
    state = probe(ROOT, stage, "central")["state"]
    if state == "complete":
        print("Central already contains the exact complete release; no upload required")
        return
    # Automatic job reruns must never send a second upload if the first outcome
    # was ambiguous. If the preceding deployment completes, a rerun probes and
    # verifies its bytes anonymously instead of resubmitting.
    require(os.environ.get("GITHUB_RUN_ATTEMPT") == "1",
            "Refusing a repeated upload; inspect the original Central deployment")
    directory = external_directory(ROOT, bundle_dir)
    bundle = directory / ("saas-kernel-" + version + "-central.zip")
    require(bundle.is_file() and not bundle.is_symlink() and 0 < bundle.stat().st_size < 1024 ** 3,
            "Expected a valid Central bundle")
    identifier = submit(bundle, version)
    wait_published(identifier, version)
    wait_public(stage)
    print("Central reports publication completed; anonymous proof is still required")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("release_directory", type=Path)
    parser.add_argument("bundle_directory", type=Path)
    args = parser.parse_args()
    try:
        publish(args.release_directory, args.bundle_directory)
    except (ReleaseError, OSError, UnicodeError, ValueError, KeyError, TypeError) as error:
        if isinstance(error, ReleaseError):
            raise SystemExit(str(error)) from None
        raise SystemExit("Central publication failed; inspect the deployment in Portal") from None


if __name__ == "__main__":
    main()
