# Semantic Workflow Kernel

A reusable core for products whose current facts determine which human actions are applicable, authorised, and durably executed.

## Language

**Application**:
The deployable product owning its domain semantics, data, Business Workflow, authorisation, presentation, and external integrations while using Kernel mechanisms.
_Avoid_: Host, pack assembly

**Kernel**:
The product-neutral contracts and mechanisms shared by every semantic workflow product.
_Avoid_: Platform, framework, core kernel

**Semantic Pack**:
An extension defining a product domain through semantic types, facts, actions, policies, and action handling.
_Avoid_: Product pack, domain plugin

**Active Contract**:
A versioned declaration in a **Semantic Pack** available for current use in a **Business Workflow**. A declaration can be present in a **Semantic Pack** before it becomes active.

**Promotion**:
The explicit switch to a staged **Semantic Pack** and its **Authorisation Bundle** as the current pair for an **Application**. Readiness alone does not make staged additions active.

**Contract Withdrawal**:
The end of new use of an **Active Contract**. Outstanding **Action Offers** for a withdrawn **Action** are no longer usable, but accepted **Intents** still require execution support.

**Evidence-only Contract**:
A versioned declaration retained to interpret historical references after no new or outstanding work can require its execution.

**Taxi Java Binding**:
The generated Java representation of a semantic type or operation declared in Taxi. Taxi remains the source of meaning.
_Avoid_: Canonical schema, hand-written DTO, domain model

**Semantic Index**:
The deterministic inventory connecting one Semantic Pack's Taxi meaning, Taxi Java Bindings, required Semantic Implementations, package dependencies, and generation versions.
_Avoid_: Deployment manifest, runtime registry

**Semantic Implementation**:
The single Application-authored behaviour filling one generated derivation, applicability, handler, or concrete Event projector slot.
_Avoid_: Taxi Java Binding, generated behaviour

**Presentation Pack**:
An extension defining how semantic capabilities appear and behave for a particular audience or workflow.
_Avoid_: UI theme, semantic pack

**Authorisation Bundle**:
The versioned Cedar schema and policy set governing principal-specific access for an application.
_Avoid_: Cedar pack, policy pack, semantic pack

**Acceptance Fixture**:
A product-shaped scenario that validates the Kernel contract. Acceptance Fixtures are contrasting peers, not levels in a complexity ladder.
_Avoid_: Demo app, complexity stage

## Access and disclosure

**Effective Capability**:
A current, scope-bound right resolved by the Application from its valid grants, independent of how those grants originated. It is necessary authority, not a substitute for resource and field permission.
_Avoid_: Subscription, workflow Fact, caller claim

**Authorised Record**:
An immutable ordinary-read projection containing only explicitly selected, permitted semantic leaves. It is not a workflow Evaluation Snapshot or authority for a future disclosure.
_Avoid_: Raw DTO, Authorisation Envelope, reusable grant

**Authorised Index**:
An Application-owned current relation of records permitted for a principal's scoped query, including permission to query its predicate and ordering fields.
_Avoid_: Raw candidate scan, Kernel repository

**Disclosure Lineage**:
The binding of a bounded disclosure to its original contributing resources, selected values, authority, policy, purpose and expiry. A derived response retains that lineage rather than acquiring authority from new sources.
_Avoid_: Payload archive, signed download, permission snapshot

## Workflow

**Projected State**:
A view of current Application-owned domain records, supplied for evaluation and execution.
_Avoid_: Kernel copy, historical snapshot store

**Fact**:
A semantic statement derived from Projected State and used to evaluate business applicability.
_Avoid_: Permission, raw field

**Evaluation Snapshot**:
An immutable result containing Facts and Applicable Actions derived for a subject from one Projected State version, at an explicit evaluation time, using one Semantic Pack version.
_Avoid_: Evidence graph, decision log

**Execution Receipt**:
A record identifying an executed Action's outcome and its domain record references, without duplicating the domain values.
_Avoid_: Domain archive, payload evidence

**Authorisation Envelope**:
A principal-specific projection containing only Cedar-authorised fields, Facts, and Action Offers for one Evaluation Snapshot.
_Avoid_: Authorised Evaluation, Evaluation Snapshot

**Action**:
A business capability defined by a Semantic Pack.
_Avoid_: Command, button

**Applicable Action**:
An Action whose business preconditions hold for a subject in the current Projected State.
_Avoid_: Authorised action, available button

**Action Offer**:
An Applicable Action that a principal is authorised to discover or invoke.
_Avoid_: Applicable Action, permission

**Intent**:
A durable, accepted request to perform an Action against a known state version.
_Avoid_: Intention, command, job

**Candidate Payload**:
The versioned Action input submitted with an Action Offer for Taxi validation before Intent acceptance.
_Avoid_: Intent, unvalidated Intent

**Stale Intent**:
An **Intent** that cannot be handled as accepted because its expected **Projected State** or required semantic contract no longer matches the execution context. A compatible **Semantic Pack** change alone does not make an **Intent** stale.
_Avoid_: Failed Intent, obsolete command

**Event**:
A recorded domain outcome emitted when an Intent is handled.
_Avoid_: Intent, notification

**Business Workflow**:
The product-specific progression of work as Projected State changes and new Actions become applicable. A Business Workflow may use explicit domain concepts, but is not a universal stage-and-transition graph.
_Avoid_: Intent lifecycle, workflow engine

## Publication

**Publication Bundle**:
The deterministic, checksummed set of explicitly published Taxi definitions and safe dependencies made available for external schema tooling.
_Avoid_: Runtime registry, authority endpoint
