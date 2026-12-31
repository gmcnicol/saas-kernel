# Taxi generator reference

The Maven goal runs in `generate-sources`, compiles the Kernel standard schema with all local and imported Taxi, validates the supported subset, atomically replaces its output, registers Java sources, and packages the Semantic Index and publication resources. Runtime and plugin versions must match exactly.

The generator deliberately uses the Taxi compiler as the front-end. Taxi owns parsing, import compilation, language validation, compiler diagnostics, and the `TaxiDocument` seam. The Kernel plugin owns only the Kernel-specific layer over that document: Java bindings, semantic descriptors, implementation slots, the closed transport registry, Semantic Index, publication bundle, and Kernel subset checks. It must not introduce a parallel Taxi parser or a second schema model.

## Opt-in Application conformance

After configuring an Application once and provisioning its [independently pinned profile](conformance-profiles.md), use the same command locally or in CI:

```sh
mvn verify -Dkernel.conformance=true
```

Omitting the flag or setting it to `false` runs no conformance checks. No CI setting
or production service is required. An enabled violation fails Maven directly.

This goal is available in the source reactor, **not in the published 0.3.3 plugin**.
Use the [Ledgerling POM](../applications/ledgerling/pom.xml) as an example. Keep
the existing `generate` execution and add the following execution under the same
plugin, with the runtime, generator and test-scoped
`io.github.gmcnicol:saas-kernel-acceptance-contract` at the same version:

```xml
<execution>
  <id>kernel-conformance</id>
  <phase>verify</phase>
  <goals><goal>conformance</goal></goals>
</execution>
```

Pass the generated module run ID to Surefire and, if used, Failsafe in their
respective plugin configurations. Do not set it on the command line.

```xml
<configuration>
  <systemPropertyVariables>
    <kernel.conformance.runId>${kernel.conformance.runId}</kernel.conformance.runId>
  </systemPropertyVariables>
</configuration>
```

The [test-only library](adr/0006-test-only-acceptance-library.md) joins the release set from 0.4.0. Check [release availability](releasing.md) before external adoption. Run a configured example from this
checkout with Java 25, Docker, the [native build prerequisites](getting-started.md) and the [Ledgerling fixture environment](conformance.md#run-the-controls):

```sh
./mvnw -pl applications/ledgerling -am verify -Dkernel.conformance=true -Dinvoker.skip=true
```

The flag cannot activate a plugin that is not installed in the build. With this
version of `generate`, requesting checks without binding `conformance` fails.
Use `verify`, not `package`, to execute the check.

### Checks and limits

- **SK001–SK004/SK006:** match generated slots to compiled Spring factories and
  callbacks. Trace known writes, eligibility decisions and protected outputs
  through helpers, method references and lambdas. A separate Kernel call cannot
  excuse a second mutation. The CRM example intentionally fails when enabled:
  `CrmContactQueries.create` writes directly and `all` returns raw data.
- **SK005/SK007:** use the test-only PostgreSQL contract for Application migrations,
  reviewed ownership, upgrades, pending and applied values, history and erasure.
- **SK008:** compare tested classes and resources with the final plain or Spring
  Boot JAR. Match producer bytes to the active reactor or supplied digests.
  For Boot executables, annotate the concrete opt-in storage suite with
  `@SpringBootTest(classes = MyApplication.class, useMainMethod = SpringBootTest.UseMainMethod.ALWAYS)`.
  Use the single class named by `Start-Class`, not an inferred test configuration.
- **SK009:** reconcile required contracts, protected HTTP routes, dynamic test
  cases and current JUnit Platform events with Surefire/Failsafe results.
  Missing, duplicate, skipped, changed or stale required proof fails verification.

See the [rule and test matrix](conformance.md) for reproducible commands,
`target/kernel-conformance/result.properties`, supported adapters and gaps.
A pass covers the checked paths, not all possible business behaviour.

## Java mapping

| Taxi | Java |
| --- | --- |
| named scalar | non-null record wrapper with `@JsonValue` |
| model | record |
| simple symbolic enum | enum |
| nullable field | `Optional<T>` |
| array | immutable `List<T>` |
| `String`, `Boolean`, `Int`, `Long`, `Decimal`, `Double` | boxed Java value |
| `Date`, `Time`, `DateTime`, `Instant` | `java.time` value |

`@Subject`, `@Contract`, `@ProjectedState`, `@Fact`, `@Event`, `@ActionService`, and `@Capability` generate typed descriptors/inventories and the applicable implementation slots. Candidate Payload role comes only from an Action operation input. `@Published` controls schema publication, not runtime authority.

Supported Services have named operations and supported parameter and return types. Ordinary Services are descriptions only. Action Services require exactly one named Candidate Payload and a non-empty Event array containing one Event model or a closed Event union.

Generation rejects invalid Java identifiers, generated-name collisions, record component collisions, inheritance, aliases, general unions, recursion, maps, intersections, streams, constraints, computed expressions, anonymous or partial models, lenient or object-valued enums, unsupported primitives, malformed roles, and invalid Action signatures. Taxi compiler linter findings remain Maven warnings. Errors include source, line, column, and the unsupported construct.

## Authorised-read output subset

Generated model-bound `READ_...` paths expose only scalar and nested scalar leaves
of generated Projection roots, including nullable scalars. General binding support
for immutable lists does **not** make lists selectable for ordinary reads: parent,
list (including scalar-list), recursive and whole structured-Fact output are closed.
No raw DTO assignment is an authorised result. Query paths reuse the same generated
leaf identity; Application SQL and Cedar query permissions remain authored, not generated.
See [reads](authorised-reads.md), [version labels](migration-to-typed.md#current-version-labels-not-interchangeable)
and the [packaged adoption consumer](../taxi-generator/src/it/adoption/README.md).

## Pinned imports

Every import needs exact bytes and a lowercase SHA-256. Maven imports must already be exact resolved project dependencies; the generator performs no repository or network lookup.

```xml
<imports>
  <import>
    <coordinate>com.example:shared-vocabulary:1.2.3</coordinate>
    <resource>META-INF/taxi/shared.taxi</resource>
    <checksum>0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef</checksum>
  </import>
  <import>
    <file>src/main/taxi-imports/local.taxi</file>
    <checksum>abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789</checksum>
  </import>
</imports>
```

Imported Taxi compiles in the same `TaxiDocument`; generated Java stays Application-local under `basePackage`. Exact imported source bytes are packaged below `META-INF/saas-kernel/imports`. List those generated import resources in the Semantic Pack manifest's `taxi-sources` when an Application uses imports.

Output is deterministic for identical inputs. The Semantic Index records source, dependency, generated class, tool version, role, relationship, shape, and implementation-slot identity with checksums. A clean rebuild removes stale generated output.
