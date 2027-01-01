package qualification;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.apache.maven.execution.MojoExecutionEvent;
import org.apache.maven.execution.MojoExecutionListener;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;

/** Disposable Maven harness only. Exercise the loaded, staged goal in its original generation/test session. */
public final class PackageProbes implements MojoExecutionListener {
    @Override public void afterExecutionFailure(MojoExecutionEvent event) {}
    @Override public void afterMojoExecutionSuccess(MojoExecutionEvent event) {}

    @Override public void beforeMojoExecution(MojoExecutionEvent event) throws MojoExecutionException {
        if (!event.getMojo().getClass().getName().equals("io.github.gmcnicol.taxi.ConformanceMojo")) return;
        var artifact = event.getProject().getArtifact();
        var original = artifact.getFile();
        var properties = event.getSession().getUserProperties();
        String key = "kernel.conformance.identities";
        String pins = properties.getProperty(key);
        var result = Path.of(event.getProject().getBuild().getDirectory(), "kernel-conformance/result.properties");
        try {
            for (String name : System.getenv("PACKAGE_PROBES").split(",")) {
                Path directory = Path.of(System.getenv("PROBE_OUTPUT"), name);
                Path copy = directory.resolve(original.getName());
                if (name.startsWith("package-")) {
                    Files.createDirectory(directory);
                    var process = new ProcessBuilder("python3", System.getenv("PROBE_SCRIPT"), original.toString(),
                            name, copy.toString()).inheritIO().start();
                    if (process.waitFor() != 0) throw new MojoExecutionException("Cannot prepare " + name);
                    artifact.setFile(copy.toFile());
                } else {
                    properties.setProperty(key, directory.resolve("identities.properties").toString());
                }
                try {
                    event.getMojo().execute();
                    throw new MojoExecutionException("Unexpected conformance pass: " + name);
                } catch (MojoFailureException failure) {
                    if (!failure.getMessage().startsWith("SK008:")) throw new MojoExecutionException(name, failure);
                    Files.writeString(directory.resolve("diagnostic.txt"), failure.getMessage());
                    Files.move(result, directory.resolve("result.properties"));
                } finally {
                    artifact.setFile(original);
                    properties.setProperty(key, pins);
                    Files.deleteIfExists(copy);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new MojoExecutionException("Interrupted packaging probe", e);
        } catch (IOException e) {
            throw new MojoExecutionException("Incomplete packaging probe", e);
        }
        // Maven now runs the normal bound goal on the unmodified control. Its result must pass.
    }
}
