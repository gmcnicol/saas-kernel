# Release a test-only acceptance library for opted-in Applications

**[Approved](https://github.com/gmcnicol/saas-kernel/issues/99#issuecomment-8183085385).** From 0.4.0, this decision amends only the two-artefact restrictions in [ADR 0001](0001-taxi-java-bindings.md) and [ADR 0003](0003-authorised-disclosure-review.md). It does not mandate consumer adoption or authorise publication of a particular build.

An external Application needs the same executable contracts and expected JUnit cases as the verifier. Copying sources into each Application would let the required tests drift. Putting them in the runtime would bring test dependencies into production. Instead, permit one additional same-version coordinate, `io.github.gmcnicol:saas-kernel-acceptance-contract`, only in Maven test scope. Its Java 25 contracts and JUnit Platform listener run in the Application test JVM. The Java 25 runtime stays independent. The Java 21 Taxi plugin owns both generation and verification; there is no second checker plugin, production observer or required CI rollout.

## Release conditions

- Bind both goals once and configure test JVMs as in the [consumer instructions](../taxi-generator.md#opt-in-application-conformance). Consume all three coordinates at one version. Upgrade them and the independently reviewed producer checksums together. An older plugin cannot claim conformance.
- Use the [release process](../releasing.md) to sign, checksum, stage and check the exact JARs, standalone consumer POMs, sources and Javadocs for all three coordinates. Verify signatures and digests independently of the consumer. Check that the plugin still targets Java 21, the contracts target Java 25 and the runtime has no dependency on the library, JUnit or AssertJ.
- Run the [isolated consumer](../conformance.md) without reactor outputs or previously installed Kernel artefacts. Require the same passing tests with and without an added bypass, a Maven failure only when enabled, and no test libraries in the packaged Application. Unsigned local fixtures are engineering evidence only.
- Roll back by omitting the flag, removing the verify execution, test listener wiring, contract dependency and dependent test adapters, then restoring the previous matching runtime and generator. Never overwrite an already released version.
