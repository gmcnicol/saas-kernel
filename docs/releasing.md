# Kernel releases

**0.4.0:** Following [#108](https://github.com/gmcnicol/saas-kernel/issues/108), Gareth McNicol [authorised publication on merge after fresh qualification](https://github.com/gmcnicol/saas-kernel/pull/109#issuecomment-8260315045). Only merge the revision whose full PR build succeeded. Publication does not change downstream CI or unblock KIT #331.

## Publication contract

**0.4.1** supersedes the incomplete [0.4.0 release run](https://github.com/gmcnicol/saas-kernel/actions/runs/53009118994). Both registries serve 0.4.0, but Portal confirmation stopped the workflow before the signed GitHub Release. Leave those immutable packages and their tag in place. Use 0.4.1 only after verification and publication of the signed receipts.

The same signed files must be verified on both registries:

- Maven Central: `https://repo.maven.apache.org/maven2` (anonymous).
- GitHub Packages: `https://maven.pkg.github.com/gmcnicol/saas-kernel` (authenticated). Historical releases, including the 0.4.1 compatibility baseline, remain there under their original terms.

There is no intervening release. See [distribution notices](../THIRD-PARTY-NOTICES.md) for the scope of MIT and separately licensed material.

From **0.4.0**, [ADR 0006](adr/0006-test-only-acceptance-library.md) permits exactly three coordinates at one version:

```text
io.github.gmcnicol:saas-kernel:<version>
io.github.gmcnicol:saas-kernel-taxi-generator:<version>
io.github.gmcnicol:saas-kernel-acceptance-contract:<version>
```

The Java 25 acceptance contracts and JUnit Platform listener are **test scope only** for opted-in Applications. The Java 21 Taxi plugin provides both goals. Ordinary consumers still use just the runtime and generator. Earlier releases retain their two-coordinate, eight-file receipts and original adoption properties; a candidate from 0.4.0 onwards missing the third coordinate is incomplete, not a legacy release.

Each coordinate includes its main JAR, sources JAR, Javadoc JAR, flattened consumer POM, and detached OpenPGP signatures. The parent reactor, example Applications and prototypes are not published. There is no separate native coordinate: the runtime embeds the prepared library, ABI/build metadata, Cargo.lock, and committed Cedar patch. The original SDK remains a normal transitive dependency for the declared fallback route.

Do not publish fresh local SNAPSHOTs, replace released bytes, or infer availability from a tag alone. The Central Publisher API receives a repository-layout ZIP, not a new Maven build. Never use the retired OSSRH endpoints.

## Version and review policy

The first release is **0.2.0**, matching the existing 0.2.0-SNAPSHOT development line without claiming 1.0 stability.

Before 1.0, patches preserve backwards compatibility; minor versions may add capabilities or explicitly document breaking changes. At 1.0 and later, incompatible changes require a major release. Keep all released modules at the same canonical, non-SNAPSHOT version.

A production/tooling change must include an explicit version increment in the reviewed PR. Update the root POM, owned parent references (including non-reactor prototypes), Application version properties, and the development classpath version fallback together. Add `docs/releases/<version>.md`, including any break and known limitation. Documentation-only changes may keep the version and do not publish. CI rejects reused/decreasing versions and inconsistent module versions. Binary compatibility is checked against the last completed GitHub Release's runtime, independently of the base POM's version-ordering check; an explicitly reviewed pre-1.0 minor or stable major change may permit a break, which still needs release-note explanation.

The reconciled source, previous review evidence, and the explicit **0.2.0 protected-read latency exception** are in [trusted-main-baseline.md](trusted-main-baseline.md). That exception does not turn a failed latency gate green or waive functional, security/public-contract, native, integrity, signing, or clean-consumer checks.

## Authorisation and credentials

The Design Authority controls release through the decision to merge the version change. PR and main use the same version rules. The main workflow promotes only the exact tested tree from a successful pre-merge build. Neither a technical recommendation on an earlier tree nor an engineering fixture approval is release authority.

Only the trusted main job uses `CENTRAL_TOKEN_USERNAME` and `CENTRAL_TOKEN_PASSWORD` (publisher token for the verified `io.github.gmcnicol` namespace), `MAVEN_GPG_PRIVATE_KEY` and `MAVEN_GPG_PASSPHRASE`. GitHub provides the repository token for GitHub Packages and release metadata. Check **names only** in Actions settings. Missing credentials or a different signing fingerprint stop the job before tag reservation. Do not attach values to issues or logs. The public key is already published; no keyserver upload is needed. PR builds use read-only permissions, including read access to the published compatibility baseline. They do not import release secrets.

## Main-merge pipeline

Build once before merge, test that output, then promote it unchanged. `.github/workflows/build.yml` builds PR candidates; `.github/workflows/release.yml` publishes a version-changing **push to `main`** without building the producer again. Forks and non-main branches never receive signing material or package-write permission.

1. Run the standard-library release/promotion tests and validate the version decision against the PR's exact base SHA.
2. Run **one `clean install`** on Java 25.0.4. Maven includes `verify` before installation: native tests, public contracts, both Applications and the isolated generated-binding consumer execute before the build succeeds. Installation copies those exact artifacts into the job's Maven repository; it is not a second build.
3. Check distributable files, JAR checksums, flattened POMs, Java 21 generator and Java 25 contract bytecode, and the absence of test libraries in packaged Applications. Then compare the tested runtime against the last completed GitHub Release. Missing/authentication/server failures retain their existing fail-closed behavior; an abandoned partial version is not the baseline.
4. Build the CRM/Ledgerling acceptance-fixture images in the **same job**, using `spring-boot:build-image-no-fork` and the existing executable JARs. Hash the JARs before/after and fail if either changes. These images are packaging checks, not deployed Kernel products. No second reactor install, compilation or package lifecycle runs.
5. Stage exactly twelve Maven files plus `release.json` (schema 1, original build commit/tree, hashes and native provenance), `kernel-adoption.properties` and `SHA256SUMS`. The checksums cover the twelve originals and both manifests. Staging and verification check embedded coordinates, bytecode, both plugin goals, the listener, same-version dependencies and isolation of the runtime and plugin from the contracts, JUnit and AssertJ. Run [external qualification](#external-qualification) **before** retaining the original `kernel-release-<build-sha>-<run-attempt>` bundle. Never add evidence to these fifteen files.
6. On main, `scripts/release.py check-version "$BASE_SHA" --for-publication` runs before the write-enabled job. `scripts/promote.py` requires the matching merged same-repository PR and a successful `build.yml` PR run completed before merge. Select only that successful attempt's unexpired release and qualification artifacts. Missing, failed, foreign, forked, late, expired or ambiguous candidates stop publication; main does not fall back to rebuilding.
7. Download outside the checkout, fetch the exact tested commit, and require its Git tree to equal merged main's tree. Only then check out that tested commit and run the existing strict receipt/payload/native verification. A merge commit may have a different SHA, but no source-file difference is allowed. Revalidate the separate qualification against that checkout, bundle and PR run before passing any outputs to the publisher. On refusal restore the main checkout. The original receipt and bytes are not rewritten. **The release tag and signed source/adoption identity point to the actual tested build commit**, not a newly built main commit.
8. Recheck the three flattened POMs and nine archives with `scripts/check_distribution.py`. Check credentials and import only the authorised signer in an isolated keyring. Check both registries and the existing tag before writes. Reserve only an absent tag for the tested build SHA. For an empty GitHub registry use Maven GPG `sign-and-deploy-file` on copies of the verified originals. Never invoke a producer lifecycle. Reuse a complete matching registry only with its original tag.
9. Download all twelve GitHub originals and twelve detached signatures independently. Verify exact bytes, SHA-1 sidecars (and MD5 when served) and the authorised signer. Run the [consumer proof](#consumer-configuration). Construct the Central ZIP **only** from those verified downloads: twelve originals, twelve signatures, and MD5, SHA-1, SHA-256 and SHA-512 sidecars for each original, 72 entries. MD5 and SHA-1 are transport requirements, not the trust anchor.
10. The [Portal Publisher API](https://central.sonatype.org/publish/publish-portal-api/) receives a single multipart `POST /api/v1/publisher/upload` with `publishingType=AUTOMATIC`. There is no validation-only upload. The run prints the non-secret ID and retains `central-deployment-<release-run-id>/deployment.json` before waiting. Monitor that ID on the Portal Deployments page. Poll `POST /api/v1/publisher/status?id=…` every 15 seconds for up to 45 minutes. Require the same ID and `PUBLISHED`. Cross-check any non-empty package URL list against the three Maven coordinates, allowing file qualifiers. Allow up to five more minutes for public propagation; only missing files are retriable. Read the exact group, artifact and version from all three public POMs matched byte-for-byte to the qualified stage. Record those coordinates even if the Portal omits its list.
11. Download again from public Central, check all twelve originals against the qualified stage, verify [required checksums](https://central.sonatype.org/publish/requirements/) and detached signatures, then run a separate anonymous consumer. Both sets of signatures must match. The stage checks bind the exact POMs, class levels, library isolation and native provenance; byte comparison carries those checks through both registries.
12. Only after both consumer proofs match the qualified inventories, retain `publication.json` with the registry URLs, deployment ID, build/run identity, qualification hash, original and signature digests, native provenance and consumer evidence. Sign it alongside the original release manifest, adoption properties and checksums. Create a GitHub draft, download and verify all nine assets (four documents and signatures plus public key), then publish it. Remove the ephemeral signing keyring even on failure.

The native route requires Linux x86_64/glibc >=2.36; the publication job uses Ubuntu 24.04. A passing Linux consumer does not certify other operating systems or hard native preemption. Producer test reports have one-day Actions retention. The exact tested build payload and sanitised qualification evidence have 30-day retention. Published receipts and Maven artifacts persist independently. Do not delete failed workflow runs or failed local measurement evidence.

## External qualification

This is a non-publishing **Kernel release** requirement for the three-coordinate format, not a mandatory Application check. In `build.yml` the producer installs and stages once, chooses a fresh invocation UUID and saves a run-and-attempt-specific offline seed without Kernel artifacts. Five runners independently verify the same stage before and after executing their assigned cases. The controls runner keeps adoption, packaging and identity probes, and both incremental reruns together. The projects runner keeps projector comparisons with their controls. The other runners cover workflows, operations and disclosure. Each uses at most three concurrent Maven processes.

Each runner emits only validated case evidence, `results.json` and a non-promotable `part.json`. The required `test` job checks the exact partitions, build, invocation, stage, case inventory and every file digest. It then reconciles all 65 outcomes together, including cross-runner test names and unique run IDs. Only this job uploads the promotable bundle and qualification receipt. A cache miss or missing partition fails the run. Rerun the whole workflow, not individual jobs: prior attempts cannot supply inputs.

For a single-machine run, `scripts/qualification.py` chooses its own UUID and invokes:

```sh
python3 scripts/test-conformance.py --repository "$HOME/.m2/repository" \
  --invoker-repository taxi-generator/target/local-repository \
  --stage "$RUNNER_TEMP/kernel-release" --output "$fresh_path" --invocation "$uuid"
```

Use the same two repository arguments with `scripts/qualification.py` after a clean install with Invoker enabled. Standalone adoption resolves Spring Boot's Kotlin dependencies in Invoker's private repository, not necessarily in the reactor repository. The offline harness copies missing third-party JARs and POMs from that build's Invoker repository into the fresh seed. It rejects conflicting bytes and excludes the entire Kernel group from both inputs. It does not write to either input. Only omit the second argument if the first seed already contains all standalone dependencies. No reactor output, cached Kernel installation, or downloaded candidate-selected pin replaces the verified stage. The reviewed matrix in `scripts/conformance_cases.py` defines the required cases, exits, passing test counts and diagnostic fragments. These include ordinary adoption without the test library, incremental disablement, enabled positives, separate Project and history bypasses with omitted/false controls, CRM's expected SK002/SK003, and the [rule regressions](conformance.md). A negative must fail as expected; an unrelated non-zero Maven exit is not evidence.

The [packaging and identity probes](conformance.md) share only their named control's current generation and tests. In `results.json` schema 2 they carry `control`, that control's run ID, `exit: null` and zero additional tests. Each probe has a distinct rejection report and `probe.json` binding its name and either the original and mutated JAR digests or the three expected producer pins. A pin probe must reject the selected producer, show the wrong expected hash and report the actual staged hash. There is no separate process exit or duplicated test list. A missing probe, unexpected pass, reused mutation, wrong control, unrelated failure or changed original prevents qualification.

Only after a successful harness exit and a second identical stage verification does the wrapper reconcile `results.json`, case exit codes, passing case lists and current `result.properties` files. It checks unique lifecycle runs, module, rule version, status, observed producer hashes, expected diagnostics and absence of stale verdicts. Pre-verifier rejections require the expected failed-proof detail instead of a fabricated verdict. `qualification.json` binds the SHA-256 of `SHA256SUMS`, tested commit and tree, invocation, repository, PR head, run ID/attempt and evidence hashes. The separate `kernel-qualification-<build-sha>-<run-attempt>-<receipt-sha256>` artifact contains these two JSON files and only per-case `exit-code`, `cases.txt`, `result.properties`, `probe.json` and safe `fixture.patch` where applicable, plus the exact synthetic profile and approval pair for each distinct review and the pinned synthetic V1 snapshot for `multi-workflow`. The Application admission check is separate and never consumes a release fixture verdict. No external Maven logs or raw test XML. Both payload and separate review evidence are retained for 30 days. An expired payload still prevents promotion.

On failure, inspect the qualification step and the seven-day `failed-consumers-<shard>-<build-sha>-<attempt>/failure.json` (omit `<shard>-` for an aggregation failure). It records phase, invocation, case, expected and observed outcome, recognised rules and bounded failure signals where available. An offline dependency miss, native failure or unrelated test error is not a rule rejection. Raw output remains temporary. This diagnostic is not a qualification receipt. No failed job can supply a trusted promotion input.

The trust boundary is the reviewed same-tree workflow, harness and matrix, the GitHub run/attempt and immutable artifact metadata, not a self-signed claim, a count or a green CI badge. Main recomputes the expected qualification from the evidence and verified payload; it never reruns the producer or consumer to fill gaps. The later registry consumer is a separate confirmation. Local runs have no PR build identity and cannot be promoted.

## Signing and recovery

The initial public key is committed at `.github/release-key.asc`; its pinned fingerprint is:

```text
54C48E9BA81FE545D6122FB6B84C400A7E633730
```

The encrypted private key and passphrase are separate repository Actions secrets, `MAVEN_GPG_PRIVATE_KEY` and `MAVEN_GPG_PASSPHRASE`. Only the trusted main publisher references them. The operator keeps an owner-only encrypted export, passphrase, fingerprint, and automatic revocation certificate under `~/.config/saas-kernel/release-signing/`; none is a repository/build artifact. The key expires after one year and must be rotated before expiry. Keep earlier public keys with their immutable release/tag assets when rotating.

Published coordinates are immutable. The preflight refuses different bytes or a partially populated version. If one module or sidecar was published before a failure, retain the failed run and source tag, retire that version, and make a reviewed patch-version release; never delete/redeploy it to repair bytes.

### Partial publication and recovery

Two registries cannot commit atomically. Never delete, replace, force a tag, use `--clobber`, or upload a ZIP by hand. Preserve the failed run. Resolve each failure before rerunning the failed publisher job of **the same main workflow run**. Do not launch a new publication or recreate an expired qualification.

| Observation | Action |
|---|---|
| Wrong key, missing credentials or missing prerequisites | Stop. Have the authorised maintainer check configuration and original evidence. No request for secret values. |
| GitHub empty, or GitHub complete and Central not submitted | Recheck tag and both registries. A rerun may submit only if every earlier attempt proves the submission step was skipped. Complete GitHub bytes are verified again, not redeployed. |
| Upload interrupted or no durable ID after the submission step ran | Stop. Correlate run, printed ID if present, deployment name, time and coordinates in the Portal. Absence from the CDN proves nothing. No automatic resubmission. Escalate to Sonatype and DA if the exact deployment cannot be established. |
| Durable ID, validation pending, status timeout or delayed propagation | Check Portal status. A rerun downloads the unique original checkpoint, verifies run, attempt, main, build and receipt, and resumes polling that ID only. An expired, ambiguous or mismatched checkpoint stops the job. |
| Validation failed, unexpected coordinates, different bytes, bad signatures or a partial immutable registry | Stop and preserve diagnostics. Resolve propagation versus permanent failure with the operator. For permanently incomplete or conflicting bytes retire the version; obtain review of a new version rather than overwriting either registry. |
| Failed consumer or interrupted metadata | No completed release. Reverify both registries and rerun both consumers. An intact matching draft can finish without rewriting files. For missing or different assets, stop and reconcile the draft against the retained signed evidence under separate authority. Never modify a published release to disguise a failure. |

A release simulation uses the published IETF Alice interoperability test vector and synthetic data only; `python3 -m unittest discover -s scripts/tests` never needs a production signing key or a Portal deployment. These checks do not prove public availability.

If qualification fails before merge, correct the issue and rerun the PR build with fresh directories. Never reuse an old result. If either artifact is missing or expired on main, stop and return to review; do not manufacture a replacement receipt or promote a post-merge rebuild. A failed publisher may be rerun on a fresh runner **only using both original pre-merge Actions artifacts** when the registry is still empty or already contains all matching originals/signatures. Rerun the failed publisher job, not the successful build: a rebuilt archive is not assumed byte-identical. Existing matching tags may be reused, never moved. Authentication/server errors are not treated as absence. If GitHub Release asset upload fails after registry verification, inspect the existing release and recover missing metadata assets without clobbering existing files; a published release must not be silently rewritten. Do not interpret a failed publisher as a complete release.

## Deprecation and withdrawal

If a complete release is defective, withdraw it by an explicit notice rather than replacing or deleting its Maven bytes. Add a prominent withdrawal notice to its GitHub Release and current adoption documentation, naming the affected exact version, impact, issue, and replacement version when available. Preserve its original tag, receipts, signatures, and failed-run evidence. Notify known consumers through their issue trackers; for Kit, track and verify the exact replacement adoption separately. Publish a reviewed compatible patch (or an explicitly documented minor/major break) and give exact-version upgrade guidance. A withdrawn complete release remains part of compatibility history; it must not make an ordinary patch silently skip compatibility checks.

GitHub Maven has no routine automated yank operation in this pipeline. A security takedown or actual package deletion needs a separate explicit owner decision, coordinated disclosure, and retained evidence. Revoke/rotate the signing key only if the key itself is compromised; withdrawing an Application/runtime defect does not invalidate unrelated signed releases.

## Consumer configuration

### Anonymous Maven Central

After the completed release and both receipts are available, remove the GitHub repository and plugin repository entries for these coordinates. No settings, token, local install or native build is needed. Use Java 25 and the [supported native platform](platform-compatibility.md). Add the following to the appropriate sections of an Application POM:

```xml
<properties><kernel.version>0.4.1</kernel.version></properties>
<dependencies>
  <dependency>
    <groupId>io.github.gmcnicol</groupId>
    <artifactId>saas-kernel</artifactId>
    <version>${kernel.version}</version>
  </dependency>
</dependencies>
<build><plugins><plugin>
  <groupId>io.github.gmcnicol</groupId>
  <artifactId>saas-kernel-taxi-generator</artifactId>
  <version>${kernel.version}</version>
  <configuration>
    <sourceDirectory>${project.basedir}/src/main/resources/semantic-pack</sourceDirectory>
    <basePackage>example.bindings</basePackage>
  </configuration>
  <executions><execution><goals><goal>generate</goal></goals></execution></executions>
</plugin></plugins></build>
```

The release job runs `scripts/verify-published-consumer.py STAGE NEW_DIRECTORY --registry central` with empty global and user Maven settings, no inherited credentials and fresh local repositories. Omit `--registry central` for the separate GitHub proof. Each verifies the resolver origin and JAR/POM hashes, runs ordinary generation and packaged native startup without the acceptance library, then proves opted-in success, the SK002 bypass refusal, and omitted/false controls. The three variations run offline against the freshly resolved contract consumer. Consumer builds never rebuild the producers.

### Authenticated GitHub Packages

GitHub's Maven registry requires authentication even for public packages. A developer uses a read-only classic PAT with `read:packages` and any repository/organisation access required by GitHub. GitHub Actions consumers should use their own `GITHUB_TOKEN` with `packages: read`; verify access from the consuming repository rather than assuming cross-repository access. No native compilation or producer checkout belongs in a normal consumer build.

Configure dependency and plugin resolution:

```xml
<repositories><repository>
  <id>github</id>
  <url>https://maven.pkg.github.com/gmcnicol/saas-kernel</url>
  <snapshots><enabled>false</enabled></snapshots>
</repository></repositories>
<pluginRepositories><pluginRepository>
  <id>github</id>
  <url>https://maven.pkg.github.com/gmcnicol/saas-kernel</url>
  <snapshots><enabled>false</enabled></snapshots>
</pluginRepository></pluginRepositories>
```

Use credentials in private Maven settings, never the POM:

```xml
<servers><server>
  <id>github</id>
  <username>${env.GITHUB_ACTOR}</username>
  <password>${env.GITHUB_TOKEN}</password>
</server></servers>
```

Choose one completed release for the runtime and generator. `0.3.3` does not provide conformance. Do not use the incomplete `0.4.0` release as an adoption baseline. Cedar advisory boundary fixes require 0.3.1 or later; the earlier 0.2.x/0.3.0 coordinates retain the affected SDK and must not be treated as patched. `actions/setup-java` can create that server entry with `server-id: github`; provide `GITHUB_TOKEN` through the environment of the consuming Maven step and grant only `contents: read`/`packages: read`. The published consumer POMs have no unresolved reactor parent or unpublished production dependency.

Before adoption, verify the release's source tag, public signing-key fingerprint, detached signatures, JAR hashes, and `kernel-adoption.properties`. Regenerate bindings with the same-version plugin and check the packaged native/patch/lock identities, not just a declared property. `scripts/verify-published-consumer.py` is the release pipeline's empty-repository proof; ordinary consumers do not run the producer native build or use its private staging files.

### Opting in, upgrading and rolling back

For a completed 0.4.1 or later release, add the following dependency with the **same** `kernel.version` as the runtime and plugin, then [bind both goals and wire the test JVM](taxi-generator.md#opt-in-application-conformance):

```xml
<dependency>
  <groupId>io.github.gmcnicol</groupId>
  <artifactId>saas-kernel-acceptance-contract</artifactId>
  <version>${kernel.version}</version>
  <scope>test</scope>
</dependency>
```

After independently verifying the signed release, map `runtime.sha256`, `generator.sha256` and `acceptance-contract.sha256` from `kernel-adoption.properties` to `saas-kernel`, `saas-kernel-taxi-generator` and `saas-kernel-acceptance-contract` respectively in a trusted, external `key=value` properties file. Check each against `release.json`. Upgrade all three coordinates and pins together. Run `mvn verify -Dkernel.conformance=true -Dkernel.conformance.identities=/absolute/path/to/identities.properties`. This is opt-in; no downstream CI change is required.

Omit the flag or set it to `false` to stop checking. For rollback, remove the `conformance` execution, listener wiring, test dependency and dependent adapters; restore the previous matching runtime and generator, configuration and pins. Do not mix releases or overwrite published bytes.

## Useful local verification

```sh
# Disposable clean checkout, Java 25, exact PR base SHA in BASE_SHA.
export PYTHONDONTWRITEBYTECODE=1
python3 -m unittest discover -s scripts/tests
python3 scripts/release.py check-version "$BASE_SHA"
./mvnw --batch-mode --no-transfer-progress clean install
work=$(mktemp -d)
python3 scripts/release.py stage "$work/kernel-release"
python3 scripts/check_distribution.py "$work/kernel-release"
python3 scripts/qualification.py --repository "$HOME/.m2/repository" \
  --invoker-repository taxi-generator/target/local-repository \
  --stage "$work/kernel-release" --output "$work/kernel-qualification"
python3 scripts/release.py verify "$work/kernel-release"
```

For the separate [offline consumer regression](conformance.md#run-the-controls), use `python3 scripts/test-conformance.py --repository "$HOME/.m2/repository" --output /tmp/kernel-evidence` after the build with the third-party cache populated. Its unsigned local inputs are engineering evidence only, not proof of a published release.

These are verification/staging commands, not publication or production deployment. Kernel publication does not update any Application until its separate consumer adoption is verified and merged.
