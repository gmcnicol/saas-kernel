# Reproduce Application conformance checks

Use the [one-time Maven wiring](taxi-generator.md#opt-in-application-conformance). A configured Application opts in with `mvn verify -Dkernel.conformance=true`. The goal checks that module, not every deployment or dependency. Do not treat `package`, a disabled invocation, a project without Kernel tooling, a partial Maven log or a previous result as a pass. Only a successful enabled `verify` that ran both goals establishes a verdict.

## Run the controls

Use JDK 25, the Maven wrapper, Docker with PostgreSQL 18, and the [normal native build environment](getting-started.md). The generator targets Java 21. Start with a clean checkout. The following commands never publish:

```sh
# Positive reactor control. Include producers so their local identity is available.
./mvnw -pl applications/ledgerling -am -Dinvoker.skip=true -Dkernel.conformance=true verify

# Negative comparison: ordinary tests pass, but the build must reject direct writes and raw output.
./mvnw -pl applications/keep-in-touch-crm -am -Dinvoker.skip=true -Dkernel.conformance=true verify

# Standalone regression, using the local producer JARs and flattened POMs from the build above.
python3 scripts/test-conformance.py --repository "$HOME/.m2/repository" --output /tmp/kernel-evidence
```

The last command needs a populated third-party cache and a cached Maven distribution. It copies third-party dependencies into a temporary repository, excludes `io.github.gmcnicol`, stages only the three matching producer JARs and consumer POMs, and runs Maven offline outside the reactor. Each case gets pristine sources and outputs. The test asserts Maven exit status, goal execution, diagnostics, successful workflow tests, suite counts and the absence of test libraries in the executable JAR. The temporary repository is removed; the printed evidence directory retains `SHA256SUMS`, commands, POMs, test counts, logs and verdicts. Treat complete Maven logs as local test data, not public reports.

The independent fixtures add an HTTP operation and a single direct JDBC insert for either a Project or a shared history payload. They don't depend on production source, credentials, policy or databases. The insert need not run: the regression is that an additional compiled path leaves ordinary tests green. The [remodelled counterpart](../scripts/conformance/project-workflow.java.inc) exercises Project approval and delivery through generated Actions, exclusive Event projectors and Application-owned shared history with reference-only Kernel receipts. The two bypasses are applied separately to that working fixture. The presentation control changes only rendered wording. Neither the generator nor the checks know these product names.

## Rule and test matrix

| Rule | Positive control | Rejection or missing proof | Executable evidence |
| --- | --- | --- | --- |
| SK001 | Bound Event projector through Kernel | Direct callback, escaped implementation or wrong transition | [Operation checks](../taxi-generator/src/test/java/io/github/gmcnicol/taxi/OperationChecksTests.java), [worker contract](../acceptance-contract/src/main/java/io/github/gmcnicol/kernel/contract/TypedKernelBehaviourContract.java) |
| SK002 | Exclusive helper; paired candidate save/discard | Added Project or shared history insert, second helper caller, adjacent write or default seeding | [Standalone pairs](../scripts/test-conformance.py), [helper regression](../taxi-generator/src/test/java/io/github/gmcnicol/taxi/ConformanceTests.java) |
| SK003 | Evaluation-only load, authorised formatter and fenced send | Raw output, hidden count, additional destination or changed source | [Release checks](../taxi-generator/src/test/java/io/github/gmcnicol/taxi/OperationChecksTests.java), [disclosure contract](../acceptance-contract/src/main/java/io/github/gmcnicol/kernel/contract/AuthorisedDisclosureContract.java) |
| SK004 | Display a supplied Action Offer | Missing slot, wrong binding or independent eligibility | [Operation checks](../taxi-generator/src/test/java/io/github/gmcnicol/taxi/OperationChecksTests.java), [authority contract](../acceptance-contract/src/main/java/io/github/gmcnicol/kernel/contract/EffectiveCapabilityContract.java) |
| SK005 | One pending/applied owner and reference-only evidence | Trigger copies a domain value into parallel history | [Storage contract](../acceptance-contract/src/main/java/io/github/gmcnicol/kernel/contract/StorageLifecycleContract.java) |
| SK006 | Traceable Spring registration, helpers and method references | Conditional replacement, unknown dispatch or concealed job write | [Inventory tests](../taxi-generator/src/test/java/io/github/gmcnicol/taxi/OperationChecksTests.java) |
| SK007 | Migrated PostgreSQL, upgrades from V1–V3, applied history extract and deletion | Unknown table, trigger, view, grant, routine, role or missing predecessor proof | [Storage contract](../acceptance-contract/src/main/java/io/github/gmcnicol/kernel/contract/StorageLifecycleContract.java), [catalogue comparison](../acceptance-contract/src/main/java/io/github/gmcnicol/kernel/contract/StorageSchema.java) |
| SK008 | Same-version producer bytes, plain or executable JAR | Wrong producer digest or changed, added or missing class/resource with intact index | [Packaging tests](../taxi-generator/src/test/java/io/github/gmcnicol/taxi/PackageCheckTests.java), [staged consumer](../scripts/test-conformance.py) |
| SK009 | Required inherited and dynamic cases from this invocation; HTTP success and denial | Missing binding, skipped tests, changed inputs, partial, copied, reordered or duplicate cases | [Proof tests](../taxi-generator/src/test/java/io/github/gmcnicol/taxi/ContractProofTests.java), [HTTP contract](../acceptance-contract/src/main/java/io/github/gmcnicol/kernel/contract/HttpRouteContract.java), [Application adapter](../applications/ledgerling/src/test/java/io/github/gmcnicol/ledgerling/ApplicationBootTests.java) |

## Read a failure

At generation, missing or misplaced goal bindings stop the build before verification. Ordinary compile, dependency, test and migration failures can also stop Maven before it reaches the goal. At verification, inspect `target/kernel-conformance/result.properties` (format 1) in the **failing module**. The module/run, rule version, input hashes and diagnostic identify the scope. No SQL argument values, submitted forms or provider data are required. Restore the matching input or change the reported operation; never copy a report, suppress an adapter or add a package exemption. Rerun `clean verify` with the flag. A previous result is not an input to the next build.

`operation.N` records the compiled site, caller path, read/write effect, recognised relation and inferred roles. `finding.N` records the failed rule and detail. These contain code and schema identifiers, not fetched rows. The aggregate `diagnostic` also appears on the Maven console. On success, `verified-case.N` lists each verified suite and method or dynamic child. `verified-route.N.request` and `verified-route.N.handler` identify each protected request and the matching live handler. Generation clears the previous result even on an incremental build with checks disabled.

The test library supplies a JUnit Platform listener. Run serial Jupiter with standard Maven output directories, unmodified Surefire/Failsafe XML names and one execution of each suite. The listener records digests under `target/kernel-conformance/proof/<run>/`. The plugin derives inherited tests and individual dynamic children from the resolved test library and compiled implementations. It compares the ordered outcomes with the listener digests and report metadata for this module, test tree, Application and run. This detects stale or substituted evidence, not forgery by a hostile build or test JVM.

## Narrow technical operations

No file is required for the example Applications. For a separately reviewed technical write, a trusted runner may set `KERNEL_CONFORMANCE_OPERATIONS` to an external file with one exact entry per operation:

```text
v1|LEASE|example.Worker.run()V|queue|<64 lowercase SHA-256 hex digits of Worker.class>
```

The method includes its JVM descriptor. Only the [recognised statement shapes](../taxi-generator/src/main/java/io/github/gmcnicol/taxi/Persistence.java) for a worker lease or a projector's `OUTBOX_REFERENCE` are eligible. [Role checks](../taxi-generator/src/main/java/io/github/gmcnicol/taxi/WriteChecks.java) still apply. A duplicate, unused, changed or mismatched review fails. Storage proof remains required. The runner must control the file independently of the candidate. The report records its digest; the file cannot waive an invariant or approve arbitrary SQL. Review owner, purpose, lifecycle and review expiry separately.

## Boundaries for review

- The Java adapter analyses compiled Application classes, not arbitrary third-party internals, native code or live production registrations. It recognises Spring mappings, common jobs, JDBC and selected Spring Data/JPA operations. The adapter rejects recognised dynamic registration, unresolved protected dispatch, unsupported SQL functions and unverified managed-entity mutations. It checks selected fields, mutable containers, formatters and common output destinations. Unrecognised mechanisms and business meaning still require independent review. This is not general Java, SQL or information-flow verification.
- HTTP proof uses direct, unambiguous method mappings and local HTTP requests. The shared probe checks denial without credentials, cross-tenant denial, a different actor on mutations and authenticated success against the Application port. It compares live MVC handler names, descriptors, verbs and patterns before and after the probes. The verifier also compares the recorded registry to compiled mappings. The Application adapter supplies distinct test identities, the live registry and assertions about persisted effects. It is not proof of every possible principal, alternate security configuration or combined mapping. Workflows use [worker](../acceptance-contract/src/main/java/io/github/gmcnicol/kernel/contract/TypedKernelBehaviourContract.java) and [exact execution](../acceptance-contract/src/main/java/io/github/gmcnicol/kernel/contract/ExactIntentExecutionContract.java) contracts; these cannot establish semantic equivalence between arbitrary routes.
- Storage tests support the examples' versioned Flyway migrations, PostgreSQL catalogue and promotion-in-place workflow. They test canary values, history extraction and erasure at storage level, not arbitrary encodings, external copies, old binaries or product export endpoints. Review migration checksums, ownership and predecessor coverage when the storage model changes.
- Development uses active reactor artefacts. Outside the reactor, supply `-Dkernel.conformance.identities=/absolute/path` with the trusted SHA-256 of each JAR keyed by `saas-kernel`, `saas-kernel-taxi-generator` and `saas-kernel-acceptance-contract`. Keep this file independent of the candidate. The local harness computes pins from staged inputs for reproducibility, not provenance. A digest is not a signature.
- [ADR 0006](adr/0006-test-only-acceptance-library.md) approves the same-version test coordinate from 0.4.0. A verified release is distinct from local staging. Neither automatic rollout nor downstream remediation is implied.
