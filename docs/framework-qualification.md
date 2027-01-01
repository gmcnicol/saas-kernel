# SK006: Spring framework boundary

The [framework Invoker consumer](../taxi-generator/src/it/framework/pom.xml) resolves a separate Maven Central graph. It uses Boot 4.1.4, Spring Framework 7.0.12, Spring Security 7.1.4, Spring Data 4.1.4 and Modulith 2.1.1. This does not upgrade the producer or replace the Boot 4.1.0 controls. Reproduce with Java 25:

```sh
./mvnw -B -ntp -pl taxi-generator -am clean verify -Dinvoker.test=framework
```

## What was reviewed

The fixture resolves 151 runtime entries, excluding its test driver. Of these, 56 implementation JARs are identified by exact SHA-256 in [FrameworkApi](../taxi-generator/src/main/java/io/github/gmcnicol/taxi/FrameworkApi.java). A filename, group, version or package is never sufficient. The rest pass through normal dependency inspection. The 72 `META-INF/spring.factories` and `META-INF/spring/*.imports` resources in the reviewed set include test-slice metadata, not 72 live Application operations.

- All 43 registration resources in the previous 39 implementation families matched byte-for-byte in the new graph, including the loader's JAR mode tools. Compare resources by artifact and entry name, not ZIP order. The existing supported-call predicate selected the same 316 public owner/name/JVM descriptor triples in both sets before the filter additions. This compares API shape, not semantic equivalence.
- The other 29 resources cover Spring Data repository discovery, collection and web conversion, JPA factories and proxies, Hibernate bootstrap, validation, OAuth2 resource server configuration, Thymeleaf rendering and Modulith. Test-slice imports do not authorise runtime callbacks. ORM factory and transaction infrastructure can flush, commit and roll back. AspectJ infrastructure can install asynchronous, cache and transaction advice. None grants Application code a write role, permission to invoke arbitrary repository methods or authority to disclose a result.
- The resource-server filters can authenticate, save a security context and continue the chain. `GenericFilterBean` initialises the filter; `OncePerRequestFilter` can invoke `doFilterInternal`. Only their no-argument constructors were added to the supported calls. Application filter bodies remain inspected. Arbitrary downstream filter-chain dispatch and dynamic bean lookup are not accepted by this change.
- Modulith's runtime starts Application module initializers at `ApplicationStartedEvent`. Moments schedules calendar events; observability listens to events and records metrics; the actuator endpoint exposes a module description. `ApplicationModuleInitializer.initialize`, filter callbacks and existing event/scheduled entry points are inspection roots, including dependency implementations. Framework registration is not Application admission. No new permission to publish events, schedule opaque work, export data or invoke a module by name is implied.

## Controls and limits

[FrameworkTests](../taxi-generator/src/it/framework/src/test/java/io/github/gmcnicol/taxi/FrameworkTests.java) sends the resolved runtime graph through the staged verifier. The positive controls use a controller, HTML escaping, concrete mappings and an Application filter. A module initializer inserting a row must fail SK002. An unknown bean lookup and a same-name replacement JAR adding an automatic registration must fail SK006. Existing dependency and release tests constrain writes and protected output independently.

This is a bounded binary and dispatch review, not a claim that every optional auto-configuration runs, that every combination of dependencies has been exercised, or that a particular consumer passes. Requalify changed binaries against the registration inventory, supported operations and positive and negative controls. Do not raise graph limits or accept new hashes to silence a finding.
