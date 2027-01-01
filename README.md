# SaaS Kernel

Java/Taxi/PostgreSQL/Cedar mechanisms for typed workflow Actions and current,
record/field-authorised reads and disclosures. Applications own their data, grants,
SQL/RLS, policy and integrations; Kernel is not an ORM, billing or user-management system.

## Start here

With Java 25 first on `PATH` and Docker running:

```sh
./mvnw --batch-mode -pl taxi-generator -am clean verify -Dinvoker.test=adoption
```

This builds and stages **matching packaged runtime + generator Maven artifacts** in
an isolated repository, generates a fresh consumer's Taxi bindings, packages/starts
that consumer and runs real PostgreSQL/Cedar examples: a restricted relationship
directory and independent practice staff/client visibility. No KIT source or
acceptance-contract dependency. **This command proves local staging;
it does not itself publish or prove registry availability.**

- [Adoption guide](docs/getting-started.md): trusted authentication, ownership, runnable code and egress
- [Sample source and checks](taxi-generator/src/it/adoption/README.md)
- [Opt-in Maven conformance checks](docs/taxi-generator.md#opt-in-application-conformance) and [standalone regression](docs/conformance.md)
- Contracts: [capabilities](docs/effective-capabilities.md), [reads](docs/authorised-reads.md),
  [collections](docs/authorised-collections.md), [final sends](docs/fenced-disclosures.md)
- [Versions and migration](docs/migration-to-typed.md), [generator](docs/taxi-generator.md),
  [persistence](docs/persistence.md), [operators](docs/operators.md),
  [platform compatibility](docs/platform-compatibility.md), [JNI qualification](docs/jni-qualification.md)
- [Architecture and downstream boundaries](docs/adr/0003-authorised-disclosure-review.md),
  [adversarial tests](docs/authorisation-contract-tests.md), [measured costs](docs/authorised-collection-measurements.md)

Full verification: `./mvnw --batch-mode clean verify`. From 0.4.0 the same-version
`io.github.gmcnicol` artifacts are `saas-kernel`, `saas-kernel-taxi-generator`
and, for test scope only, `saas-kernel-acceptance-contract`. Signed, immutable
releases use the [build-once pipeline](docs/releasing.md). The 0.4.0 packages
are public, but the signed GitHub Release was not completed. Use
[0.4.1](docs/releases/0.4.1.md) only after both registries, their consumer proofs
and the signed GitHub Release have been verified.
[MIT](LICENSE) applies to maintainer-owned material in this candidate; see
[third-party notices](THIRD-PARTY-NOTICES.md) for exceptions and prior releases.
See [0.4.7 bound JWT decoder use](docs/releases/0.4.7.md),
[0.4.6 stock JWT decoder inspection](docs/releases/0.4.6.md),
[0.4.5 dependency call inspection and faster qualification](docs/releases/0.4.5.md),
[0.4.4 bounded dependency inspection](docs/releases/0.4.4.md),
[0.4.3 Spring registrations and MVC dispatch](docs/releases/0.4.3.md),
[0.4.2 verifier compatibility](docs/releases/0.4.2.md),
[0.4.0 opt-in conformance](docs/releases/0.4.0.md),
[0.3.3 build-once promotion](docs/releases/0.3.3.md),
[0.3.2 advisory regressions and qualification reconciliation](docs/releases/0.3.2.md),
[0.3.1 Cedar boundary and lifecycle fixes](docs/releases/0.3.1.md), and the
[0.3.0 deployment-guard fix and connection budget](docs/releases/0.3.0.md).
The [0.2.0 latency exception](docs/releases/0.2.0.md) remains historical evidence;
the original three-total-connection timing gate did not pass.
