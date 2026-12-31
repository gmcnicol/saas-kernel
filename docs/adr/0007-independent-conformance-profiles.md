# Separate Application reviews from Kernel releases

**Status: Accepted — architectural decision only.**

**Decision authority:** Gareth McNicol, Design Authority, 30 December 2026. All five recommendations approved explicitly in the review of PR #109. Related: #97, #108, #113, #114, #115.

**Release acceptance remains withheld.** This ADR approves the architectural direction and boundaries specified below; it does not certify the current implementation, approve any Application profile or production pin, close any release blocker, or authorise merge, signing, tagging, publication, deployment or downstream admission. ADR 0006 still permits only the three existing release coordinates. The 0.4.0 publication hold and KIT #331 block remain in force.

## Context

The old test JAR coupled every migration review to a Kernel release. Move the reviewed expectations to a separately versioned, [offline profile and approval](../conformance-profiles.md). The verifier reconciles independent expectations with compiled, packaged and observed behaviour. No profile can make a failed rule optional.

## Decision 1 — Ownership and independent conformance approval (#115, #108)

- The Kernel owns invariants, generic verification and supported adapters.
- The Application owns Taxi, semantic contracts, policy, bindings, domain expectations and data; it proposes its profile and provides implementation and behavioural evidence.
- An independent Design Authority-controlled review process owns scope approval, provenance, validity, the approved profile and its immutable approval identity. The Application cannot approve itself.
- Application reviews are separately versioned and controlled outside Kernel production and test producer binaries. Changing an Application within supported shapes need not require a new Kernel release.
- The Semantic Index remains authoritative for generated semantic facts. Approved profiles are reviewed expectations, not a second semantic model, a substitute for actual behavioural proof, or a means of waiving invariants.

## Decision 2 — Authenticated, offline-capable approval distribution (#115, #108)

Use a Design Authority-controlled, access-controlled review repository and an independently controlled launcher. For each Application invocation the trusted operator selects exactly one applicable approval by SHA-256 from an authenticated independent review channel. The approval pins the profile bytes, Application identity, rule version and validity window. Both Maven and the test fork check these inputs.

The digest establishes integrity, not identity or authority. Trust assumes an independently authenticated review source, trusted launcher, clock, build tools and test environment. Preserve the historical approved pairs; never overwrite an approved version.

Approval currency must be established at admission. The authority records and distributes current active pins and withdrawals; the protected acceptance process must check the applicable current approval before accepting the result. A review input may be consumed offline, but an offline runner cannot discover a withdrawal it has not received. If currency cannot be established, defer admission; an offline engineering run may still produce evidence.

Reject candidate-supplied trusted pins, packaged defaults, implicit latest-version selection and trust on first use. No mandatory online registry, new service, new signing scheme or additional published coordinate is required. An authenticated review checkout is one acceptable distribution mechanism; the custodian and operational proof of independent control must be documented and reviewed before real Application admission.

The protected launcher/check must require the applicable current **Application** qualification claim and independently selected approval. Engineering-fixture-only evidence cannot confer Application acceptance. Synthetic tests may demonstrate the mechanism, but do not provision actual production approval or alter downstream deployment settings.

## Decision 3 — Destination-specific disclosure authority (#113)

Retain [ADR 0003](0003-authorised-disclosure-review.md) and the Kernel runtime API. The Kernel revalidates the original authorised read and purpose; it cannot infer a physical recipient from a Java callback.

A reviewed, trusted delivery adapter owns the physical destination binding and checks separate applicable current destination authority at dispatch. This is an explicit, enforceable and independently qualified responsibility, not an exemption from the Kernel's disclosure invariants. Purpose alone does not authorise a destination. Secondary releases require their own applicable authority. Denied or withdrawn delivery must not produce protected output or unintended observable effects within the qualified boundary.

Document supported delivery mechanisms, authority and routing responsibilities, freshness and delayed delivery, and the observer boundary. Qualify them using disposable synthetic recording fixtures. Unsupported or unclassified protected delivery must not qualify. [The test boundary](../conformance.md#disclosure-destinations-and-observation-boundary) illustrates that responsibility, not a production grant or proof of actual production routing. A future proposed change to Kernel semantics requires separate Design Authority review; do not change the runtime API merely to accommodate the verifier.

## Decision 4 — Initial supported multi-workflow storage and operation boundary (#115, #114)

Adopt [schema 2](../conformance-profiles.md#schema-2-one-application-many-workflows) for one review of the whole Application rather than composing independent per-workflow passes. A reviewed Application can share a database, entry points and explicitly reviewed relations. Whole-Application reconciliation detects unassigned Actions, competing owners and effects assigned to the wrong workflow.

The initial supported boundary includes multiple independently executable workflow scopes, supported multi-component Candidate Payloads, ordered multi-Event transitions and reviewed shared private relations. Cross-workflow writable history is not presently qualified. This is a verifier support boundary, **not a permanent restriction on lawful Kernel models**. A legitimate unsupported model must be explicitly refused until independently qualified; it must not silently pass. Keep schema 1 for its original supported shape without fallback after schema 2 failure.

Reconcile actual registrations, semantic roles, scope, ownership, applicable operations and each reachable supported execution mode with observed proof. Keep caller-owned exact execution distinct from worker dispatch and actual exact HTTP handlers where applicable. Do not infer equivalence from an unrelated passing case. New mechanisms require independently reviewed support and enforcement, not exceptions.

## Decision 5 — Applicable lifecycle qualification (#115)

- Greenfield Applications need no fictional legacy conversion. Distinguish genuinely inapplicable historical obligations from missing evidence.
- Every supported historical upgrade must demonstrate preservation of applicable populated lifecycle state, historical references and durable ownership across the reviewed predecessor and migration boundary. Seeded projection rows alone do not establish historical Intent-chain preservation. Retain distinct schema 1 legacy conversion evidence.
- Exercise actual authenticated, scoped Application export and erasure workflows when present. Storage-level extraction, pending discard and SQL cascade may support that proof but do not replace product lifecycle evidence.
- Do not claim downstream deletion without independently applicable observed evidence. Explicitly establish lifecycle mechanism absence or inapplicability with independently reviewable evidence; do not invent endpoints, silently waive obligations or treat a profile assertion as proof.
- Preserve reference-only receipts, single durable ownership, tenant isolation, reviewed migration/catalogue identity and applicable lifecycle obligations. Unknown relevant effects or missing evidence remain unqualified.

## Consequences and acceptance boundary

- Omitted and false remain ordinary builds with no qualification claim. Enabled builds without an applicable review fail. Existing enabled adopters must provision the external pair, upgrade the test adapters and requalify.
- New versions within supported shapes change Application and review inputs; new mechanisms require independently reviewed adapters and enforcement. No second verifier, rule-set relaxation, blanket allowlist or self-approved exception.
- Engineering qualification uses a separate **synthetic** review channel. It cannot certify itself as Design Authority. Specific profiles, actual lifecycle applicability, operational distribution and production admission pins are still subject to separate independent review.
- Implementation must satisfy the existing #97/#108 and #110–#115 criteria, complete the protected Application admission check, qualify applicable storage lifecycle and destination/operation boundaries, and retain the complete fresh evidence against exact staged artefacts. Independent runtime qualification and an explicit final release decision remain required.
- This decision does not alter the existing release workflow/hold, grant deployment authority, close any blocker or unblock KIT #331. Performance work under #116 must not weaken qualification.
