# SK006: Spring framework boundary

The [framework Invoker consumer](../taxi-generator/src/it/framework/pom.xml) resolves a separate Maven Central graph. It uses Boot 4.1.4, Spring Framework 7.0.12, Spring Security 7.1.4, Spring Data 4.1.4 and Modulith 2.1.1. This does not upgrade the producer or replace the Boot 4.1.0 controls. Reproduce with Java 25:

```sh
./mvnw -B -ntp -pl taxi-generator -am clean verify -Dinvoker.test=framework
```

## What was reviewed

The original 0.4.3 fixture resolved 151 runtime entries, excluding its test driver. The expanded 0.4.4 fixture resolves 155. Of these, 56 implementation JARs are identified by exact SHA-256 in [FrameworkApi](../taxi-generator/src/main/java/io/github/gmcnicol/taxi/FrameworkApi.java). A filename, group, version or package is never sufficient. The rest pass through normal dependency inspection. The 72 `META-INF/spring.factories` and `META-INF/spring/*.imports` resources in the reviewed set include test-slice metadata, not 72 live Application operations.

- All 43 registration resources in the previous 39 implementation families matched byte-for-byte in the new graph, including the loader's JAR mode tools. Compare resources by artifact and entry name, not ZIP order. The existing supported-call predicate selected the same 316 public owner/name/JVM descriptor triples in both sets before the filter additions. This compares API shape, not semantic equivalence.
- The other 29 resources cover Spring Data repository discovery, collection and web conversion, JPA factories and proxies, Hibernate bootstrap, validation, OAuth2 resource server configuration, Thymeleaf rendering and Modulith. Test-slice imports do not authorise runtime callbacks. ORM factory and transaction infrastructure can flush, commit and roll back. AspectJ infrastructure can install asynchronous, cache and transaction advice. None grants Application code a write role, permission to invoke arbitrary repository methods or authority to disclose a result.
- The resource-server filters can authenticate, save a security context and continue the chain. `GenericFilterBean` initialises the filter; `OncePerRequestFilter` can invoke `doFilterInternal`. Only their no-argument constructors were added to the supported calls. Application filter bodies remain inspected. Arbitrary downstream filter-chain dispatch and dynamic bean lookup are not accepted by this change.
- Modulith's runtime starts Application module initializers at `ApplicationStartedEvent`. Moments schedules calendar events; observability listens to events and records metrics; the actuator endpoint exposes a module description. `ApplicationModuleInitializer.initialize`, filter callbacks and existing event/scheduled entry points are inspection roots, including dependency implementations. Framework registration is not Application admission. No new permission to publish events, schedule opaque work, export data or invoke a module by name is implied.

## Optional beans and inspection budgets

The 0.4.4 fixture adds `spring-messaging` and `spring-context-support` 7.0.12, Jackson Databind and Core 2.21.9 and Jakarta Mail API 2.1.5. It excludes the redundant AOP Alliance API from the Modulith observability dependency because Spring AOP already supplies it. Duplicate definitions remain a separate refusal, not a way to save budget.

On the public fixture without Application code, the original expansion retained 344 classes (1,970,509 bytes) before a 37,801-byte `BeanSerializerFactory` exceeded the aggregate limit in one replay. The next class varies with traversal order. Removing only the Messaging seeds still exhausted the class budget through logging. Removing only the Context Support seeds still exhausted the byte budget through Jackson. Neither result establishes a fault in the named library.

The two optional JARs contain no `spring.factories` or Spring `.imports` registrations. Their `spring/aot.factories` entries register native-image hints for mail and Quartz, and a bean registration AOT processor for RSocket; they do not start a broker or scheduler in the JVM fixture. The [exact digests and callback owners](../taxi-generator/src/main/java/io/github/gmcnicol/taxi/FrameworkApi.java) are separate from `IMPLEMENTATIONS`. Inspection of their 7.0.12 sources and compiled headers identified these potential roots:

- **Messaging (6):** the destination resolver and handler factory initialise delegates. The two abstract method handlers discover and invoke handlers. The abstract broker configuration declares channels, converters and scheduling beans. The user registry listener starts or cancels periodic broadcasts on broker availability. None of these callbacks is an unconditional startup registration merely because the JAR is present.
- **Context Support (15):** six cache classes can acquire or close providers, install interception and defer mutations to transaction completion. Seven Quartz classes construct triggers, invoke methods, configure jobs and manage threads and scheduler storage. Mail MIME mapping and the FreeMarker factory load resources. These effects require configured beans or imports; they are not authorised operations.

[DependencyBoundary](../taxi-generator/src/main/java/io/github/gmcnicol/taxi/DependencyBoundary.java) still indexes all 440 class headers in those two JARs. Only the listed implicit roots can be deferred. External subtypes are queued, ambiguous roots are never deferred, and an edge into either module restores its group. Checks include method and field declarations, class literals, annotation references, explicit component scans and cache enablement. An altered JAR gets ordinary inspection. No package, coordinate, method or effect is trusted by this rule.

The Invoker test fork has a 384 MiB maximum Java heap and a 120-second timeout. These are test ceilings, not a prediction for other consumers. The fixture checks the inactive graph, activation by declaration, class literal and cache configuration, and a same-name callback replacement with and without a write. [DependencyBoundaryTests](../taxi-generator/src/test/java/io/github/gmcnicol/taxi/DependencyBoundaryTests.java) independently force aggregate byte, class and method limits, corrupt class data and duplicate definitions. Any incomplete inspection fails before an operation verdict.

## Dependency call edges

Application methods and implicit registrations remain roots. Starting with 0.4.5, ordinary calls select the owner, name and JVM descriptor, including inherited targets and overrides for virtual dispatch. A class reference retains initialisation, not every overload. Local allocations retain their constructors and invoked methods. Arguments, returns, field and array stores, captured receivers and constructor references can expose objects outside the immediate call. The verifier conservatively retains their instance callbacks, including inherited behaviour. If a parent exposes `this`, both existing and later reached receivers must be checked.

The Invoker fixture also compiles two independent single-call Applications. Each empty control uses one resolved JAR and retains no dependency classes. These JARs are test dependencies, not additions to the qualified Spring graph.

- Sentry 8.16.0: `Sentry.captureException` is an external telemetry destination. Direct capture is refused with SK003, not authorised by the library's presence.
- ArchUnit 1.4.2: `DescribedPredicate.describe` returns a predicate whose `test` delegates to a stored `Predicate`. The verifier cannot establish the receiver across the field. SK006 names the callback rather than exhausting the graph. This is not approval of the factory.

[DependencyBoundaryTests](../taxi-generator/src/test/java/io/github/gmcnicol/taxi/DependencyBoundaryTests.java) change the dependency under the same compiled caller. Dormant static and instance overloads do not spend the method budget. A reached oversized method, ambiguous class, malformed bytecode or exhausted graph still fails. Initialiser, direct, method-reference and escaping callback writes must fail SK002.

## Stock JWT decoder construction

Starting with 0.4.6, SK006 accepts this direct construction on the reviewed Spring Security 7.1.4 graph:

```java
static NimbusJwtDecoder decoder(String uri) {
    return NimbusJwtDecoder.withJwkSetUri(uri).build();
}
```

The verifier checks both JVM signatures and requires the fresh factory result to be the only receiver of the immediately following `build()`. The reviewed String constructor binds three callbacks: the URI function returns the supplied string, the default algorithm function returns the singleton RS256 set and the processor customizer does nothing. The other constructor accepts functions from outside. A builder loaded from a field, merged from different paths, stored for later, passed through a customizer or obtained through an indirect factory does not have this proof. Use the direct form only if the defaults already meet your requirements. Do not remove required validation or customization to pass this check.

`FrameworkApi.DECODER_DEPENDENCIES` pins the 15 mandatory compile/runtime JARs resolved from `spring-security-oauth2-jose` under the fixture's Boot 4.1.4 dependency management. These include OAuth2 Core and JOSE 7.1.4, Nimbus JOSE + JWT 10.9.1 and Spring Framework 7.0.12. Missing, changed or shadowed implementations invalidate the construction. The pins do not grant other calls framework status. The verifier still checks surrounding Application operations, including a JDBC write after construction.

The fixture compiles the caller and inspects its bytecode. It never runs the decoder, fetches keys or processes a token. This is not approval of the URI, credentials, JWT validation policy or optional providers.

## Bound JWT decoder use

Starting with 0.4.7, [DecoderBindings](../taxi-generator/src/main/java/io/github/gmcnicol/taxi/DecoderBindings.java) also checks `decode(String)` on that fresh result. A local variable may have type `JwtDecoder` or `NimbusJwtDecoder`: the bytecode must identify one stock builder result, not a parameter, a choice of implementations or a claim about the declared type. This avoids treating an unrelated `SupplierJwtDecoder` as the receiver.

For constructor injection, make the wiring visible, for example inside a Spring configuration:

```java
static final class Reader {
    private final JwtDecoder decoder;

    private Reader(JwtDecoder decoder) {
        this.decoder = decoder;
    }

    Jwt read(String token) {
        return decoder.decode(token);
    }
}

@Bean
static Reader reader(String uri, String issuer) {
    var decoder = NimbusJwtDecoder.withJwkSetUri(uri).build();
    decoder.setJwtValidator(JwtValidators.createDefaultWithIssuer(issuer));
    return new Reader(decoder);
}
```

Supply the trusted URI and issuer from your configuration. The verifier requires an unannotated final Application class with one private, unannotated `JwtDecoder` constructor. It must assign its argument directly to the private final, unannotated field. Every constructor call must pass a fresh decoder from an inspected Application `@Bean` method. A constructor reference, another caller with an unknown argument or implicit container selection is not binding evidence.

The reviewed issuer factory composes Spring's defaults with issuer validation. For additional validation, the supported form is `new DelegatingOAuth2TokenValidator<>(JwtValidators.createDefaultWithIssuer(issuer), new Check())` as the argument to `setJwtValidator`. Use a fresh varargs array with directly constructed Application implementations of `OAuth2TokenValidator<Jwt>`. The verifier inspects their typed methods and compiler bridges. The bridge cast does not invoke every claim accessor. A stored or unknown validator is not a substitute. The fixture pairs a benign check with a JDBC write inside the same callback; the latter fails SK002.

This is a static dispatch check, not a test of token validity. The pinned decoder still parses and processes the token, converts claims and runs the configured validators at runtime. Key retrieval, logging and validation remain Spring Security's responsibility. Other factories, configuration hooks, claim operations and validation policies are not approved by these call sites. Keep required security controls even when a different wiring pattern cannot be verified.

## Controls and limits

[FrameworkTests](../taxi-generator/src/it/framework/src/test/java/io/github/gmcnicol/taxi/FrameworkTests.java) sends the resolved runtime graph through the staged verifier. The positive controls use a controller, HTML escaping, concrete mappings and an Application filter. A module initializer inserting a row must fail SK002. An unknown bean lookup and a same-name replacement JAR adding an automatic registration must fail SK006. Existing dependency and release tests constrain writes and protected output independently.

This is a bounded binary and dispatch review, not a claim that every optional auto-configuration runs, that every combination of dependencies has been exercised, or that a particular consumer passes. Requalify changed binaries against the registration inventory, supported operations and positive and negative controls. Do not raise graph limits or accept new hashes to silence a finding.
