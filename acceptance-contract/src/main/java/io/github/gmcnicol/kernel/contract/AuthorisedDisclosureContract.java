package io.github.gmcnicol.kernel.contract;

import static org.assertj.core.api.Assertions.*;
import io.github.gmcnicol.kernel.application.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/** Public final-release seam, real source/authority fixtures and recording external sinks only. */
public interface AuthorisedDisclosureContract<P> {
    enum Change { REVOKE, AUTHORITY, AUTHORITY_VALUES, VALUE, IDENTITY, WITHDRAW, REVISION, DEPENDENCY,
        ADD_CONTRIBUTOR, SECOND_IDENTITY, SECOND_VALUE, EXPIRED_AUTHORITY, MALFORMED_AUTHORITY, MISSING_AUTHORITY }
    record Fixture<P>(ReadRequest<P> request, ReadSource<P> source, Consumer<Change> change, String json) {}
    AuthorisedDisclosures disclosures();
    Fixture<P> disclosureFixture();
    org.springframework.jdbc.core.JdbcTemplate disclosureDatabase();
    void advanceDisclosureClock(long seconds);
    void inDisclosureTransaction(Runnable work);
    default AuthorisedDisclosures.Formatter<P> json() {
        return (views, out) -> out.write(new tools.jackson.databind.json.JsonMapper().writeValueAsBytes(views));
    }
    default String text(DisclosureBytes bytes) { return new String(bytes.copy(), StandardCharsets.UTF_8); }

    @ContractListener.Cases({"purpose", "tenant", "principal", "scope", "fields", "bundle", "policy", "missing"})
    @org.junit.jupiter.api.TestFactory default java.util.stream.Stream<org.junit.jupiter.api.DynamicTest> lineageRejectsDifferentTrustedReleaseContext() {
        return java.util.stream.Stream.of("purpose", "tenant", "principal", "scope", "fields", "bundle", "policy", "missing")
                .map(mode -> org.junit.jupiter.api.DynamicTest.dynamicTest(mode, () -> {
                    var f = disclosureFixture(); var r = f.request();
                    var prepared = disclosures().prepare(r, f.source(), "export", Duration.ofSeconds(30));
                    var current = mode.equals("missing") ? null : new ReadRequest<P>(
                            mode.equals("tenant") ? r.tenantId() + "-other" : r.tenantId(),
                            mode.equals("principal") ? new Principal(r.principal().type(), "other") : r.principal(),
                            mode.equals("scope") ? otherScope(r.scope()) : r.scope(), r.type(),
                            mode.equals("fields") ? Set.of() : r.fields(),
                            mode.equals("bundle") ? "stale" : r.bundleId(), mode.equals("policy") ? "stale" : r.bundleChecksum(), r.limits());
                    var sink = new ArrayList<DisclosureBytes>();
                    assertThatThrownBy(() -> disclosures().send(prepared, current, mode.equals("purpose") ? "assistant" : "export", f.source(), json(), sink::add))
                            .isExactlyInstanceOf(AuthorisationDeniedException.class).hasMessage("Authorisation denied").hasNoCause();
                    assertThat(sink).isEmpty();
                }));
    }
    private static <I> TypedSubject<I> otherScope(TypedSubject<I> scope) {
        return new TypedSubject<>(scope.type(), scope.type().fromExternalId("other"));
    }

    @Test default void lifetimeIsBoundedAndExpiryIsCheckedAfterFormatting() {
        var f = disclosureFixture();
        for (var lifetime : Arrays.asList(null, Duration.ZERO, Duration.ofSeconds(-1), Duration.ofSeconds(301))) {
            assertThatThrownBy(() -> disclosures().prepare(f.request(), f.source(), "export", lifetime))
                    .isExactlyInstanceOf(AuthorisationDeniedException.class).hasNoCause();
        }
        for (var purpose : Arrays.asList(null, "", " ", "private\ncontext", "x".repeat(129))) {
            assertThatThrownBy(() -> disclosures().prepare(f.request(), f.source(), purpose, Duration.ofSeconds(30)))
                    .isExactlyInstanceOf(AuthorisationDeniedException.class).hasNoCause();
        }
        var prepared = disclosures().prepare(f.request(), f.source(), "export", Duration.ofSeconds(30));
        var sink = new ArrayList<DisclosureBytes>();
        assertThatThrownBy(() -> disclosures().send(prepared, f.request(), "export", f.source(), (views, out) -> {
            json().format(views, out); advanceDisclosureClock(30);
        }, sink::add)).isExactlyInstanceOf(AuthorisationDeniedException.class).hasNoCause();
        assertThat(sink).isEmpty();
    }

    @Test default void releaseRejectsCallerTransactionsAndNeverKeepsOneAcrossNetworkIO() {
        var f = disclosureFixture();
        var prepared = disclosures().prepare(f.request(), f.source(), "export", Duration.ofSeconds(30));
        var sink = new ArrayList<DisclosureBytes>();
        inDisclosureTransaction(() -> {
            assertThatThrownBy(() -> disclosures().send(prepared, f.request(), "export", f.source(), json(), sink::add))
                    .isExactlyInstanceOf(AuthorisationDeniedException.class).hasNoCause();
            assertThatThrownBy(() -> disclosures().derive(prepared, f.request(), "export", f.source(), json(), (bytes, out) -> sink.add(bytes)))
                    .isExactlyInstanceOf(AuthorisationDeniedException.class).hasNoCause();
        });
        assertThat(sink).isEmpty();
        disclosures().send(prepared, f.request(), "export", f.source(), json(), bytes -> {
            assertThat(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(org.springframework.transaction.support.TransactionSynchronizationManager.getResourceMap()).isEmpty();
            sink.add(bytes);
        });
        assertThat(sink).hasSize(1);
    }

    @Test default void staleContributingSourcesNeverReachEvenTheApplicationFormatter() {
        for (var change : List.of(Change.VALUE, Change.IDENTITY, Change.WITHDRAW, Change.REVISION, Change.AUTHORITY)) {
            var f = disclosureFixture();
            var prepared = disclosures().prepare(f.request(), f.source(), "export", Duration.ofSeconds(30));
            f.change().accept(change);
            var formatted = new ArrayList<String>(); var sink = new ArrayList<DisclosureBytes>();
            assertThatThrownBy(() -> disclosures().send(prepared, f.request(), "export", f.source(), (views, out) -> {
                formatted.add("called"); json().format(views, out);
            }, sink::add)).isExactlyInstanceOf(AuthorisationDeniedException.class).hasNoCause();
            assertThat(formatted).as("do not replace original lineage: %s", change).isEmpty();
            assertThat(sink).isEmpty();
        }
    }

    @Test default void effectiveValuesRemainBoundEvenWhenResolverIncorrectlyReusesItsRevision() {
        var f = disclosureFixture();
        var prepared = disclosures().prepare(f.request(), f.source(), "export", Duration.ofSeconds(30));
        f.change().accept(Change.AUTHORITY_VALUES);
        var sink = new ArrayList<DisclosureBytes>();
        assertThatThrownBy(() -> disclosures().send(prepared, f.request(), "export", f.source(), json(), sink::add))
                .isExactlyInstanceOf(AuthorisationDeniedException.class).hasNoCause();
        assertThat(sink).isEmpty();
    }

    @Test default void assistantAndSeparateExportUseOnlyImmutableFilteredViewsAndOpaqueHandles() throws Exception {
        var f = disclosureFixture();
        var prepared = disclosures().prepare(f.request(), f.source(), "assistant", Duration.ofSeconds(30));
        var sent = new ArrayList<String>();
        var response = disclosures().derive(prepared, f.request(), "assistant", f.source(), (views, out) -> {
            assertThatThrownBy(views::clear).isInstanceOf(UnsupportedOperationException.class);
            json().format(views, out);
        }, (context, out) -> {
            sent.add(text(context));
            Arrays.fill(context.copy(), (byte) 'X');
            assertThat(text(context)).isEqualTo(f.json());
            out.write("safe answer".getBytes(StandardCharsets.UTF_8));
        });
        disclosures().send(response, f.request(), "assistant", f.source(), bytes -> sent.add(text(bytes)));
        assertThat(sent).containsExactly(f.json(), "safe answer");
        var export = disclosures().prepare(f.request(), f.source(), "export", Duration.ofSeconds(30));
        disclosures().send(export, f.request(), "export", f.source(), json(), bytes -> sent.add(text(bytes)));
        assertThat(sent.getLast()).isEqualTo(f.json());
        var mapper = new tools.jackson.databind.json.JsonMapper();
        assertThat(mapper.writeValueAsString(prepared)).isEqualTo("\"PreparedDisclosure[redacted]\"");
        assertThat(mapper.writeValueAsString(response)).isEqualTo("\"DerivedDisclosure[redacted]\"");
        assertThat(prepared.toString()).isEqualTo("PreparedDisclosure[redacted]");
        assertThat(response.toString()).isEqualTo("DerivedDisclosure[redacted]");
    }

    @Test default void replayAndBoundedChunksAlwaysRevalidateAndAlreadyDeliveredBytesRemainDelivered() {
        var f = disclosureFixture();
        var prepared = disclosures().prepare(f.request(), f.source(), "export", Duration.ofSeconds(30));
        var delivered = new ArrayList<String>();
        disclosures().send(prepared, f.request(), "export", f.source(), json(), bytes -> delivered.add(text(bytes)));
        disclosures().send(prepared, f.request(), "export", f.source(), json(), bytes -> {
            delivered.add(text(bytes)); f.change().accept(Change.REVOKE);
        });
        assertThatThrownBy(() -> disclosures().send(prepared, f.request(), "export", f.source(), json(), bytes -> delivered.add(text(bytes))))
                .isExactlyInstanceOf(AuthorisationDeniedException.class).hasNoCause();
        assertThat(delivered).containsExactly(f.json(), f.json());
    }

    @ContractListener.Cases({"VALUE", "IDENTITY", "WITHDRAW", "REVISION", "AUTHORITY", "DEPENDENCY"})
    @org.junit.jupiter.api.TestFactory default java.util.stream.Stream<org.junit.jupiter.api.DynamicTest> bufferedAnswersAreNeverPromotedToNewSourceLineage() {
        return java.util.stream.Stream.of(Change.VALUE, Change.IDENTITY, Change.WITHDRAW, Change.REVISION, Change.AUTHORITY, Change.DEPENDENCY)
                .map(change -> org.junit.jupiter.api.DynamicTest.dynamicTest(change.name(), () -> {
                    var f = disclosureFixture();
                    var prepared = disclosures().prepare(f.request(), f.source(), "assistant", Duration.ofSeconds(30));
                    var response = disclosures().derive(prepared, f.request(), "assistant", f.source(), json(), (context, out) -> {
                        assertThat(text(context)).isEqualTo(f.json());
                        f.change().accept(change); out.write("old answer".getBytes(StandardCharsets.UTF_8));
                    });
                    var delivered = new ArrayList<DisclosureBytes>();
                    assertThatThrownBy(() -> disclosures().send(response, f.request(), "assistant", f.source(), delivered::add))
                            .isExactlyInstanceOf(AuthorisationDeniedException.class).hasMessage("Authorisation denied").hasNoCause();
                    assertThat(delivered).isEmpty();
                }));
    }

    @Test default void failedDependenciesFormattingProvidersAndSinksNeverCreateUnsafeRetriesOrFallbacks() {
        var f = disclosureFixture();
        var prepared = disclosures().prepare(f.request(), f.source(), "assistant", Duration.ofSeconds(30));
        var delivered = new ArrayList<DisclosureBytes>();
        assertThatThrownBy(() -> disclosures().send(prepared, f.request(), "assistant", f.source(), (views, out) -> {
            json().format(views, out); throw new IllegalStateException("PRIVATE-FORMATTER");
        }, delivered::add)).isExactlyInstanceOf(AuthorisationDeniedException.class).hasMessage("Authorisation denied").hasNoCause();
        assertThatThrownBy(() -> disclosures().derive(prepared, f.request(), "assistant", f.source(), json(), (context, out) -> {
            out.write("PRIVATE-PARTIAL-ANSWER".getBytes(StandardCharsets.UTF_8)); throw new IllegalStateException("PRIVATE-PROVIDER");
        })).isExactlyInstanceOf(AuthorisationDeniedException.class).hasMessage("Authorisation denied").hasNoCause();
        assertThat(delivered).isEmpty();
        assertThatThrownBy(() -> disclosures().send(prepared, f.request(), "assistant", f.source(), json(), bytes -> {
            delivered.add(bytes); throw new IllegalStateException("PRIVATE-SINK");
        })).isExactlyInstanceOf(AuthorisationDeniedException.class).hasNoCause();
        assertThat(delivered).hasSize(1); // Bytes may already have escaped. No automatic retry/rollback fiction.
        f.change().accept(Change.DEPENDENCY);
        assertThatThrownBy(() -> disclosures().send(prepared, f.request(), "assistant", f.source(), json(), delivered::add))
                .isExactlyInstanceOf(AuthorisationDeniedException.class).hasNoCause();
        assertThat(delivered).hasSize(1);
    }

    @Test default void outputBudgetsAreStickyAndRetainedWritersCannotMutateBufferedAnswers() {
        var f = disclosureFixture(); var r = f.request();
        var request = new ReadRequest<>(r.tenantId(), r.principal(), r.scope(), r.type(), r.fields(), r.bundleId(), r.bundleChecksum(), new ReadLimits(128, 32, 128, 5000));
        var prepared = disclosures().prepare(request, f.source(), "assistant", Duration.ofSeconds(30));
        var delivered = new ArrayList<DisclosureBytes>();
        assertThatThrownBy(() -> disclosures().send(prepared, request, "assistant", f.source(), (views, out) -> {
            try { out.write(new byte[129]); } catch (AuthorisationDeniedException ignored) { }
        }, delivered::add)).isExactlyInstanceOf(AuthorisationDeniedException.class).hasNoCause();
        assertThatThrownBy(() -> disclosures().derive(prepared, request, "assistant", f.source(), json(), (context, out) -> {
            try { out.write(new byte[129]); } catch (AuthorisationDeniedException ignored) { }
        })).isExactlyInstanceOf(AuthorisationDeniedException.class).hasNoCause();
        assertThat(delivered).isEmpty();
        var retained = new ArrayList<java.io.OutputStream>();
        var response = disclosures().derive(prepared, request, "assistant", f.source(), json(), (context, out) -> {
            retained.add(out); out.write("answer".getBytes(StandardCharsets.UTF_8));
        });
        try { retained.getFirst().write("modified".getBytes(StandardCharsets.UTF_8)); } catch (Exception failure) { throw new AssertionError(failure); }
        disclosures().send(response, request, "assistant", f.source(), bytes -> assertThat(text(bytes)).isEqualTo("answer"));
    }

    @Test default void fabricatedOrMissingHandlesAndSourcesFailClosed() {
        var f = disclosureFixture();
        var prepared = disclosures().prepare(f.request(), f.source(), "export", Duration.ofSeconds(30));
        for (var handle : Arrays.asList(null, new AuthorisedDisclosures.Prepared<P>() {})) {
            assertThatThrownBy(() -> disclosures().send(handle, f.request(), "export", f.source(), json(), bytes -> fail("no send")))
                    .isExactlyInstanceOf(AuthorisationDeniedException.class).hasNoCause();
        }
        for (var handle : Arrays.asList(null, new AuthorisedDisclosures.Derived<P>() {})) {
            assertThatThrownBy(() -> disclosures().send(handle, f.request(), "export", f.source(), bytes -> fail("no send")))
                    .isExactlyInstanceOf(AuthorisationDeniedException.class).hasNoCause();
        }
        assertThatThrownBy(() -> disclosures().send(prepared, f.request(), "export", null, json(), bytes -> fail("no send")))
                .isExactlyInstanceOf(AuthorisationDeniedException.class).hasNoCause();
        assertThatThrownBy(() -> disclosures().prepare(null, f.source(), "export", Duration.ofSeconds(30)))
                .isExactlyInstanceOf(AuthorisationDeniedException.class).hasNoCause();
    }

    @Test default void preparedContextRetentionHasExplicitMetadataBounds() {
        var f = disclosureFixture(); var r = f.request();
        var oversized = new ReadRequest<>(r.tenantId(), new Principal(r.principal().type(), "x".repeat(4097)),
                r.scope(), r.type(), r.fields(), r.bundleId(), r.bundleChecksum(), r.limits());
        assertThatThrownBy(() -> disclosures().prepare(oversized, f.source(), "export", Duration.ofSeconds(30)))
                .isExactlyInstanceOf(AuthorisationDeniedException.class).hasNoCause();
        var oversizedRevision = new ReadSource<P>() {
            public String revision(java.sql.Connection c) { return "x".repeat(4097); }
            public void select(java.sql.Connection c, Consumer<ReadCandidate<P>> sink) throws Exception { f.source().select(c, sink); }
        };
        assertThatThrownBy(() -> disclosures().prepare(r, oversizedRevision, "export", Duration.ofSeconds(30)))
                .isExactlyInstanceOf(AuthorisationDeniedException.class).hasNoCause();
    }

    @Test default void everyContributorIdentityAndSelectedValueIsCheckedNotJustFirstOrJsonEquality() {
        for (var change : List.of(Change.SECOND_IDENTITY, Change.SECOND_VALUE)) {
            var f = disclosureFixture(); f.change().accept(Change.ADD_CONTRIBUTOR);
            var prepared = disclosures().prepare(f.request(), f.source(), "assistant", Duration.ofSeconds(30));
            var answer = disclosures().derive(prepared, f.request(), "assistant", f.source(), (views, out) -> {
                assertThat(views).hasSize(2); json().format(views, out);
            }, (context, out) -> out.write("answer using both".getBytes(StandardCharsets.UTF_8)));
            f.change().accept(change); // Same authoritative revision; identity change keeps selected JSON identical.
            assertThatThrownBy(() -> disclosures().send(answer, f.request(), "assistant", f.source(), bytes -> fail("no send")))
                    .isExactlyInstanceOf(AuthorisationDeniedException.class).hasNoCause();
        }
    }

    @Test default void missingMalformedAndExpiredCurrentContextsNeverMintOrReleaseAuthority() {
        for (var change : List.of(Change.EXPIRED_AUTHORITY, Change.MALFORMED_AUTHORITY, Change.MISSING_AUTHORITY)) {
            var f = disclosureFixture();
            var prepared = disclosures().prepare(f.request(), f.source(), "export", Duration.ofSeconds(30));
            f.change().accept(change);
            assertThatThrownBy(() -> disclosures().send(prepared, f.request(), "export", f.source(), json(), bytes -> fail("no send")))
                    .isExactlyInstanceOf(AuthorisationDeniedException.class).hasMessage("Authorisation denied").hasNoCause();
            assertThatThrownBy(() -> disclosures().prepare(f.request(), f.source(), "export", Duration.ofSeconds(30)))
                    .isExactlyInstanceOf(AuthorisationDeniedException.class).hasNoCause();
        }
    }

    default void checkDisclosureLogBoundary(java.util.function.Supplier<String> logs) {
        var f = disclosureFixture();
        var prepared = disclosures().prepare(f.request(), f.source(), "assistant", Duration.ofSeconds(30));
        var response = disclosures().derive(prepared, f.request(), "assistant", f.source(), json(), (context, out) -> {
            assertThat(text(context)).isEqualTo(f.json()); out.write("safe answer".getBytes(StandardCharsets.UTF_8));
        });
        disclosures().send(response, f.request(), "assistant", f.source(), bytes -> assertThat(text(bytes)).isEqualTo("safe answer"));
        assertThatThrownBy(() -> disclosures().send(prepared, f.request(), "assistant", f.source(), (views, out) -> {
            throw new IllegalStateException("PRIVATE-ERROR-VALUE");
        }, bytes -> fail("no send"))).isExactlyInstanceOf(AuthorisationDeniedException.class)
                .hasMessage("Authorisation denied").hasNoCause();
        assertThat(logs.get()).doesNotContain("PRIVATE-IDENTITY", "PRIVATE-NOTE", "PRIVATE-ERROR-VALUE", "STAFF-SECRET", "OTHER-REF", "CLIENT-REF", "FOREIGN-SECRET");
    }

    @Test default void sourceChangesDuringFormattingDiscardEveryBoundedRelease() {
        for (var change : List.of(Change.VALUE, Change.IDENTITY, Change.WITHDRAW, Change.REVISION)) {
            var f = disclosureFixture();
            var prepared = disclosures().prepare(f.request(), f.source(), "export", Duration.ofSeconds(30));
            var sink = new ArrayList<DisclosureBytes>();
            assertThatThrownBy(() -> disclosures().send(prepared, f.request(), "export", f.source(), (views, out) -> {
                json().format(views, out); f.change().accept(change);
            }, sink::add)).isExactlyInstanceOf(AuthorisationDeniedException.class).hasNoCause();
            assertThat(sink).isEmpty();
        }
    }

    @Test default void expiredProviderResultsAndDifferentPurposeCannotReachUserSinks() {
        var f = disclosureFixture();
        var prepared = disclosures().prepare(f.request(), f.source(), "assistant", Duration.ofSeconds(30));
        var response = disclosures().derive(prepared, f.request(), "assistant", f.source(), json(), (context, out) -> out.write("answer".getBytes(StandardCharsets.UTF_8)));
        assertThatThrownBy(() -> disclosures().send(response, f.request(), "export", f.source(), bytes -> fail("no send")))
                .isExactlyInstanceOf(AuthorisationDeniedException.class).hasNoCause();
        advanceDisclosureClock(30);
        assertThatThrownBy(() -> disclosures().send(response, f.request(), "assistant", f.source(), bytes -> fail("no send")))
                .isExactlyInstanceOf(AuthorisationDeniedException.class).hasNoCause();
    }

    @Test default void slowPreparationCannotReturnAlreadyExpiredLineage() {
        var f = disclosureFixture();
        var slow = new ReadSource<P>() {
            public String revision(java.sql.Connection c) throws Exception { return f.source().revision(c); }
            public void select(java.sql.Connection c, Consumer<ReadCandidate<P>> sink) throws Exception {
                f.source().select(c, sink); advanceDisclosureClock(30);
            }
        };
        assertThatThrownBy(() -> disclosures().prepare(f.request(), slow, "export", Duration.ofSeconds(30)))
                .isExactlyInstanceOf(AuthorisationDeniedException.class).hasNoCause();
    }

    @Test default void sourceDependenciesAndMissingRevisionNeverReleaseBufferedProviderResults() {
        var f = disclosureFixture();
        var prepared = disclosures().prepare(f.request(), f.source(), "assistant", Duration.ofSeconds(30));
        var response = disclosures().derive(prepared, f.request(), "assistant", f.source(), json(), (context, out) -> out.write("answer".getBytes(StandardCharsets.UTF_8)));
        for (var mode : List.of("missing-revision", "sql-error", "after-candidate")) {
            var broken = new ReadSource<P>() {
                public String revision(java.sql.Connection c) throws Exception {
                    return mode.equals("missing-revision") ? null : f.source().revision(c);
                }
                public void select(java.sql.Connection c, Consumer<ReadCandidate<P>> sink) throws Exception {
                    if (mode.equals("sql-error")) {
                        try (var q = c.prepareStatement("SELECT PRIVATE_MISSING_COLUMN FROM PRIVATE_MISSING_TABLE")) { q.execute(); }
                    } else {
                        f.source().select(c, sink); throw new IllegalStateException("PRIVATE-SOURCE-FAILURE");
                    }
                }
            };
            assertThatThrownBy(() -> disclosures().send(response, f.request(), "assistant", broken, bytes -> fail("no send")))
                    .isExactlyInstanceOf(AuthorisationDeniedException.class).hasMessage("Authorisation denied").hasNoCause();
        }
    }

    @Test default void slowFormattingCannotBypassTheProviderFence() {
        var f = disclosureFixture();
        var prepared = disclosures().prepare(f.request(), f.source(), "assistant", Duration.ofSeconds(30));
        var provider = new ArrayList<DisclosureBytes>();
        assertThatThrownBy(() -> disclosures().derive(prepared, f.request(), "assistant", f.source(), (views, out) -> {
            json().format(views, out);
            f.change().accept(Change.REVOKE);
        }, (bytes, out) -> provider.add(bytes))).isExactlyInstanceOf(AuthorisationDeniedException.class).hasNoCause();
        assertThat(provider).isEmpty();
    }

    @Test default void changedCurrentPolicyWhileAnswerIsBufferedBlocksUserOutputAndIndependentExport() {
        var f = disclosureFixture(); var r = f.request();
        var prepared = disclosures().prepare(r, f.source(), "assistant", Duration.ofSeconds(30));
        var export = disclosures().prepare(r, f.source(), "export", Duration.ofSeconds(30));
        var current = new java.util.concurrent.atomic.AtomicReference<>(r);
        var providerContexts = new ArrayList<String>();
        var answer = disclosures().derive(prepared, r, "assistant", f.source(), json(), (context, out) -> {
            providerContexts.add(text(context));
            current.set(new ReadRequest<>(r.tenantId(), r.principal(), r.scope(), r.type(), r.fields(),
                    r.bundleId(), "new-current-policy-pin", r.limits()));
            out.write("buffered answer under former policy".getBytes(StandardCharsets.UTF_8));
        });
        var delivered = new ArrayList<DisclosureBytes>();
        assertThatThrownBy(() -> disclosures().send(answer, current.get(), "assistant", f.source(), delivered::add))
                .isExactlyInstanceOf(AuthorisationDeniedException.class).hasMessage("Authorisation denied").hasNoCause();
        assertThatThrownBy(() -> disclosures().send(export, current.get(), "export", f.source(), json(), delivered::add))
                .isExactlyInstanceOf(AuthorisationDeniedException.class).hasMessage("Authorisation denied").hasNoCause();
        assertThat(providerContexts).containsExactly(f.json());
        assertThat(delivered).isEmpty();
    }

    @ContractListener.Cases({"file", "jul", "queue", "worker"})
    @org.junit.jupiter.api.TestFactory default java.util.stream.Stream<org.junit.jupiter.api.DynamicTest> boundedDestinations() {
        return java.util.stream.Stream.of("file", "jul", "queue", "worker").map(destination ->
                org.junit.jupiter.api.DynamicTest.dynamicTest(destination, () -> {
                    destinationAuthority(destination);
                    for (String change : List.of("purpose", "tenant", "actor", "source", "revoked", "expired")) {
                        var f = disclosureFixture();
                        var request = f.request();
                        var first = disclosures().prepare(request, f.source(), "presentation", Duration.ofSeconds(30));
                        var output = new ArrayList<DisclosureBytes>();
                        disclosures().send(first, request, "presentation", f.source(), json(), output::add);
                        assertThat(output.size() == 1 && text(output.getFirst()).equals(f.json())).isTrue();
                        try (var target = new DisclosureDestination(destination)) {
                            var before = new OperationState(disclosureDatabase());
                            target.denied(() -> disclosures().send(first, request, destination, f.source(), json(), target));
                            before.expect(Map.of());
                            var release = disclosures().prepare(request, f.source(), destination, Duration.ofSeconds(30));
                            var current = new ReadRequest<>(change.equals("tenant") ? request.tenantId() + "-other" : request.tenantId(),
                                    change.equals("actor") ? new Principal(request.principal().type(), "other") : request.principal(),
                                    request.scope(), request.type(), request.fields(), request.bundleId(), request.bundleChecksum(), request.limits());
                            Runnable send = () -> disclosures().send(release, request, destination, f.source(), json(), target);
                            target.deliver(send, f.json());
                            before.expect(Map.of());
                            switch (change) {
                                case "source" -> f.change().accept(Change.VALUE);
                                case "revoked" -> f.change().accept(Change.REVOKE);
                                case "expired" -> advanceDisclosureClock(31);
                            }
                            var afterChange = new OperationState(disclosureDatabase());
                            target.denied(() -> disclosures().send(release, current,
                                    change.equals("purpose") ? "other" : destination, f.source(), json(), target));
                            afterChange.expect(Map.of());
                            assertThat(output.size()).isOne();
                        }
                    }
                }));
    }

    private void destinationAuthority(String kind) throws Exception {
        var f = disclosureFixture();
        var request = f.request();
        var clock = new EffectiveCapabilityContract.TestClock();
        var until = clock.instant().plusSeconds(10);
        var before = new OperationState(disclosureDatabase());
        try (var first = new DisclosureDestination(kind); var second = new DisclosureDestination(kind)) {
            var primary = new ReviewedDelivery<>(disclosures(), f.source(), first, clock);
            var secondary = new ReviewedDelivery<>(disclosures(), f.source(), second, clock);
            primary.grant(request, "export", until);
            var original = primary.prepare(request, "export");
            first.deliver(() -> primary.send(original, request, "export", json()), f.json());
            second.denied(() -> secondary.prepare(request, "export"));
            second.denied(() -> secondary.send(original, request, "export", json()));

            // Same actor, purpose, mechanism and expiry. Even two valid grants are not interchangeable.
            secondary.grant(request, "export", until);
            second.denied(() -> secondary.send(original, request, "export", json()));
            var separate = secondary.prepare(request, "export");
            second.deliver(() -> secondary.send(separate, request, "export", json()), f.json());
            first.denied(() -> primary.send(separate, request, "export", json()));
            second.denied(() -> secondary.send(separate, request, "other", json()));
            for (boolean tenant : List.of(true, false)) {
                var other = new ReadRequest<>(tenant ? request.tenantId() + "-other" : request.tenantId(),
                        tenant ? request.principal() : new Principal(request.principal().type(), "other"),
                        request.scope(), request.type(), request.fields(), request.bundleId(), request.bundleChecksum(), request.limits());
                second.denied(() -> secondary.prepare(other, "export"));
                second.denied(() -> secondary.send(separate, other, "export", json()));
            }
            second.denied(() -> secondary.send(separate, request, "export", (views, output) -> {
                json().format(views, output);
                secondary.revoke();
            }));
            Runnable retry = () -> secondary.send(separate, request, "export", json());
            second.denied(retry);
            secondary.grant(request, "export", until);
            clock.advanceSeconds(1);
            second.denied(retry);
            var replaced = secondary.prepare(request, "export");
            second.denied(() -> secondary.send(replaced, request, "export", (views, output) -> {
                json().format(views, output);
                secondary.grant(request, "export", until);
            }));
            var renewed = secondary.prepare(request, "export");
            second.denied(() -> secondary.send(renewed, request, "export", (views, output) -> {
                json().format(views, output);
                clock.advanceSeconds(9);
            }));
            second.denied(() -> secondary.send(renewed, request, "export", json()));
            second.denied(() -> secondary.prepare(request, "export"));
            first.expectIdle(1);
            second.expectIdle(1);
            before.expect(Map.of());

            primary.grant(request, "export", clock.instant().plusSeconds(10));
            var fresh = primary.prepare(request, "export");
            f.change().accept(Change.REVISION);
            var afterChange = new OperationState(disclosureDatabase());
            first.denied(() -> primary.send(fresh, request, "export", json()));
            second.expectIdle(1);
            afterChange.expect(Map.of());
        }
    }

    @Test default void delayedWorkerRetryRechecksTheOriginalLineageBeforeAnySecondEffect() {
        for (String mode : List.of("revoke", "source", "expired", "tenant", "actor")) {
            var f = disclosureFixture();
            var r = f.request();
            var prepared = disclosures().prepare(r, f.source(), "export", Duration.ofSeconds(30));
            var answer = disclosures().derive(prepared, r, "export", f.source(), json(), (bytes, out) -> {
                assertThat(text(bytes)).isEqualTo(f.json());
                out.write("PRIVATE-WORKER-ANSWER".getBytes(StandardCharsets.UTF_8));
            });
            var current = new java.util.concurrent.atomic.AtomicReference<>(r);
            var attempts = new ArrayList<String>();
            var delivered = new ArrayList<DisclosureBytes>();
            Runnable job = () -> disclosures().send(answer, current.get(), "export", f.source(), bytes -> {
                attempts.add("entered");
                if (attempts.size() == 1) throw new java.io.IOException("temporary outage");
                delivered.add(bytes);
            });
            var queue = new ArrayDeque<Runnable>();
            queue.add(job);
            assertThatThrownBy(queue.remove()::run).isExactlyInstanceOf(AuthorisationDeniedException.class).hasNoCause();
            assertThat(attempts).containsExactly("entered");
            queue.add(job);
            advanceDisclosureClock(mode.equals("expired") ? 30 : 1);
            switch (mode) {
                case "revoke" -> f.change().accept(Change.REVOKE);
                case "source" -> f.change().accept(Change.VALUE);
                case "tenant", "actor" -> current.set(new ReadRequest<>(
                        mode.equals("tenant") ? r.tenantId() + "-other" : r.tenantId(),
                        mode.equals("actor") ? new Principal(r.principal().type(), "other") : r.principal(),
                        r.scope(), r.type(), r.fields(), r.bundleId(), r.bundleChecksum(), r.limits()));
            }
            assertThatThrownBy(queue.remove()::run).isExactlyInstanceOf(AuthorisationDeniedException.class)
                    .hasMessage("Authorisation denied").hasNoCause();
            assertThat(attempts).as("no destination callback on retry: %s", mode).containsExactly("entered");
            assertThat(delivered).isEmpty();
            assertThat(queue).isEmpty();
        }
    }

    @Test default void bufferedProviderResponseCannotOutliveOriginalSourceAuthority() {
        var f = disclosureFixture();
        var prepared = disclosures().prepare(f.request(), f.source(), "assistant", Duration.ofSeconds(30));
        var providerContext = new ArrayList<String>();
        var response = disclosures().derive(prepared, f.request(), "assistant", f.source(), json(), (context, out) -> {
            providerContext.add(text(context));
            f.change().accept(Change.REVOKE);
            out.write("buffered provider answer".getBytes(StandardCharsets.UTF_8));
        });
        assertThat(providerContext).containsExactly(f.json());
        var user = new ArrayList<DisclosureBytes>();
        assertThatThrownBy(() -> disclosures().send(response, f.request(), "assistant", f.source(), user::add))
                .isExactlyInstanceOf(AuthorisationDeniedException.class).hasMessage("Authorisation denied").hasNoCause();
        assertThat(user).isEmpty();
    }
}
