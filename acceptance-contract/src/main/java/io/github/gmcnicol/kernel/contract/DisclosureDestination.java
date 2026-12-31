package io.github.gmcnicol.kernel.contract;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import io.github.gmcnicol.kernel.application.AuthorisationDeniedException;
import io.github.gmcnicol.kernel.application.AuthorisedDisclosures;
import io.github.gmcnicol.kernel.application.DisclosureBytes;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/** Disposable release callbacks. No parent log handler, real broker or external provider. */
final class DisclosureDestination implements AuthorisedDisclosures.Sink, AutoCloseable {
    private final String destination;
    private final Path directory;
    private final Path file;
    private final Logger logger = Logger.getAnonymousLogger();
    private final LinkedBlockingQueue<String> records = new LinkedBlockingQueue<>();
    private int calls;

    DisclosureDestination(String destination) throws IOException {
        this.destination = destination;
        directory = Files.createTempDirectory("release-");
        file = directory.resolve("export");
        logger.setUseParentHandlers(false);
        logger.setLevel(java.util.logging.Level.ALL);
        logger.addHandler(new Handler() {
            public void publish(LogRecord record) { records.add(record.getMessage()); }
            public void flush() {}
            public void close() {}
        });
    }

    @Override public void send(DisclosureBytes bytes) throws IOException {
        calls++;
        switch (destination) {
            case "file" -> Files.write(file, bytes.copy(), java.nio.file.StandardOpenOption.CREATE_NEW);
            case "jul" -> logger.log(java.util.logging.Level.INFO, new String(bytes.copy(), UTF_8));
            case "queue", "worker" -> records.add(new String(bytes.copy(), UTF_8));
            default -> throw new AssertionError("SK003: unsupported destination");
        }
    }

    void deliver(Runnable release, String expected) throws Exception {
        run(release);
        String actual = destination.equals("file") ? Files.readString(file) : records.remove();
        assertTrue(calls == 1 && expected.equals(actual) && records.isEmpty(), "SK003: wrong bounded output");
        Files.deleteIfExists(file);
    }

    void denied(Runnable release) throws Exception {
        int prior = calls;
        run(() -> assertThrowsExactly(AuthorisationDeniedException.class, release::run));
        expectIdle(prior);
    }

    void expectIdle(int expectedCalls) {
        assertTrue(calls == expectedCalls && Files.notExists(file) && records.isEmpty(), "SK003: unexpected destination effect");
    }

    private void run(Runnable release) throws Exception {
        if (!destination.equals("worker")) release.run();
        else try (var worker = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            worker.submit(release).get(15, TimeUnit.SECONDS);
        }
    }

    @Override public void close() throws IOException {
        Files.deleteIfExists(file);
        Files.delete(directory);
    }
}
