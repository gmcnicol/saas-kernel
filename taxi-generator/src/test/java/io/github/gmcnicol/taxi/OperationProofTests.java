package io.github.gmcnicol.taxi;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import javax.tools.ToolProvider;
import org.apache.maven.plugin.MojoFailureException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OperationProofTests {
    @TempDir Path work;

    @Test void anAddedWorkerCannotBorrowTheExistingWorkflowContract() throws Exception {
        var classes = Files.createDirectory(work.resolve("classes"));
        var source = Files.writeString(work.resolve("Worker.java"), """
                package fixture;
                @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) @interface Scheduled {}
                class Worker {
                    io.github.gmcnicol.kernel.application.Kernel kernel;
                    @Scheduled void poll() { drain(); }
                    private void drain() { kernel.processDue(java.time.Instant.now()); }
                }
                """);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "-d", classes.toString(), source.toString()));
        var app = new ApplicationChecks(new Properties(), "bindings");
        app.verify(classes);
        assertTrue(app.protectedRoutes().isEmpty());
        var failure = assertThrows(MojoFailureException.class,
                () -> OperationProof.required(app, new Properties(), new Properties()));
        assertTrue(failure.getMessage().startsWith("SK009: missing operation proof"));
        assertTrue(failure.getMessage().contains("Worker.poll") && failure.getMessage().contains("Worker.drain")
                && failure.getMessage().contains("Kernel.processDue"));
    }
}
