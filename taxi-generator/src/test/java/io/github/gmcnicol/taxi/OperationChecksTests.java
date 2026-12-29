package io.github.gmcnicol.taxi;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import javax.tools.ToolProvider;
import org.apache.maven.plugin.MojoFailureException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Compile the changed behaviour, not a hand-constructed inventory. The Semantic Index stays fixed in each pair. */
class OperationChecksTests {
    @TempDir Path work;
    private final Properties index = new Properties();
    private static final String ROUTE = """
            package org.springframework.web.bind.annotation;
            @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) public @interface GetMapping { String[] path() default {}; }
            """;
    private static final String BEAN = """
            package org.springframework.context.annotation;
            @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) public @interface Bean {}
            """;
    private static final String MAPPED = """
            import org.springframework.web.bind.annotation.GetMapping;
            import io.github.gmcnicol.kernel.application.*;
            import java.sql.*;
            """;

    @Test void protectedRouteProofFollowsHelpersButNotPresentationOnlyRoutes() throws Exception {
        String source = MAPPED + """
                class View {
                    @GetMapping(path="/plain") String plain() { return "ok"; }
                    @GetMapping(path={%s}) Object view(Kernel kernel) { return load(kernel); }
                    private Object load(Kernel kernel) { return kernel.evaluate(null, java.time.Instant.now()).id(); }
                }
                """;
        var one = verify(source.formatted("\"/records/{key}\""));
        assertEquals(java.util.Set.of("HTTP:GET /records/{key}"), one.protectedRoutes());
        var many = verify(source.formatted("\"/first\", \"/second\""));
        var failure = assertThrows(MojoFailureException.class, many::protectedRoutes);
        assertTrue(failure.getMessage().startsWith("SK006:") && failure.getMessage().contains("View.view"));
    }

    @Test void evaluationIsNotAReleaseButReturningTheSameSourceOrItsCountIs() throws Exception {
        String view = MAPPED + """
                class View {
                    record Nested(String value) {}
                    private Nested load(Statement st) throws Exception {
                        return new Nested(st.executeQuery("select secret from customer").getString(1));
                    }
                    @GetMapping Object view(Kernel kernel, Statement statement, TypedSubject<String> subject,
                            ProjectionType<String, Nested> type, boolean alternative) throws Exception {
                        var nested = load(statement);
                        var snapshot = kernel.evaluate(new TypedProjectedState<>("tenant", subject, 1L, type, nested),
                                java.time.Instant.now());
                        %s
                        return snapshot.id();
                    }
                }
                """;
        verify(view.formatted(""));
        String raw = failure(view.formatted("if (alternative) return nested.value();"));
        assertTrue(raw.contains("SK003: View.load") && raw.contains("View.view return"), raw);
        assertFalse(raw.contains("secret"));
        String count = failure(view.formatted("""
                if (statement.executeQuery("select count(*) from customer").getLong(1) > 2) return "many";
                """));
        assertTrue(count.contains("SK003: View.view"), count);
    }

    @Test void formattingAuthorisedResultsDoesNotPermitAnotherSourceOrAnUnfencedSend() throws Exception {
        String view = MAPPED + """
                class View {
                    interface Destination { void send(String data); }
                    String format(Object data) { return "value: " + data; }
                    void relay(Destination out, String data) { out.send(data); }
                    @GetMapping String view(AuthorisedReads reads, ReadRequest<String> request,
                            ReadSource<String> source, Statement sql, Destination out) throws Exception {
                        var result = format(reads.many(request, source));
                        %s
                        return result;
                    }
                }
                """;
        assertTrue(verify(view.formatted("")).requiredContracts().contains("AuthorisationContract"));
        String direct = failure(view.formatted("relay(out, result);"));
        assertTrue(direct.contains("SK003:") && direct.contains("Destination.send") && direct.contains("View.view"), direct);
        String parallel = failure(view.formatted("relay(out, format(sql.executeQuery(\"select * from confidential\")));"));
        assertTrue(parallel.contains("SK003:") && parallel.contains("Destination.send"), parallel);
        assertFalse(parallel.contains("View.view return"), parallel);
        assertFalse(parallel.contains("confidential"), parallel);
    }

    @Test void followsOverloadsInterfaceDispatchAndMethodReferencesBehindAJob() throws Exception {
        String job = """
                import java.sql.*;
                interface Worker { void apply(Statement sql) throws Exception; }
                class Job implements Runnable {
                    Worker worker;
                    public void run() { try { worker.apply(null); } catch(Exception e) { throw new RuntimeException(e); } }
                }
                class Operation implements Worker {
                    public void apply(Statement sql) throws Exception {
                        java.util.concurrent.Callable<Integer> action = this::apply;
                        action.call();
                    }
                    int apply() throws Exception { %s }
                }
                """;
        verify(job.formatted("return 0;"));
        String message = failure(job.formatted("""
                Statement sql = null;
                return sql.executeUpdate("insert into history values ('must-not-appear')");
                """));
        assertTrue(message.contains("SK002: Operation.apply") && message.contains("Job.run") && message.contains("writes history"), message);
        assertFalse(message.contains("must-not-appear"));
    }

    @Test void rejectsDynamicReplacementAndUnresolvedSqlEvenWithNoNewModel() throws Exception {
        String dynamic = failure(MAPPED + """
                class Feature {
                    @GetMapping Object serve(java.lang.reflect.Method selected, Statement sql, String text) throws Exception {
                        sql.execute(text);
                        return selected.invoke(this);
                    }
                }
                """);
        assertTrue(dynamic.contains("SK006:") && dynamic.contains("Method.invoke") && dynamic.contains("Statement.execute"), dynamic);
    }

    @Test void matchesRealCallbackOperandsAndRejectsASecondConditionalOrDiscardedFactory() throws Exception {
        actionIndex();
        String factory = TYPES + """
                class Wiring {
                    private void write(TypedTransitionProvenance<State,Booked> event) {
                        try { Statement sql = null; sql.executeUpdate("insert into booking values (1)"); }
                        catch (SQLException e) { throw new IllegalStateException(e); }
                    }
                    %s @Bean TypedEventProjector<State,Booked> bind() {
                        var which = Actions.BOOK;
                        var other = Actions.OTHER;
                        var binding = which.bindProjector(Booked.TYPE, this::write);
                        return %s;
                    }
                    %s
                }
                """;
        verify(factory.formatted("", "binding", ""));
        assertTrue(failure(factory.formatted("", "null", "")).contains("SK004:"));
        assertTrue(failure(factory.formatted("@Conditional", "binding", "")).contains("SK006:"));
        assertTrue(failure(factory.formatted("", "binding", "@Bean TypedEventProjector<State,Booked> replacement() {return null;}"))
                .contains("unverified replacement"));
        assertTrue(failure(factory.formatted("", "binding", "void another() { write(null); }")).contains("SK002:"));
    }

    @Test void aSuppliedOfferIsNotAnIndependentProjectionDecision() throws Exception {
        actionIndex();
        index.setProperty("slot.0", "APPLICABILITY|demo.Actions.book");
        String policy = TYPES + """
                class View {
                    @Bean TypedApplicabilityPolicy<State> bind() {
                        return Actions.BOOK.bindApplicability((state, facts) -> state.open());
                    }
                    boolean show(TypedActionOffer<State, ?, ?> supplied) { return supplied.actionType() == Actions.BOOK; }
                    %s
                }
                """;
        verify(policy.formatted(""));
        String independent = failure(policy.formatted("boolean other(State state) { return state.open(); }"));
        assertTrue(independent.contains("SK004: bindings.demo.View.other") && independent.contains("eligibility"), independent);
        String forged = failure(policy.formatted("Object offer() { return new TypedActionOffer<>(java.util.UUID.randomUUID(), Actions.BOOK); }"));
        assertTrue(forged.contains("SK004:") && forged.contains("TypedActionOffer"), forged);
    }

    @Test void aLeaseNeedsAnIndependentReviewOfThisExactWorkerAndCannotApproveAnotherStatement() throws Exception {
        String source = """
                package org.springframework.jdbc.core;
                interface JdbcOperations { int update(String sql, Object... args); }
                class Job implements Runnable {
                    JdbcOperations db;
                    public void run() {
                        db.update("update queue set lease_owner = ?, lease_until = ? where tenant_id = ? and id = ? and lease_until < ?",
                                "worker", 2, "tenant", 1, 0);
                        %s
                    }
                }
                """;
        var checks = new ApplicationChecks(index, "bindings");
        Path classes = compile(source.formatted(""));
        assertThrows(MojoFailureException.class, () -> checks.verify(classes, null));
        String job = "org/springframework/jdbc/core/Job.class";
        String prefix = "v1|LEASE|org.springframework.jdbc.core.Job.run()V|queue|";
        Path review = Files.writeString(work.resolve("operations"), prefix + PackageCheck.sha256(classes.resolve(job)));
        checks.verify(classes, review);
        assertTrue(checks.requiredContracts().contains("StorageLifecycleContract"));
        Path changed = compile(source.formatted("db.update(\"insert into history values (?)\", 1);"));
        assertTrue(assertThrows(MojoFailureException.class, () -> checks.verify(changed, review)).getMessage().contains("SK006:"));
        Files.writeString(review, prefix + PackageCheck.sha256(changed.resolve(job)));
        String message = assertThrows(MojoFailureException.class, () -> checks.verify(changed, review)).getMessage();
        assertTrue(message.contains("SK002:") && message.contains("writes history"), message);
    }

    @Test void inheritedRepositoriesAndJpaAreNotTrustedWriters() throws Exception {
        String message = failure("""
                package org.springframework.data.repository;
                interface CrudRepository<T> { void save(T entity); long count(); }
                interface Base<T> extends CrudRepository<T> {}
                interface Items extends Base<String> {}
                class Screen {
                    @org.springframework.web.bind.annotation.GetMapping long count(Items items) { return items.count(); }
                    void write(Items items) { items.save("value"); }
                }
                """);
        assertTrue(message.contains("SK003:") && message.contains("Items.count") && message.contains("SK002:"), message);
        String jpa = failure("""
                package jakarta.persistence;
                interface EntityManager { void persist(Object entity); }
                class Screen { void write(EntityManager manager) { manager.persist(new Object()); } }
                """);
        assertTrue(jpa.contains("SK002:") && jpa.contains("EntityManager.persist"), jpa);
    }

    @Test void streamElementsReachAnIndirectExportButTheDisclosureFormatterCanUseItsBuffer() throws Exception {
        String feature = MAPPED + """
                class Export {
                    interface Sender { void send(Object data); }
                    void release(AuthorisedDisclosures service, AuthorisedDisclosures.Prepared<String> prepared,
                            ReadRequest<String> request, ReadSource<String> source, AuthorisedDisclosures.Sink sink,
                            ReadPath<String, String> leaf, Statement statement, Sender sender) throws Exception {
                        service.send(prepared, request, "report", source,
                            (views, output) -> output.write(views.getFirst().get(leaf).value().getBytes()), sink);
                        %s
                    }
                }
                """;
        assertTrue(verify(feature.formatted("")).requiredContracts().contains("AuthorisedDisclosureContract"));
        String parallel = failure(feature.formatted("java.util.List.of(statement.executeQuery(\"select * from data\")).forEach(sender::send);"));
        assertTrue(parallel.contains("SK003:") && parallel.contains("Sender.send"), parallel);
    }

    @Test void aReplacedHandlerMustStillEmitItsOwnConcreteEvent() throws Exception {
        actionIndex();
        index.setProperty("slot.0", "HANDLER|demo.Actions.book");
        index.setProperty("type.2", "demo.Cancelled|EVENT|1|bindings.demo.Cancelled||");
        index.setProperty("generated-content.3", "bindings/demo/Cancelled.class");
        String handler = TYPES + """
                class Cancelled extends Booked {}
                class Wiring {
                    @Bean TypedIntentHandler<State, Object, Booked> handler() {
                        return Actions.BOOK.bindHandler((intent, value, state) ->
                                java.util.List.of(new TypedStateTransition<>(new %s(), state)));
                    }
                }
                """;
        verify(handler.formatted("Booked"));
        String wrong = failure(handler.formatted("Cancelled"));
        assertTrue(wrong.contains("SK004:") && wrong.contains("wrong transition for demo.Actions.book"), wrong);
    }

    @Test void canonicalCandidatePairDoesNotApproveAdjacentHistoryOrSeedWrites() throws Exception {
        String adapter = MAPPED + """
                class Store implements ApplicationWorkflowData {
                    Statement statement;
                    public <I,P> java.util.Optional<TypedProjectedState<I,P>> readState(String tenant,
                            TypedSubject<I> subject, ProjectionType<I,P> type) { return java.util.Optional.empty(); }
                    public <C> void saveCandidate(String tenant, java.util.UUID intent, Subject subject, TypedCandidatePayload<C> value) {
                        try {
                            statement.executeUpdate("insert into pending(tenant_id,intent_id,value) values (?,?,?)");
                            %s
                        } catch(SQLException e) { throw new IllegalStateException(e); }
                    }
                    public <C> C readCandidate(String tenant, java.util.UUID intent, ActionType<?,C,?> action) {
                        try {
                            %s
                            statement.executeQuery("select value from pending where tenant_id = ? and intent_id = ?");
                            return null;
                        } catch(SQLException e) { throw new IllegalStateException(e); }
                    }
                    public void discardCandidate(String tenant, java.util.UUID intent) {
                        try { statement.executeUpdate("delete from pending where tenant_id = ? and intent_id = ?"); }
                        catch(SQLException e) { throw new IllegalStateException(e); }
                    }
                }
                """;
        verify(adapter.formatted("", ""));
        String history = failure(adapter.formatted("statement.executeUpdate(\"insert into history values (1)\");", ""));
        assertTrue(history.contains("SK002: Store.saveCandidate") && history.contains("writes history"), history);
        String seed = failure(adapter.formatted("", "statement.executeUpdate(\"insert into defaults values (1)\");"));
        assertTrue(seed.contains("SK002: Store.readCandidate"), seed);
    }

    private static final String TYPES = """
            package bindings.demo;
            import org.springframework.context.annotation.Bean;
            import io.github.gmcnicol.kernel.application.*;
            import io.github.gmcnicol.kernel.semanticpack.*;
            import java.sql.*;
            @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) @interface Conditional {}
            record State(boolean open) {}
            class Booked { static EventType<Booked> TYPE; }
            class Actions { static ActionType<State, Object, Booked> BOOK, OTHER; }
            """;

    private void actionIndex() {
        index.setProperty("action.0", "demo.Actions.book|demo.State|demo.Book|demo.Booked");
        index.setProperty("type.0", "demo.Booked|EVENT|1|bindings.demo.Booked||");
        index.setProperty("type.1", "demo.State|PROJECTION|1|bindings.demo.State||");
        index.setProperty("generated-content.0", "bindings/demo/Actions.class");
        index.setProperty("generated-content.1", "bindings/demo/Booked.class");
        index.setProperty("generated-content.2", "bindings/demo/State.class");
        index.setProperty("slot.0", "PROJECTOR|demo.Booked");
    }

    private String failure(String source) {
        return assertThrows(MojoFailureException.class, () -> verify(source)).getMessage();
    }

    private ApplicationChecks verify(String source) throws Exception {
        var checks = new ApplicationChecks(index, "bindings");
        checks.verify(compile(source), null);
        return checks;
    }

    private Path compile(String source) throws Exception {
        Path classes = Files.createTempDirectory(work, "classes");
        var args = new ArrayList<>(List.of("-proc:none", "-d", classes.toString()));
        args.add(Files.writeString(work.resolve("GetMapping.java"), ROUTE).toString());
        args.add(Files.writeString(work.resolve("Bean.java"), BEAN).toString());
        args.add(Files.writeString(work.resolve("Fixture.java"), source).toString());
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, args.toArray(String[]::new)));
        return classes;
    }
}
