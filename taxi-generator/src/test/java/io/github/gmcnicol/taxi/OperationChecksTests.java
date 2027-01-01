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
            @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) public @interface GetMapping {
                String[] path() default {}; String[] params() default {}; String[] produces() default {};
                String[] headers() default {};
            }
            """;
    private static final String BEAN = """
            package org.springframework.context.annotation;
            @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) public @interface Bean { String[] name() default {}; boolean autowireCandidate() default true; }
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
        assertEquals(java.util.Map.of(
                "GET /plain", "View.plain()Ljava/lang/String;",
                "GET /records/{key}", "View.view(Lio/github/gmcnicol/kernel/application/Kernel;)Ljava/lang/Object;"),
                one.httpRegistrations());
        var many = verify(source.formatted("\"/first\", \"/second\""));
        assertEquals(java.util.Set.of("HTTP:GET /first", "HTTP:GET /second"), many.protectedRoutes());
    }

    @Test void conditionsAndPathAlternativesAreDistinctCompiledOperations() throws Exception {
        String view = MAPPED + """
                class View {
                    @GetMapping(path="/items") String page() { return "ok"; }
                    @GetMapping(path={"/items", "/alias"}, %s) String fragment() { return "ok"; }
                }
                """;
        var checks = verify(view.formatted("params=\"rows\", produces=\"text/html\""));
        assertEquals(java.util.Set.of("GET /items", "GET /items;mvc1;p=rows;r=text/html",
                "GET /alias;mvc1;p=rows;r=text/html"), checks.httpRegistrations().keySet());
        for (String condition : List.of("params={}", "params=\"!rows\"", "headers=\"X-Mode\"",
                "produces=\"*/*\"", "produces=\"text/html\"", "params=\"rows;other\"")) {
            var unsupported = verify(view.formatted(condition));
            assertTrue(assertThrows(MojoFailureException.class, unsupported::httpRegistrations)
                    .getMessage().startsWith("SK006:"));
        }
        var ambiguous = verify(view.replace("path=\"/items\"", "path=\"/items\", params=\"page\"")
                .formatted("params=\"rows\""));
        assertThrows(MojoFailureException.class, ambiguous::httpRegistrations);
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
        String prefix = "v2|LEASE|org.springframework.jdbc.core.Job.run()V|queue|";
        String approval = "|operators|" + java.time.Instant.now().plusSeconds(3600);
        String operation = prefix + PackageCheck.sha256(classes.resolve(job));
        Path review = Files.writeString(work.resolve("operations"), operation + "|operators|2000-01-01T00:00:00Z");
        assertTrue(assertThrows(MojoFailureException.class, () -> checks.verify(classes, review))
                .getMessage().contains("unexpired"));
        Files.writeString(review, operation + approval);
        checks.verify(classes, review);
        assertTrue(checks.requiredContracts().contains("StorageLifecycleContract"));
        Path changed = compile(source.formatted("db.update(\"insert into history values (?)\", 1);"));
        assertTrue(assertThrows(MojoFailureException.class, () -> checks.verify(changed, review)).getMessage().contains("SK006:"));
        Files.writeString(review, prefix + PackageCheck.sha256(changed.resolve(job)) + approval);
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
        String unpaired = failure(adapter.formatted("", "").replace("delete from pending", "delete from other"));
        assertTrue(unpaired.contains("Store.saveCandidate") && unpaired.contains("Store.discardCandidate"), unpaired);
        String call = failure(adapter.formatted("", "").replace("values (?,?,?)", "values (?,?,run_work(?))"));
        assertTrue(call.contains("SK006:") && call.contains("Store.saveCandidate"), call);
        String seed = failure(adapter.formatted("", "statement.executeUpdate(\"insert into defaults values (1)\");"));
        assertTrue(seed.contains("SK002: Store.readCandidate"), seed);
    }

    @Test void unknownJobDispatchIsNotAnInspectedImplementation() throws Exception {
        String source = """
                interface Work { void apply(); }
                class Worker implements Runnable {
                    Work job;
                    public void run() { job.apply(); }
                }
                """;
        verify(source + "class Fixed implements Work { public void apply() {} }");
        String unknown = failure(source);
        assertTrue(unknown.contains("SK006:") && unknown.contains("Work.apply") && unknown.contains("Worker.run"), unknown);
        String callback = """
                class Worker implements Runnable {
                    Runnable supplied;
                    public void run() { Runnable task = %s; task.run(); }
                }
                class Fixed implements Runnable { public void run() {} }
                """;
        verify(callback.formatted("new Fixed()"));
        assertTrue(failure(callback.formatted("supplied")).contains("Runnable.run"));
    }

    @Test void beanPostProcessorsMustNotReplaceTheInspectedInstance() throws Exception {
        String source = """
                package org.springframework.beans.factory.config;
                interface BeanPostProcessor { Object postProcessAfterInitialization(Object bean, String name); }
                class Hook implements BeanPostProcessor {
                    Object other;
                    public Object postProcessAfterInitialization(Object bean, String name) {
                        return %s;
                    }
                }
                """;
        verify(source.formatted("bean"));
        String changed = failure(source.formatted("bean instanceof io.github.gmcnicol.kernel.application.Kernel ? other : bean"));
        assertTrue(changed.contains("SK006:") && changed.contains("Hook.postProcessAfterInitialization"), changed);
    }

    @Test void anInactiveOrShadowedSlotAndAnInjectedReplacementAreNotProof() throws Exception {
        actionIndex();
        String wiring = TYPES + """
                class Wiring {
                    @Bean(name="registration"%s) TypedEventProjector<State,Booked> projector() {
                        return Actions.BOOK.bindProjector(Booked.TYPE, transition -> {});
                    }
                    %s
                }
                """;
        verify(wiring.formatted("", "@Bean String presentation() { return \"label\"; }"));
        for (var change : List.of(wiring.formatted(", autowireCandidate=false", ""),
                wiring.formatted("", "@Bean(name=\"registration\") Object different() { return null; }"),
                wiring.formatted("", "@Bean AuthorisedReads alternative(AuthorisedReads supplied) { return supplied; }"))) {
            String message = failure(change);
            assertTrue(message.contains("SK006:") && message.contains("Wiring."), message);
        }
    }

    @Test void replacedHandlerCannotDelegateToAnUnknownImplementationOrDiscardTheRealResult() throws Exception {
        actionIndex();
        index.setProperty("slot.0", "HANDLER|demo.Actions.book");
        String feature = TYPES + """
                interface Replacement { java.util.List<TypedStateTransition<State,Booked>> run(); }
                class Wiring {
                    @Bean TypedIntentHandler<State,Object,Booked> handler(Replacement replacement) {
                        return Actions.BOOK.bindHandler((intent, value, state) -> {
                            var good = java.util.List.of(event(state));
                            return %s;
                        });
                    }
                    private TypedStateTransition<State,Booked> event(State state) {
                        return new TypedStateTransition<>(new Booked(), state);
                    }
                }
                """;
        verify(feature.formatted("good"));
        String hidden = failure(feature.formatted("state.open() ? good : replacement.run()"));
        assertTrue(hidden.contains("SK006:") && hidden.contains("Replacement.run"), hidden);
        assertTrue(failure(feature.formatted("java.util.List.of()")).contains("SK004:"));
    }

    @Test void managedMutationsFollowTheReceiverAcrossHelpersAndOptionalCallbacks() throws Exception {
        String feature = """
                package jakarta.persistence;
                interface EntityManager { <T> T find(Class<T> type, Object key); }
                class Row {
                    String value;
                    transient String formatted;
                    void rename(String label) { value = label; }
                }
                class Task implements Runnable {
                    EntityManager manager;
                    Row current;
                    public void run() {
                        Row row = load();
                        current = row;
                        current.formatted = current.value;
                        var copy = new Row();
                        change(copy, row.value);
                        %s
                    }
                    private Row load() { return manager.find(Row.class, 1); }
                    private void change(Row item, String text) { item.rename(text); }
                }
                """;
        verify(feature.formatted(""));
        for (var mutation : List.of("row.value = \"new\";", "change(row, \"new\");", "current.rename(\"new\");",
                "java.util.Optional.ofNullable(row).ifPresent(it -> it.rename(\"new\"));")) {
            String message = failure(feature.formatted(mutation));
            assertTrue(message.contains("SK002:") && message.contains("Task.run") && message.contains("Row.value"), message);
        }
    }

    @Test void repositoryManagedResultsAndInheritedProceduresAreNotReadOnlyByName() throws Exception {
        String source = """
                package org.springframework.data.repository;
                @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) @interface Procedure {}
                interface CrudRepository {
                    java.util.Optional<Row> findById(long id);
                    java.util.List<Row> findAll();
                    @Procedure int getTotal();
                }
                interface Rows extends CrudRepository {}
                class Row { int number; java.util.List<String> labels; }
                class Service { void act(Rows rows) { %s } }
                """;
        verify(source.formatted("int count = rows.findById(1).orElseThrow().number; rows.findAll().clear();"));
        assertTrue(failure(source.formatted("rows.findAll().getFirst().labels.clear();")).contains("SK002:"));
        assertTrue(failure(source.formatted("rows.findById(1).ifPresent(row -> row.number++);")).contains("SK002:"));
        String procedure = failure(source.formatted("rows.getTotal();"));
        assertTrue(procedure.contains("SK006:") && procedure.contains("Rows.getTotal"), procedure);
    }

    @Test void unknownFunctionsAndCallableStatementsCannotHideBehindSelect() throws Exception {
        String sql = MAPPED + """
                class Task {
                    void run(Connection connection) throws Exception {
                        var statement = connection.prepareStatement("select %s from samples");
                        statement.executeQuery();
                        %s
                    }
                }
                """;
        verify(sql.formatted("count(*)", ""));
        String insert = failure(sql.formatted("count(*)",
                "connection.prepareStatement(\"insert into samples (id) values (gen_random_uuid())\").executeUpdate();"));
        assertTrue(insert.contains("SK002:") && insert.contains("writes samples") && !insert.contains("SK006:"), insert);
        String routine = failure(sql.formatted("private_routine('payload')", ""));
        assertTrue(routine.contains("SK006:") && !routine.contains("payload"), routine);
        String call = failure(sql.formatted("count(*)", "connection.prepareCall(\"{call perform_work()}\").executeQuery();"));
        assertTrue(call.contains("SK006:") && call.contains("prepareCall"), call);
    }

    @Test void springFluentJdbcUsesTheSqlOperandNotTheLastParameter() throws Exception {
        String source = """
                package org.springframework.jdbc.core.simple;
                interface JdbcClient {
                    StatementSpec sql(String sql);
                    interface StatementSpec {
                        StatementSpec param(String name, Object value);
                        void update();
                        Object query();
                    }
                }
                class Task { void run(JdbcClient db) { db.sql("%s").param("key", 42).%s(); } }
                """;
        verify(source.formatted("select id from t where id=:key", "query"));
        String extra = failure(source.formatted("delete from rows where id=:key", "update"));
        assertTrue(extra.contains("SK002:") && extra.contains("writes rows"), extra);
    }

    @Test void aFieldOrMutableContainerIsNotItselfAnOutputButCannotLaunderAResponse() throws Exception {
        String view = MAPPED + """
                class View {
                    static class Box { Object value; }
                    final java.util.List<Object> rows = new java.util.ArrayList<>();
                    String label = "ready";
                    private void fill(java.util.List<Object> list, Statement st) throws Exception {
                        var box = new Box();
                        box.value = st.executeQuery("select private_value from t").getString(1);
                        list.add(box);
                    }
                    @GetMapping Object render(Statement st) throws Exception {
                        fill(rows, st);
                        %s
                    }
                    private Object read() { return ((Box) rows.getFirst()).value; }
                }
                """;
        verify(view.formatted("return label;"));
        String response = failure(view.formatted("return read();"));
        assertTrue(response.contains("SK003: View.fill") && response.contains("View.render return"), response);
        assertFalse(response.contains("private_value"), response);
        String send = failure(view.formatted("System.out.println(read()); return \"fixed\";"));
        assertTrue(send.contains("PrintStream.println") && !send.contains("View.render return"), send);
    }

    @Test void sourceRowsMayGoToTheSuppliedConsumerButNotASideChannel() throws Exception {
        var source = MAPPED + """
                class Rows implements ReadSource<String> {
                    java.util.function.Consumer<ReadCandidate<String>> other;
                    public String revision(Connection connection) { return "revision"; }
                    public void select(Connection connection, java.util.function.Consumer<ReadCandidate<String>> sink) throws Exception {
                        var rows = connection.createStatement().executeQuery("select value from rows");
                        while (rows.next()) {
                            ReadCandidate<String> row = new ReadCandidate<>("tenant", null, null, rows.getString(1));
                            sink.accept(row);
                            %s
                        }
                    }
                }
                """;
        verify(source.formatted(""));
        String side = failure(source.formatted("other.accept(row);"));
        assertTrue(side.contains("SK003:") && side.contains("Consumer.accept"), side);
    }

    @Test void formattedAuthorisedDataMayReturnButNotEscapeViaBufferOrASecondFormatterInput() throws Exception {
        String report = MAPPED + """
                class View {
                    private String print(AuthorisedRecord<String> record) { return record.toString(); }
                    @GetMapping Object view(AuthorisedReads reads, ReadRequest<String> request, ReadSource<String> source,
                            AuthorisedDisclosures service, AuthorisedDisclosures.Prepared<String> prepared,
                            AuthorisedDisclosures.Sink sink) throws Exception {
                        java.io.OutputStream bytes = new java.io.ByteArrayOutputStream();
                        bytes.write(reads.many(request, source).toString().getBytes());
                        service.send(prepared, request, "purpose", source, (views, output) -> {
                            output.write(views.size());
                            output.write(print(views.getFirst()).getBytes());
                            %s
                        }, sink);
                        return bytes.toString();
                    }
                }
                """;
        verify(report.formatted(""));
        var parallel = failure(report.formatted("System.out.println(views.size());"));
        assertTrue(parallel.contains("SK003:") && parallel.contains("PrintStream.println"), parallel);
        var mixed = failure(report.formatted("output.write(bytes.toString().getBytes());"));
        assertTrue(mixed.contains("SK003:") && mixed.contains("OutputStream.write"), mixed);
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
