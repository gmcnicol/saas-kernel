---
status: accepted
---

# Separate Semantic Pack activation from deployment readiness

During a blue-green deployment, both versions serve the existing active contracts under the same Authorisation Bundle. The new version may stage additions and a replacement bundle, but neither takes effect until the old processes have drained. Otherwise an older worker could claim work it cannot execute and permanently mark a valid Intent stale.

The Kernel checks declared compatibility, not equivalence of Application code. Applications remain responsible for compatible behaviour, shared data and migrations; readiness does not require a CI declaration or release-owner sign-off.

## Deployment scope

Allow any number of replicas of the active release and one staged successor, all using the same Kernel release. This is not a rolling Kernel upgrade. Installing the new guard protocol may require a one-time maintenance stop. Preserve outstanding work and its original provenance across that upgrade. Seed the guard from verified manifests for the existing release and retained references. A checksum without matching definitions is not sufficient; unresolved history blocks the upgrade.

## Compatibility

A Kernel-owned comparison returns one decision to the deployment caller. Keep whole-pack checksums for integrity and provenance. Compare canonical declarations derived from validated Taxi, the Semantic Index and assembled descriptors (ADR 0001), not generated file bytes. Adding an Action can regenerate a file without changing the meaning of its neighbours.

Require an exact match for every existing declaration, including unpublished ones. Compare qualified identity, contract version, role, field shapes, dependencies, Action relationships, publication status, limits, generated binding identities and required implementation slots. This covers Subjects, Projected State, Facts, capabilities, Actions, Candidate Payloads and Events. New declarations must be well-formed and complete. Changed meaning requires a distinct qualified identity and version alongside the original. Reject unknown, ambiguous, changed or missing retained definitions before readiness.

During overlap, restrict both versions to the active declarations for discovery, evaluation, acceptance, execution, scheduled reevaluation, reads and publication. Stage additions without exposing them or writing state that requires them. The successor may package two immutable Authorisation Bundles, extending ADR 0003's assembly model. Exactly one is current. Do not merge policies or hot-reload either bundle. Changes to existing permissions take effect only at promotion; urgent revocation cannot rely on a staged change.

## Promotion

The pipeline assigns a unique release name at deployment. The first compatible replica registers that name against the verified release manifests. Reject reuse of the name for different content. No separate staging command is needed. An operator or deployment pipeline explicitly promotes that same name after drain, activating the staged contracts and Authorisation Bundle together. Loss of the last old process is not consent to promote. Before promotion, the old version can resume service. After promotion, a build lacking the promoted contracts or current bundle cannot rejoin; operators must roll forward. Expose a one-shot Application command inside the deployment environment. The operator guide must show how GitHub Actions invokes it without giving the runner database credentials.

PostgreSQL holds the active and staged manifests per Application across restarts. Session advisory locks track live membership, not durable activation. Serialize admission, cancellation and promotion against the expected release pair. Cancel a staged release explicitly only after its replicas have drained. Never infer cancellation or promotion from a lost session.

Before switching, exclude old replicas and their re-entry, briefly pause new work, and drain in-flight operations under the old pair. Requests may wait briefly or retry. Commit both changes atomically; a drain timeout leaves the old pair active. A process unable to establish the current pair must not serve or claim work. Losing the guard session still removes readiness and initiates shutdown.

Keep the original provenance of Action Offers and Intents. A changed pack or bundle checksum alone does not invalidate them. Recheck the retained contract, current state, applicability and current authority at acceptance and execution, including the current Authorisation Bundle (ADR 0003). An old permit never overrides a current denial.

## Retention

Ordinary promotion does not withdraw a contract. Explicit withdrawal stops new use, including issuing Action Offers from older Evaluation Snapshots and accepting outstanding offers. Drain accepted Intents, including retries and leases, and resolve scheduled reevaluations before removing execution support.

Retirement requires a maintenance window with writers stopped. The Kernel must establish that no live work or active dependency needs the contract. The Application must check its own live data for remaining execution needs, including jobs and Undo. Missing or inconclusive proof blocks retirement.

An old contract may become evidence-only when no new or outstanding work can require execution. Preserve authorised Intent status lookup by ID, but reject resubmission against a retired Action rather than keeping its execution path for duplicate reconciliation. Retain evidence definitions indefinitely so historical references remain interpretable without retaining copies of Application data (ADR 0002). Final deletion is outside this decision.
