#!/usr/bin/env python3
"""Central leg of the trusted main workflow. No standalone bundle or manual upload input."""
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import time
from urllib.parse import urlencode
import uuid
import zipfile

from conformance_cases import CASES
from promote import api, github
from qualification import verify_qualification
from release import (ARTIFACTS, GROUP, REGISTRIES, ROOT, MAX_FILE, MAX_METADATA, MAX_SIGNATURE, ReleaseError,
                     digest, external_directory, field, filenames, git, pom, probe, read_file,
                     registry_files, require, unique_object, verify)

REPOSITORY = "gmcnicol/saas-kernel"
SIGNER = "54C48E9BA81FE545D6122FB6B84C400A7E633730"
SUBMIT_STEP = "Submit verified GitHub bytes to Central once"
HOST = "https://central.sonatype.com/api/v1/publisher"
MAX_RESPONSE = 1024 * 1024
WAIT_SECONDS = 45 * 60
POLL_INTERVAL = 15


def auth_header():
    user = os.environ.get("CENTRAL_TOKEN_USERNAME")
    password = os.environ.get("CENTRAL_TOKEN_PASSWORD")
    require(user and user.strip() and password and password.strip(), "Central publishing credentials must be configured")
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
        input=auth_header().encode("ascii"), capture_output=True, env={"PATH": os.environ["PATH"]},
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


def upload(bundle, version):
    name = "saas-kernel-" + version
    body = request(
        "/upload", {"name": name, "publishingType": "AUTOMATIC"}, 201,
        extra=("--form", "bundle=@" + str(bundle) + ";type=application/octet-stream"),
        max_time=300,
    )
    identifier = deployment_id(body.decode("ascii").strip())
    # This is a non-secret identifier needed to recover an interrupted publication.
    print("Central deployment ID: " + identifier, flush=True)
    return identifier


def coordinates(version):
    return sorted(f"pkg:maven/{GROUP}/{artifact}@{version}" for artifact in ARTIFACTS)


def portal_coordinates(urls, version):
    # The status endpoint confirms a deployment. The public POMs prove its coordinates.
    if urls is None or urls == []:
        print("Central returned no package URLs; checking public POMs", flush=True)
        return None
    require(isinstance(urls, list) and all(isinstance(url, str) for url in urls),
            "Invalid Central package URL list")
    require(len(set(urls)) == len(urls), "Duplicate Central package URLs")
    observed = set()
    for url in urls:
        base, separator, query = url.partition("?")
        if separator:
            qualifiers = query.split("&")
            require(len({q.partition('=')[0] for q in qualifiers}) == len(qualifiers)
                    and all(q in {"type=jar", "type=pom", "type=maven-plugin", "classifier=sources",
                                  "classifier=javadoc"} for q in qualifiers), "Unexpected Central package qualifiers")
        observed.add(base)
    expected = coordinates(version)
    missing = sorted(set(expected) - observed)
    extra = len(observed - set(expected))
    require(not missing and not extra, f"Central coordinate mismatch: missing={missing}, unexpected={extra}")
    return sorted(observed)


def wait_published(identifier, version, wait_seconds=WAIT_SECONDS):
    deadline = time.monotonic() + wait_seconds
    while True:
        body = request("/status", {"id": identifier}, 200)
        status = json.loads(body, object_pairs_hook=unique_object)
        require(isinstance(status, dict) and status.get("deploymentId") == identifier,
                "Central deployment identity mismatch")
        state = status.get("deploymentState")
        if state == "PUBLISHED":
            return portal_coordinates(status.get("purls"), version)
        if state == "FAILED":
            raise ReleaseError("Central validation failed; inspect Portal. Do not resubmit this version")
        require(state in {"PENDING", "VALIDATING", "PUBLISHING"},
                "Central deployment did not publish; inspect its Portal validation results")
        print("Central deployment: " + state, flush=True)
        require(time.monotonic() < deadline, "Central publication not yet complete; inspect Portal")
        time.sleep(POLL_INTERVAL)


def wait_public(stage, wait_seconds=300):
    # Central can report PUBLISHED before its consumer-facing CDN serves every
    # file. Retry incomplete sets; a hash mismatch or other error is fatal.
    deadline = time.monotonic() + wait_seconds
    while True:
        complete = True
        published = []
        for name, data in registry_files(ROOT, stage, "central"):
            if data is None:
                complete = False
            elif name.endswith(".pom"):
                node = pom(data)
                published.append(f"pkg:maven/{field(node, 'groupId')}/{field(node, 'artifactId')}@{field(node, 'version')}")
        if complete:
            return sorted(published)
        require(time.monotonic() < deadline, "Central release is not yet fully visible; inspect Portal")
        print("Waiting for Central registry propagation", flush=True)
        time.sleep(POLL_INTERVAL)



def verify_signature(path):
    result = subprocess.run(["gpg", "--batch", "--no-auto-key-retrieve", "--status-fd", "1",
                             "--verify", str(path) + ".asc", str(path)], capture_output=True)
    valid = [line.split() for line in result.stdout.decode("ascii").splitlines()
             if line.startswith("[GNUPG:] VALIDSIG ")]
    require(result.returncode == 0 and len(valid) == 1 and valid[0][-1] == SIGNER,
            "Missing or invalid detached signature from the authorised signer")


def bundle(record, published, output):
    version = record["version"]
    names = filenames(version)
    expected = set(names) | {name + ".asc" for name in names}
    require(len(names) == 12 and set(record["files"]) == set(names), "Unexpected receipt file set")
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
        verify_signature(published / name)
        prefix = GROUP.replace(".", "/") + "/" + artifact + "/" + version + "/"
        payload[prefix + name] = original
        payload[prefix + name + ".asc"] = signature
        for kind in ("md5", "sha1", "sha256", "sha512"):
            # MD5/SHA-1 are Central-required transport sidecars, not trust checks.
            payload[prefix + name + "." + kind] = hashlib.new(kind, original, usedforsecurity=False).hexdigest().encode("ascii")
    require(sum(map(len, payload.values())) < 1024 ** 3, "Central bundle exceeds size limit")
    with zipfile.ZipFile(output, "x", compression=zipfile.ZIP_DEFLATED) as archive:
        for name, data in sorted(payload.items()):
            archive.writestr(zipfile.ZipInfo(name), data, compress_type=zipfile.ZIP_DEFLATED)



def load(path):
    return json.loads(read_file(path, MAX_METADATA), object_pairs_hook=unique_object)


def save(path, data):
    with path.open("x") as stream:
        json.dump(data, stream, sort_keys=True, indent=2)
        stream.write("\n")


def qualified(stage):
    record = verify(ROOT, stage)
    require(os.environ["GITHUB_EVENT_NAME"] == "push" and os.environ["GITHUB_REF"] == "refs/heads/main"
            and os.environ["GITHUB_REPOSITORY"] == REPOSITORY and os.environ["VERSION"] == record["version"]
            and os.environ["GITHUB_WORKFLOW"] == "release"
            and git(ROOT, "rev-parse", os.environ["GITHUB_SHA"] + "^{tree}").decode().strip() == record["tree"],
            "Expected the matching promoted main release")
    evidence = stage.with_name(stage.name + "-qualification")
    receipt = load(evidence / "qualification.json")
    checksum = os.environ["QUALIFICATION"]
    require(receipt["build"]["repository"] == REPOSITORY, "Unexpected qualification origin")
    verify_qualification(evidence, stage, record, receipt["build"], checksum)
    return record, {"version": record["version"], "source": record["sha"], "tree": record["tree"],
                    "qualification": checksum, "build": receipt["build"], "invocation": receipt["invocation"],
                    "main": os.environ["GITHUB_SHA"], "run": int(os.environ["GITHUB_RUN_ID"])}


def check_deployment(checkpoint, identity):
    require(checkpoint["candidate"] == identity, "Central deployment belongs to another release")
    return deployment_id(checkpoint["deployment"])


def recover(work, identity):
    run = identity["run"]
    attempt = int(os.environ["GITHUB_RUN_ATTEMPT"])
    require(run > 0 and attempt > 0, "Invalid release run")
    if attempt == 1:
        return False
    prefix = f"repos/{REPOSITORY}/actions/runs/{run}"
    name = f"central-deployment-{run}"
    items = api(prefix + "/artifacts?per_page=100")
    require(items["total_count"] == len(items["artifacts"]), "Incomplete recovery inventory")
    matches = [item for item in items["artifacts"] if item["name"] == name]
    if matches:
        require(len(matches) == 1 and matches[0]["expired"] is False, "Ambiguous or expired Central evidence")
        previous = work / "previous-deployment"
        github("run", "download", str(run), "--repo", REPOSITORY, "--name", name, "--dir", str(previous))
        checkpoint = load(previous / "deployment.json")
        check_deployment(checkpoint, identity)
        require(0 < checkpoint["attempt"] < attempt, "Unexpected deployment attempt")
        save(work / "deployment.json", checkpoint)
        return True
    # Absence in the CDN or artifact list does not establish that no upload happened.
    for number in range(1, attempt):
        jobs = api(f"{prefix}/attempts/{number}/jobs?per_page=100")
        steps = [step for job in jobs["jobs"] if job["name"] == "publish"
                 for step in job["steps"] if step["name"] == SUBMIT_STEP]
        require(jobs["total_count"] == len(jobs["jobs"]) and len(steps) == 1
                and steps[0]["conclusion"] == "skipped",
                "Central upload may have run. Inspect the original run and Portal; do not resubmit")
    return False


def plan(work, stage, identity):
    resume = recover(work, identity)
    if resume:
        require(probe(ROOT, stage)["state"] == "complete", "Cannot resume without complete GitHub publication")
    else:
        require(probe(ROOT, stage, "central")["state"] == "empty",
                "Existing Central release without a matching deployment record; inspect Portal")
    with open(os.environ["GITHUB_OUTPUT"], "a") as stream:
        stream.write("resume=" + str(resume).lower() + "\n")


def submit(work, stage, record, identity):
    require(not (work / "deployment.json").exists() and not recover(work, identity),
            "Refusing a duplicate deployment")
    check_consumer(work, record, "github")
    output = work / ("saas-kernel-" + record["version"] + "-central.zip")
    bundle(record, work / "published", output)
    require(probe(ROOT, stage, "central")["state"] == "empty", "Central coordinates already present")
    identifier = upload(output, record["version"])
    save(work / "deployment.json", {"candidate": identity, "deployment": identifier,
                                    "attempt": int(os.environ["GITHUB_RUN_ATTEMPT"])})


def confirm(work, stage, identity):
    checkpoint = load(work / "deployment.json")
    identifier = check_deployment(checkpoint, identity)
    version = identity["version"]
    portal = wait_published(identifier, version)
    published = wait_public(stage)
    require(published == coordinates(version) and (portal is None or portal == published),
            "Central public POM coordinates do not match the release")
    save(work / "confirmed.json", {"deployment": identifier, "coordinates": published})


def consumer_cases(evidence):
    cases = {}
    for name, case in (("adoption", "adoption"), ("remodelled", "remodelled"), ("bypass", "project"),
                       ("omitted", "project-omitted"), ("disabled", "project-false")):
        status, rule, count = CASES[case]
        names = read_file(evidence / case / "cases.txt", MAX_METADATA).splitlines()
        cases[name] = {"status": status, "rule": rule, "exit": int(bool(rule)), "tests": count,
                       "tests_sha256": digest(b"\n".join(sorted(names)) + b"\n")}
    return cases


def check_consumer(work, record, registry):
    directory = "registry-consumer" if registry == "github" else "central-consumer"
    proof = load(work / directory / "proof.json")
    require(proof == {"registry": registry, "version": record["version"], "files": record["files"],
                      "source": record["sha"], "tree": record["tree"],
                      "cases": consumer_cases(work / "kernel-release-qualification")},
            "Stale or mismatched consumer proof")
    return proof


def finish(work, record, identity):
    checkpoint = load(work / "deployment.json")
    identifier = check_deployment(checkpoint, identity)
    confirmation = load(work / "confirmed.json")
    require(confirmation == {"deployment": identifier, "coordinates": coordinates(record["version"])},
            "Mismatched Central confirmation")
    consumers = {registry: check_consumer(work, record, registry) for registry in REGISTRIES}
    signatures = {}
    for directory in ("published", "central-published"):
        for name, expected in record["files"].items():
            path = work / directory / name
            require(digest(read_file(path)) == expected, "Published original changed")
            verify_signature(path)
            signature = digest(read_file(Path(str(path) + ".asc"), MAX_SIGNATURE))
            require(signatures.setdefault(name, signature) == signature, "Registry signatures differ")
    save(work / "publication.json", {"schema": 1, **checkpoint, "coordinates": confirmation["coordinates"],
                                     "registries": REGISTRIES,
                                     "files": record["files"], "native": record["native"], "signer": SIGNER,
                                     "signatures": signatures, "consumers": consumers})


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("step", choices=("plan", "submit", "confirm", "finish"))
    args = parser.parse_args()
    work = external_directory(ROOT, os.environ["RUNNER_TEMP"])
    stage = work / "kernel-release"
    record, identity = qualified(stage)
    if args.step == "plan":
        plan(work, stage, identity)
    elif args.step == "submit":
        submit(work, stage, record, identity)
    elif args.step == "confirm":
        confirm(work, stage, identity)
    else:
        finish(work, record, identity)


if __name__ == "__main__":
    try:
        main()
    except ReleaseError as error:
        raise SystemExit(str(error)) from None
    except (OSError, ValueError, TypeError, KeyError, zipfile.BadZipFile):
        raise SystemExit("Invalid release inputs or Central response; inspect run and Portal before retry") from None
