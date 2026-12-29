# Taxi generator reference

The Maven goal runs in `generate-sources`, compiles the Kernel standard schema with all local and imported Taxi, validates the supported subset, atomically replaces its output, registers Java sources, and packages the Semantic Index and publication resources. Runtime and plugin versions must match exactly.

The generator deliberately uses the Taxi compiler as the front-end. Taxi owns parsing, import compilation, language validation, compiler diagnostics, and the `TaxiDocument` seam. The Kernel plugin owns only the Kernel-specific layer over that document: Java bindings, semantic descriptors, implementation slots, the closed transport registry, Semantic Index, publication bundle, and Kernel subset checks. It must not introduce a parallel Taxi parser or a second schema model.

## Opt-in Application conformance

After configuring an Application once, use the same command locally or in CI:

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

The shared test library is currently reactor-only. Run a configured example from
this checkout with Java 25 and Docker:

```sh
./mvnw -pl applications/ledgerling -am verify -Dkernel.conformance=true -Dinvoker.skip=true
```

The flag cannot activate a plugin that is not installed in the build. With this
version of `generate`, requesting checks without binding `conformance` fails.
Use `verify`, not `package`, to execute the check.

### Checks and limits

- **SK001–SK003:** inspect compiled Application methods, including lambda bodies.
  Reject direct projector or candidate-write calls, recognised JDBC, Spring JDBC,
  Spring Data and JPA mutations outside bound projector lambdas or workflow-data
  callbacks, and recognised raw query paths reachable from Spring MVC mappings.
  Private write helpers must be exclusive to approved callbacks. A Kernel call
  elsewhere does not excuse a second write.
- **SK004/SK008:** compare the compiled Semantic Index with this run's generated
  bytes, check generated classes, slot bindings and matching dependency versions.
- **SK009:** match shared contract tests implemented by the Application against
  current Surefire/Failsafe XML reports. Use standard report locations and JUnit
  method names. Missing, failed, skipped or stale required cases fail the build.

This is a structural check and test-result check, not complete proof of all nine
rules. It does not infer business meaning, trace arbitrary reflection, dynamic SQL,
database triggers or every external destination, prove data lifecycle coverage,
or authenticate reports or release artefacts. An endpoint-to-query path requires
review even if the endpoint does not return the queried values. The CRM fixture
intentionally remains a failing example when enabled: `CrmContactQueries.create`
performs a direct domain write.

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
