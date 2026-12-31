package io.github.gmcnicol.taxi;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import javax.tools.ToolProvider;
import org.apache.maven.plugin.MojoFailureException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Add a parallel path to the same compiled route, without changing its valid response or its index. */
class ReleaseBoundaryTests {
    @TempDir Path work;

    private static final String ROUTE = """
            package org.springframework.web.bind.annotation;
            import io.github.gmcnicol.kernel.application.*;
            import java.sql.*;
            import java.util.*;
            import java.util.logging.*;
            import java.util.concurrent.*;
            import java.nio.file.*;
            @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) @interface GetMapping {}
            @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) @interface MessageMapping {}
            @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) @interface SendTo {}
            @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) @interface EventListener {}
            class View {
                Logger log;
                BlockingQueue<Object> queue;
                Executor executor;
                java.beans.PropertyChangeSupport opaque;
                java.io.OutputStream first, second;
                private long count(Statement sql) throws Exception {
                    return sql.executeQuery("select count(*) from private_canary").getLong(1);
                }
                private void signal() { log.info("fixed"); }
                private void relay() { signal(); }
                private void guarded(long n) { if (n > 0) throw new IllegalArgumentException(); }
                String flag;
                private void mark() { flag = "fixed"; }
                @GetMapping String view(Statement sql, AuthorisedReads reads, ReadRequest<String> request,
                        ReadSource<String> source, AuthorisedDisclosures service, AuthorisedDisclosures.Prepared<String> prepared,
                        ReadPath<String, String> leaf, String one, String two) throws Exception {
                    var rows = reads.many(request, source);
                    String result = rows.toString();
                    %s
                    log.info("ready");
                    return result;
                }
            }
            """;

    @Test void opaqueOperationsFailClosedEvenWhenNotNamedLikeSends() throws Exception {
        verify("opaque.firePropertyChange(one, 0, 1);");
        reject("log.log(Level.INFO, Long.toString(count(sql)));", "ResultSet.getLong", "Logger.log");
        reject("opaque.firePropertyChange(one, 0, (int) count(sql));", "ResultSet.getLong", "PropertyChangeSupport.firePropertyChange");
        reject("queue.offer(Map.of(one, count(sql)));", "ResultSet.getLong", "BlockingQueue.offer");
        reject("Files.writeString(Path.of(one), Long.toString(count(sql)));", "ResultSet.getLong", "Files.writeString");
        reject("long n = count(sql); executor.execute(() -> log.info(Long.toString(n)));", "ResultSet.getLong", "Executor.execute");
        reject("log.info(rows.getFirst().get(leaf).value());", "AuthorisedRecord.get", "Logger.info");
        reject("long n = count(sql); String.valueOf(n).transform(v -> { log.info(v); return v; });",
                "ResultSet.getLong", "String.transform");
    }

    @Test void choicesAndIndirectCallbacksRevealCountsEvenWithoutPassingAnyProtectedArgument() throws Exception {
        verify("if (one != null) relay(); long n = count(sql); String local = n > 0 ? one : two;");
        reject("if (count(sql) > 0) relay();", "ResultSet.getLong", "Logger.info");
        reject("if (count(sql) > 0) mark(); log.info(flag);", "ResultSet.getLong", "Logger.info");
        reject("for (long i = count(sql); i > 0; --i) relay();", "ResultSet.getLong", "Logger.info");
        reject("String label = count(sql) > 0 ? one : two; log.info(label);", "ResultSet.getLong", "Logger.info");
        reject("rows.stream().forEach(ignored -> relay());", "AuthorisedReads.many", "Logger.info");
        reject("try { if (count(sql) != 0) throw new IllegalArgumentException(); } catch (IllegalArgumentException e) { relay(); }",
                "ResultSet.getLong", "Logger.info");
    }

    @Test void mutableFormattingRemainsLocalUntilItReachesAnotherDestination() throws Exception {
        String build = """
                var joined = new StringJoiner(",");
                joined.add(Long.toString(count(sql)));
                var label = new StringBuilder();
                label.append(one).append(count(sql));
                """;
        verify(build + "Collection<Object> local = new ArrayList<>(); local.add(count(sql));");
        reject(build + "log.info(joined.toString());", "ResultSet.getLong", "Logger.info");
        reject(build + "log.info(label.toString());", "ResultSet.getLong", "Logger.info");
        reject("Collection<Object> delivery = queue; delivery.add(count(sql));", "ResultSet.getLong", "Collection.add");
        reject("try { guarded(count(sql)); } catch (IllegalArgumentException e) { relay(); }",
                "ResultSet.getLong", "Logger.info");
    }

    @Test void frameworkRepliesAndEventsAreReleasesEvenWithoutASendInstruction() throws Exception {
        for (String annotation : new String[]{"@MessageMapping", "@SendTo", "@EventListener"}) {
            String route = ROUTE.replace("@GetMapping", annotation);
            verify(route.replace("return result;", "return one;"), "");
            var message = assertThrows(MojoFailureException.class, () -> verify(route, "")).getMessage();
            assertTrue(message.lines().anyMatch(line -> line.startsWith("SK003:") && line.contains("AuthorisedReads.many")
                    && line.contains("View.view return") && line.contains("fresh release fence")), message);
            assertFalse(message.contains("private_canary"));
        }
    }

    @Test void aRetryOrQueuedReferenceCannotReuseASingleFence() throws Exception {
        String send = """
                service.send(prepared, request, "export", source,
                    (views, out) -> out.write(views.size()), %s);
                """;
        verify(send.formatted("bytes -> first.write(bytes.copy())"));
        reject(send.formatted("bytes -> { while (true) { try { first.write(bytes.copy()); break; }"
                + " catch (java.io.IOException retry) { } } }"), "lambda$", "OutputStream.write");
        reject(send.formatted("queue::add"), "AuthorisedDisclosures.send", "BlockingQueue.add");
    }

    @Test void boundedFormattingAndSeparateFencesDoNotAuthoriseASecondTransfer() throws Exception {
        String send = """
                service.send(prepared, request, "export", source,
                    (views, out) -> out.write(views.getFirst().get(leaf).value().getBytes()),
                    bytes -> { first.write(bytes.copy()); %s });
                """;
        verify(send.formatted("") + send.formatted("").replace("first.write", "second.write"));
        reject("if (count(sql) > 0) " + send.formatted(""), "ResultSet.getLong", "AuthorisedDisclosures.send");
        reject(send.formatted("second.write(bytes.copy());"), "lambda$", "OutputStream.write");
        reject(send.formatted("log.info(new String(bytes.copy()));"), "lambda$", "Logger.info");
        reject(send.formatted("queue.add(bytes.copy());"), "lambda$", "BlockingQueue.add");
        reject(send.formatted("") + "first.write(result.getBytes());", "AuthorisedReads.many", "OutputStream.write");
    }

    private void reject(String change, String source, String destination) {
        String failure = assertThrows(MojoFailureException.class, () -> verify(change)).getMessage();
        assertTrue(failure.lines().anyMatch(line -> line.startsWith("SK003:") && line.contains(source)
                && line.contains(" reaches ") && line.contains(destination) && line.contains("View.view")
                && line.contains("fresh release fence")), failure);
        assertFalse(failure.contains("private_canary"), failure);
        assertFalse(failure.contains("View.view return"), failure);
    }

    private void verify(String change) throws Exception {
        verify(ROUTE, change);
    }

    private void verify(String route, String change) throws Exception {
        var classes = Files.createTempDirectory(work, "classes");
        var source = Files.writeString(work.resolve("View.java"), route.formatted(change));
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "-proc:none", "-d",
                classes.toString(), source.toString()));
        new ApplicationChecks(new Properties(), "bindings").verify(classes);
    }
}
