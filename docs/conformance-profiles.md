# Conformance profiles

[ADR 0007](adr/0007-independent-conformance-profiles.md) is accepted for architecture only. A profile is an expectation, not an implementation, a second semantic model or evidence of a pass. The examples under [qualification/profiles](../qualification/profiles/) are **synthetic review fixtures only**. They are outside all three Maven artefacts. No Design Authority approval is represented by those files or a green fixture run.

## Operator procedure

1. The Application proposes an immutable directory for each profile version. Include its generated Semantic Index, policy and migration sources for review **separately** from the two-file directory. Identify affected entry points, ownership, historical references, storage lifecycle and external obligations. Review the actual schema, handlers, SQL effects, policies, expected outputs and synthetic inputs, not just a digest.
2. The Design Authority independently checks those materials, owns approval identity and validity and records the decision in an access-controlled review repository. It pins the exact profile in `approval.properties`. Supply the SHA-256 of that **approval file** through an authenticated independent channel, for example an operator's verified checkout of the authority's signed review commit. Record the checkout reference and active pin outside the candidate workspace. Never compute the trusted pin from the candidate or its proposed approval. Hashes are integrity checks, not signatures.
3. Distribute one read-only copy of the approved pair per invocation by local media or CI input. The trusted operator chooses the current pin for the intended Application. CI must use a protected launcher and independent review revision, not a PR-controlled variable, POM, test adapter or directory scan. Run separate commands for different Applications. No service or network access is required once inputs and Maven dependencies are available.

```sh
export KERNEL_CONFORMANCE_REVIEW=/reviews/example.workflow/1.2
export KERNEL_CONFORMANCE_APPROVAL_SHA256="$operator_supplied_approval_digest"
mvn -o clean verify -Dkernel.conformance=true \
  -Dkernel.conformance.identities=/reviews/producer-identities.properties
```

4. Require successful Maven verification and inspect `target/kernel-conformance/result.properties`. Compare `profile.*` with the independently selected pair and current approval. Check the module, run, tested inputs, final JAR, route/Action/mode cases and their checkpoints. Retain the original pair, approval provenance, source revision and receipt together. Reject `engineering-fixture-only` for Application acceptance. Omitted/false need neither review nor producer pins and give no verdict.
5. For changes, retain the old bytes and propose a new version. Review updated Taxi identities, migration SHA-256 and Flyway checksums, predecessor set, scope and lifecycle evidence together. Replace the active operator pin only after independent approval. Repeat the entire qualification; old listener results cannot fill gaps. For rollback, restore a still-valid reviewed combination, not a previous report. Expire or withdraw pins in the independent channel. Refresh the offline pin set before release decisions.

### Protected admission check (#108)

Run [admit_application.py](../scripts/admit_application.py) and its sibling modules from an independently installed, reviewed Kernel checkout, **not** the Application or its PR. The proposed custodian is the Design Authority or its independently appointed release operator. The Authority must still name that custodian, approve the review repository and demonstrate its write protections, authenticated refresh, withdrawal procedure and isolated runner. This repository provides the check, not a trusted deployment, active pin or approval.

The custodian selects one immutable control directory outside the workspace. Mount it read-only. It contains:

- `review/`: the exact two files below, with `purpose=application`.
- `producers.properties`: the three producer artifact IDs as keys and independently verified JAR SHA-256 values, one per line.
- `selection.properties`: exactly `module=groupId:artifactId:jar:version`, `authority`, `provenance`, `approval` (SHA-256 of approval.properties) and `producers` (SHA-256 of producers.properties). Use one unescaped ASCII key=value per line. Record the SHA-256 of these exact selection bytes in the independently authenticated active set for that module.

```sh
python3 /protected/kernel/scripts/admit_application.py \
  --app /work/fresh-application --module example:workflow:jar:1.0.0 \
  --control /protected/selected --check /protected/check-current \
  --maven /opt/maven/bin/mvn --repository /work/offline-repository
```

The protected executable receives the module and a fresh nonce as separate arguments. It must authenticate and refresh the Authority's current decision independently, then return exactly `<nonce> <active-selection-sha256>\n` and exit zero. It must not derive the answer from the proposed selection or a candidate-controlled checkout. Remove the active entry on withdrawal. Return nonzero on withdrawal, ambiguity or unavailable currency. The nonce correlates the reply; it does not authenticate the custodian. A cached file alone cannot establish freshness. No registry or network service is required by Maven.

The launcher checks currency before and after offline `clean verify`. It rejects existing output, supplies a fresh run ID, excludes inherited Maven/review overrides and checks validity again at completion. It reconciles the report with the packaged JAR, producer identities, approved profile, operations, lifecycle and disclosure cases. Keep the source revision, control bytes, authenticated active-set revision, original report, JAR and successful JSON result together. A result applies only to that run and those bytes; it is not a signature or permission to deploy. Treat any nonzero exit as no admission.

Use a disposable worker with trusted Java, Maven, settings, dependencies, clock, HOME and test adapters. Deny the build write access to the launcher, authority, current-check executable and evidence destination. Keep custodian credentials outside the worker. The script does not create an OS sandbox. [exercise_admission.py](../scripts/tests/exercise_admission.py) rehearses the protocol with a temporary synthetic authority, using `--maven`, `--repository` and `--identities` from an offline engineering stage. It prints no admission result. Never install its test double as a custodian.

## Files and validation (schema 1)

The directory contains exactly `approval.properties` and `profile.properties`, regular files, each at most 1 MiB. Use Java properties (ASCII, escaped Unicode if necessary), one field per line, no duplicate keys, no blank values. Hash original bytes including comments and line endings. No aliases, wildcard versions or classpath fallback. See [ConformanceProfile](../acceptance-contract/src/main/java/io/github/gmcnicol/kernel/contract/ConformanceProfile.java) and [ProfileInputs](../taxi-generator/src/main/java/io/github/gmcnicol/taxi/ProfileInputs.java).

Both files require the same `schema=1`, `application=groupId:artifactId` (stable Maven identity without release version), `profile` (stable identifier), `version=1.<nonnegative integer>` and `rules=SK001-SK009/0.4.3`. One exact rule set per approval. The approval alone adds:

- `sha256`: lowercase SHA-256 of `profile.properties`; `authority` and `provenance`: non-secret reviewer and immutable review identifiers.
- `from`, `until`: UTC instants, inclusive start, exclusive end. The independently pinned approval selects the exact version, not the highest available one.
- `purpose=application` for the operator channel. The regression runner instead explicitly sets `KERNEL_CONFORMANCE_FIXTURE_SHA256` for `purpose=fixture`. Neither mode accepts the other pin or both together. [Fixture pins](../scripts/conformance_cases.py) live in the driver, not the Application. This tests mechanics, **not** independent provenance of the driver itself.

The profile alone adds these required fields:

| Field | Meaning and supported shape |
| --- | --- |
| `index`, `policy`, `projection` | SHA-256 of generated Semantic Index, Authorisation Bundle checksum, qualified Action-bearing projection. The Index supplies contracts, types, versions, Candidate Payloads, Events and binding identities. No second field language. |
| `scope` | Comma-separated projection relation, shared history relation, subject column, applied predicate, additional relation and its `PRIVATE` or `WORKER_INSERT` role. `StorageSchema` enforces the grant, policy and cascade templates. |
| One key per qualified Action | Candidate record component, sole history column, high-cardinality probe owner. One component, one Event, one sample per Action. Missing or surplus Actions fail. |
| `migrations`, `cutover`, `predecessors` | Ordered, strictly increasing positive version numbers separated by commas; first Application version converting legacy payloads; explicit nonempty set of supported earlier versions. These lists are independent. Each migration number is also a key with value `Vn__name.sql <signed Flyway checksum> <sha256>`. |
| `catalogue=postgres18-replay-rls-v1` | The pinned DDL is the reviewed definition of columns, indexes and local constraints. Replay it in an isolated Kernel-only cluster and compare the live catalogue both ways. Independent role/tenant policies, grants, foreign keys and ownership still apply. Additional triggers, routines, views, jobs and other indirect effects have **no** permitted template here. Unknown effects fail, even in pinned SQL. |
| `lifecycle=pending-promote-discard-cascade`, `receipts=references-only` | Promote pending input in place, discard stale/failed input, physically cascade deletion, verify logical absence and retained references. No duplicated durable values in evidence. |
| `routes`, `export=storage-only`, `erasure=storage-only`, `downstream=not-qualified` | Comma-separated primary `VERB path class.method` inventory and explicit limits. Product lifecycle and external deletion cannot be claimed by changing these strings. |
| `exceptions=none` | No invariant waivers. The separate, narrow [technical-operation review](conformance.md#narrow-technical-operations) remains independently required where applicable. |

SK007 rejects missing, ambiguous, unpinned, incompatible, changed or stale inputs. SK005 checks semantic ownership. SK008 checks binary identity. SK009 reconciles current proofs against the observed registrations and contracts. Generation can refuse before there is a module report. Restore the independently reviewed inputs and rerun; never update the expected checksum just to match a failing candidate.

## MVC dispatch identity

Use the same keys in `routes`, schema 2 `operations.<Action>`, `@HttpRouteContract.Covers`, the test adapter and operation receipts. In `routes` append a space and the fully qualified handler name. Simple unconstrained operations retain `VERB /path`. Conditions add a versioned suffix with fields in the order shown; omit unused fields.

```text
GET /items
GET /items;mvc1;p=fragment;r=text/html
POST /items;mvc1;c=application/json;r=text/event-stream
POST /items;mvc1;c=application/x-www-form-urlencoded;r=text/event-stream
```

- `p` is one required query parameter name, not a payload value. `c` is one consumed media type. `r` is the produced media type. Use concrete lowercase types without wildcards, parameters or negation. Multiple consumed types require **separate** cases.
- The verifier expands direct verb annotations or explicit `@RequestMapping(method=...)`, including class path prefixes. Each path, verb and request media alternative is distinct. Limits: 16 values per annotation attribute and 64 combinations per handler. Use simple absolute paths and named variables. Do not rely on ambiguous templates, overlapping presence tests, implicit verbs, headers, version negotiation, custom conditions or competing response formats. Unrepresentable dispatch is refused. Identifying a method does not add a new execution mode: live protected operations are still GET presentation and POST acceptance.
- Supply the actual Spring mapping and method to `MvcRoutes.registrations(mapping, handler.getMethod())` in the HTTP and storage adapters. Do not discard conditions. Use the key to select the request, not as a literal URL. Exercise each distinct handler with fresh state, authorisation and denial checks. The [synthetic comparison](../scripts/conformance_fixtures.py) uses separate offers and subjects for its form and JSON workers. The [HTTP contract](../acceptance-contract/src/main/java/io/github/gmcnicol/kernel/contract/HttpRouteContract.java) compares the registration snapshot before and after probing; the run digest includes the handler descriptor and each operation.
- Adding or changing a path, method, condition, handler or assignment requires a new independent profile review and pin. In particular, upgrade existing media-constrained mappings even when only one handler is present. A shared verb and path, a passing sibling or a renamed proof cannot substitute for the actual case.

## Evolution and limits

`baseline` uses Filing 1.0. `profile-upgrade` adds an indexed `PracticeFilingSummary` Projected State (no new executable Action), V5 SQL index and updated adapter checksum, using Filing 1.1. V1–V3 exercise legacy conversion; V4 first establishes populated post-cutover storage and verifies references before applying V5. This fixture drains legacy pending work before V4. It does not demonstrate recovery of work newly accepted on V4 across the V5 upgrade. Compare the same three staged producer hashes in both cases. `remodelled` changes projection, Actions and shared-history ownership. `crm` uses a different Application identity, ownership, applied predicate and grants. Its existing SK002/SK003 failures must remain. These are tests of reviewed-input separation, not approval of any of these proposals.

Use schema 1 for the legacy cutover fixtures. A read-only projection in the Index does not count as an executable workflow.

## Schema 2: one Application, many workflows

**Implemented for engineering qualification; not independently approved.** The [workflows examples](../qualification/profiles/workflows/) keep a single approval, Semantic Index, policy and migration catalogue per invocation. Both files use `schema=2`. Profile versions remain `1.x`. Reuse the schema 1 invariants and routes; replace `projection`, `scope` and the bare Action keys with:

| Key | Expectation |
| --- | --- |
| `scope.<qualified projection>` | Projection table, history table, subject column, applied boolean column, then zero or more pairs of additional table and access role, comma-separated. Use lower-case SQL identifiers. |
| `owner.<qualified Action>` | `projection\|markerTable\|component:column,component:column` in generated record order. Provide non-null typed samples and a unique marker. Do not put payloads in the profile. |
| `events.<qualified Action>` | Comma-separated qualified Event names in **execution order**, including repetitions. The Index defines allowable types, not their order or count. This adapter requires one success case covering every allowed type; alternative-only branches need a different adapter. |
| `operations.<qualified Action>` | Comma-separated `VERB path` cases for actual registered MVC handlers. Each generic POST acceptance route requires every active Action. A GET must directly supply a generated Projection descriptor and cover every active Action for that Projection. Missing or extra assignments fail SK009. |

The storage adapter supplies all samples and `scope(sample)`; the first sample uses the primary `scope()`. Match each Action to the generated projection, Candidate Payload, Events and bindings. The verifier checks every component in pending, promoted and extracted rows, one history row per Intent, ordered references, version increments, stale discard, replay, tenant isolation and selective cascade. [TypedActionService](../kernel/src/main/java/io/github/gmcnicol/kernel/internal/TypedActionService.java) advances one version per transition. The checks do not reconstruct intermediate domain values from receipts.

Actions in one scope can share history. Distinct scopes can share an additional relation only with identical access. The verifier compares its contents and the other scopes' tables across lifecycle checkpoints. Cross-scope writable history, competing owners and additional grants do not qualify. A single workflow data adapter must read each reviewed state and history, with one scoped save/discard pair per history. Each projector can update only its Event's scope.

Schema 2 uses `cutover=none`, with `predecessors=none` only for V1. Later versions require every earlier migration number and one `history.<number>=<fixture-sha256> <previous-pack-sha256> <previous-policy-sha256>` per predecessor. Supply the corresponding synthetic `src/test/resources/history-v<number>.tsv` (at most 1 MiB). Each line names one permitted projection, history or Kernel chain table, a tab and a JSON array of its rows. Never supply live customer data or SQL. Only the reviewed table set is accepted.

[HistoricalStorage](../acceptance-contract/src/main/java/io/github/gmcnicol/kernel/contract/HistoricalStorage.java) restores these rows on the migrated predecessor. It checks each pre-existing Action's offer, snapshot, Intent, audit sequence and applicable Event references. Compare all populated tables across migration and restart, excluding Flyway metadata checked separately. Only the operational deployment row changes on restart; it must match the clean installation. The fixture changes the pack. The current [typed worker](../kernel/src/main/java/io/github/gmcnicol/kernel/internal/TypedActionService.java) rejects a different pack checksum before checking state or applicability. The adapter observes stale work without Events, discarded input and a new authorised offer. This is **not** evidence of compatible recovery under [ADR 0005](adr/0005-semantic-pack-overlap.md#promotion): that decision says a checksum change alone must not invalidate work. The discrepancy remains open under #115. Check applied history, discarded inputs, selective erasure and surviving references, then exercise both current workflows. Other recovery semantics or predecessors not representable by these rows need a new reviewed adapter. Schema 1 retains its separate legacy conversion checks.

The [V1 capture](../scripts/tests/capture_predecessor.py) runs the disposable greenfield consumer with the real Kernel, one pending, one succeeded and one stale Intent per Filing Action. It takes `--repository`, `--identities` and a new `--output` path. Capture creates a proposal, not a trusted pin. UUIDs and timestamps vary. Independently review the new data and historical inputs before approving a new profile version. Qualification restores [the fixed snapshot](../scripts/conformance/history-v1.tsv); it does not regenerate its expected data. `history-tamper` changes only that input and must fail SK007. Workflows 1.1 remains historical evidence, not an eligible substitute for 1.2.

**Evolution controls.** `greenfield` (1.0) starts with Filing. `multi-workflow` (1.2) adds V2, Parcel, a two-component shipping input and ordered packing and sending Events. Both scopes share the private `ledger_record` relation. The same producer JARs verify both versions. `profile-before-parcel` must reject the old approval at generation. `multi-unproved` keeps working storage and omits only the shipping dispatch proof. `multi-cross-scope` adds a packing projector write to Filing history on an unexercised branch. Passing JUnit suites alone must not qualify either change.

## Trust boundary

**Threat model:** assumes trusted Maven launch, review channel, clock, plugin, test JVM and fixture adapters, unchanged inputs during execution and a disposable database. Prevents accidental substitution, ambiguous lookup, drift and stale proof. Not a sandbox against a hostile build, compromised runner, mutable authority channel, dishonest reviewer or forged test process. Offline expiry cannot reveal a revocation not yet distributed. The authority must check the current active pin again before accepting evidence.
