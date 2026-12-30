# Separate Application reviews from Kernel releases

**Proposed for Design Authority review (#115, #108). Not approved.** ADR 0006 still permits only the three existing release coordinates. This proposal changes neither production execution nor release authority.

The old test JAR coupled every migration review to a Kernel release. Move the reviewed expectations to a separately versioned, [offline profile and approval](../conformance-profiles.md). The Application owns Taxi, policy, bindings and data. The Kernel owns the invariants and the supported adapters. The reviewer owns the expected scope, provenance, validity and immutable approval pin. The verifier reconciles independent expectations with compiled, packaged and observed behaviour. No profile can make a failed rule optional.

## One review for the whole Application (#115, #114)

Propose [schema 2](../conformance-profiles.md#schema-2-one-application-many-workflows) rather than composing independent per-workflow passes. A reviewed Application can share a database, entry points and relations. Only a whole-Application check can detect an unassigned Action, competing owners or an effect in the wrong workflow. Keep schema 1 for its original shape; never fall back to it after a schema 2 failure.

## Destination authority (#113)

Keep [ADR 0003](0003-authorised-disclosure-review.md) and the runtime API unchanged. The Kernel revalidates the original read and purpose; it cannot infer a recipient from a Java callback. Require a reviewed Application adapter that owns the physical binding and checks a separate current grant at dispatch. [The test boundary](../conformance.md#disclosure-destinations-and-observation-boundary) illustrates that responsibility, not a production grant. A new Kernel destination type alone would still leave physical routing in trusted code.

## Trust decision requested

Should a runner controlled independently of the Application select one approval by SHA-256 from an authenticated, access-controlled review channel, for one Application per invocation? The approval pins the profile bytes, Application identity, rules and validity window. Both Maven and the test fork check these inputs. This assumes a trusted launcher, clock, build tools and test environment. The digest does not authenticate the party supplying it. The authority must distribute revocations and current pins; an offline runner cannot discover a revocation it has not received.

Reject a candidate-supplied digest, packaged default, latest-version search or trust on first use. Keeping Application reviews in the test producer prevents shadowing but couples release cycles. A mandatory online registry would preclude disconnected builds. A detached signature could authenticate distribution but still requires an independently managed trust anchor and freshness policy. No new signing scheme, server or published coordinate is proposed.

## Consequences

- Omitted and false remain ordinary builds. Enabled builds without an applicable review fail. Existing enabled adopters must provision the external pair, upgrade the test adapters and requalify.
- New versions within the supported shapes change only Application and review inputs. New mechanisms require an independently reviewed adapter and enforcement, not exceptions. Preserve every historical pair; do not overwrite a released artefact or approved version.
- The isolated regression runner exercises a separate **synthetic** review channel. It cannot certify itself as Design Authority. The proposed profiles, reviewed scope (including absence of product lifecycle workflows), distribution procedure and any production pins require separate decisions. Until those decisions and #108 acceptance, there is no independently approved 0.4.0 candidate. No change to the publication hold, KIT or rollout.
