package io.github.gmcnicol.taxi;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Properties;
import org.apache.maven.artifact.Artifact;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;
import org.apache.maven.project.MavenProject;

/** Checks the compiled Application and its shared contract tests when explicitly enabled. */
@Mojo(name = "conformance", defaultPhase = LifecyclePhase.VERIFY,
        requiresDependencyResolution = ResolutionScope.TEST, threadSafe = true)
public final class ConformanceMojo extends AbstractMojo {
    static final String INDEX = "META-INF/saas-kernel/semantic-index.properties";
    private static final String GROUP = "io.github.gmcnicol";

    @Parameter(property = "kernel.conformance", defaultValue = "false")
    private boolean enabled;

    record Generation(String basePackage, byte[] index) {}

    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    private MavenProject project;

    @Parameter(defaultValue = "${session}", readonly = true, required = true)
    private MavenSession session;

    @Parameter(defaultValue = "${plugin.version}", readonly = true, required = true)
    private String pluginVersion;

    static void requireBinding(MavenProject project) {
        var plugin = project.getPlugin(GROUP + ":saas-kernel-taxi-generator");
        if (plugin == null || plugin.getExecutions().stream().noneMatch(execution ->
                execution.getGoals().contains("conformance")
                        && (execution.getPhase() == null || "verify".equals(execution.getPhase())))) {
            throw new IllegalArgumentException("SK009: bind the conformance goal to verify in the Application POM");
        }
    }

    @Override public void execute() throws MojoExecutionException, MojoFailureException {
        if (!enabled) return;
        var build = project.getBuild();
        Path classes = Path.of(build.getOutputDirectory());
        try {
            if (!(project.getContextValue(INDEX) instanceof Generation generated)
                    || !Files.isRegularFile(classes.resolve(INDEX))
                    || !Arrays.equals(generated.index(), Files.readAllBytes(classes.resolve(INDEX)))) {
                throw new MojoFailureException("SK008: run generate and package its unchanged Semantic Index in this build");
            }
            var index = new Properties();
            index.load(new StringReader(new String(generated.index(), StandardCharsets.UTF_8)));
            if (!pluginVersion.equals(index.getProperty("generator-version"))
                    || !pluginVersion.equals(index.getProperty("kernel-version"))) {
                throw new MojoFailureException("SK008: Semantic Index and generator versions must match " + pluginVersion);
            }
            dependency("saas-kernel");
            var application = new ApplicationChecks(index, generated.basePackage());
            application.verify(classes);
            var contracts = dependency("saas-kernel-acceptance-contract");
            if (!Artifact.SCOPE_TEST.equals(contracts.getScope())) {
                throw new MojoFailureException("SK008: use test scope for saas-kernel-acceptance-contract");
            }
            ContractProof.verify(contracts.getFile().toPath(), Path.of(build.getTestOutputDirectory()),
                    Path.of(build.getDirectory()), session.getStartTime().toInstant(), application.requiredContracts());
            getLog().info("Kernel conformance: checked compiled operations, semantic bindings and contract results");
        } catch (IOException exception) {
            throw new MojoExecutionException("Cannot verify Kernel conformance: " + exception.getMessage(), exception);
        }
    }

    private Artifact dependency(String id) throws MojoFailureException {
        return project.getArtifacts().stream().filter(a -> GROUP.equals(a.getGroupId()) && id.equals(a.getArtifactId())
                        && pluginVersion.equals(a.getVersion()) && a.getClassifier() == null)
                .findFirst().orElseThrow(() -> new MojoFailureException("SK008: require " + GROUP + ":" + id + ":" + pluginVersion));
    }
}
