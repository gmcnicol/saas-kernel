package io.github.gmcnicol.taxi;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Properties;
import java.util.TreeSet;
import java.util.UUID;
import org.apache.maven.artifact.Artifact;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.model.Plugin;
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
    private static final String PLUGIN = "saas-kernel-taxi-generator";
    private static final String RUN = "kernel.conformance.runId";
    private static final String RESULT = "kernel-conformance/result.properties";

    private record Generation(String basePackage, byte[] index, String run, String pluginHash, ProfileInputs review) {}

    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    private MavenProject project;

    @Parameter(defaultValue = "${session}", readonly = true, required = true)
    private MavenSession session;

    @Parameter(defaultValue = "${plugin.version}", readonly = true, required = true)
    private String pluginVersion;

    @Parameter(defaultValue = "${plugin.artifacts}", readonly = true, required = true)
    private java.util.List<Artifact> pluginArtifacts;

    static boolean enabled(MavenSession session) {
        return Boolean.parseBoolean(session.getUserProperties().getProperty("kernel.conformance"));
    }

    static void prepare(MavenProject project, boolean enabled) throws IOException {
        // An incremental ordinary build must not leave yesterday's pass beside a different JAR.
        Files.deleteIfExists(Path.of(project.getBuild().getDirectory(), RESULT));
        if (enabled) requireBinding(project);
    }

    static void requireBinding(MavenProject project) {
        var plugin = project.getPlugin(GROUP + ":" + PLUGIN);
        if (plugin == null || !boundOnce(plugin, "generate", "generate-sources")
                || !boundOnce(plugin, "conformance", "verify")) {
            throw new IllegalArgumentException("SK009: bind generate to generate-sources and conformance to verify once each");
        }
    }

    private static boolean boundOnce(Plugin plugin, String goal, String phase) {
        int count = 0;
        for (var execution : plugin.getExecutions()) {
            for (String configured : execution.getGoals()) {
                if (!goal.equals(configured)) continue;
                if (execution.getPhase() != null && !phase.equals(execution.getPhase())) return false;
                count++;
            }
        }
        return count == 1;
    }

    static void generated(MavenProject project, String basePackage, byte[] index) throws IOException {
        String run = System.getenv("KERNEL_CONFORMANCE_ADMISSION_RUN");
        if (run == null) run = UUID.randomUUID().toString();
        else if (!run.matches("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
                || System.getenv("KERNEL_CONFORMANCE_APPROVAL_SHA256") == null)
            throw new IOException("SK007: require a fresh admission invocation and Application review");
        project.getProperties().setProperty(RUN, run);
        project.setContextValue(INDEX, new Generation(basePackage, index, run, PackageCheck.sha256(pluginFile()),
                ProfileInputs.check(project, index, null)));
    }

    private static Path pluginFile() throws IOException {
        try {
            return Path.of(ConformanceMojo.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        } catch (java.net.URISyntaxException e) {
            throw new IOException("Cannot identify loaded generator plugin", e);
        }
    }

    @Override public void execute() throws MojoExecutionException, MojoFailureException {
        if (!enabled(session)) return;
        Path result = Path.of(project.getBuild().getDirectory(), RESULT);
        var report = new Properties();
        report.setProperty("format-version", "1");
        report.setProperty("rules", "SK001-SK009/" + pluginVersion);
        report.setProperty("module", project.getId());
        report.setProperty("status", "fail");
        try {
            verify(report);
            report.setProperty("status", "pass");
        } catch (IOException | IllegalArgumentException e) {
            String diagnostic = String.valueOf(e.getMessage());
            if (!diagnostic.startsWith("SK007:")) diagnostic = "SK008: check the Application build inputs: " + diagnostic;
            report.setProperty("diagnostic", diagnostic);
            throw new MojoFailureException(diagnostic, e);
        } catch (MojoFailureException failure) {
            report.setProperty("diagnostic", failure.getMessage());
            int number = 0;
            for (String finding : failure.getMessage().split("\\n")) {
                if (!finding.matches("SK00[1-9]: .*")) continue;
                String key = "finding." + number++ + ".";
                report.setProperty(key + "rule", finding.substring(0, 5));
                report.setProperty(key + "detail", finding.substring(7));
            }
            throw failure;
        } finally {
            try {
                Files.createDirectories(result.getParent());
                try (var output = Files.newOutputStream(result)) { report.store(output, null); }
            } catch (IOException e) {
                throw new MojoExecutionException("SK009: cannot write " + result, e);
            }
        }
        getLog().info("Kernel conformance: checked " + report.getProperty("contracts") + "; " + result);
    }

    private void verify(Properties report) throws IOException, MojoFailureException {
        var build = project.getBuild();
        Path classes = Path.of(build.getOutputDirectory());
        if (!(project.getContextValue(INDEX) instanceof Generation generated)
                || !generated.run().equals(project.getProperties().getProperty(RUN))
                || !Arrays.equals(generated.index(), Files.readAllBytes(classes.resolve(INDEX)))) {
            throw new MojoFailureException("SK008: run generate and package its unchanged Semantic Index in this build");
        }
        report.setProperty("run", generated.run());
        var index = new Properties();
        index.load(new StringReader(new String(generated.index(), StandardCharsets.UTF_8)));
        if (!pluginVersion.equals(index.getProperty("generator-version"))
                || !pluginVersion.equals(index.getProperty("kernel-version"))) {
            throw new MojoFailureException("SK008: Semantic Index and generator versions must match " + pluginVersion);
        }
        var runtime = dependency("saas-kernel", Artifact.SCOPE_COMPILE);
        var contracts = dependency("saas-kernel-acceptance-contract", Artifact.SCOPE_TEST);
        var expected = new Properties();
        String pins = session.getUserProperties().getProperty("kernel.conformance.identities");
        if (pins != null) {
            Path file = Path.of(pins).toRealPath();
            if (file.startsWith(project.getBasedir().toPath().toRealPath())) {
                throw new MojoFailureException("SK008: supply reviewed producer identities outside the Application module");
            }
            try (var input = Files.newInputStream(file)) { expected.load(input); }
        }
        // Capture all observed bytes even when the first expected pin disagrees.
        report.setProperty(PLUGIN, PackageCheck.sha256(pluginFile()));
        for (var artifact : java.util.List.of(runtime, contracts)) {
            report.setProperty(artifact.getArtifactId(), PackageCheck.sha256(artifact.getFile().toPath()));
        }
        report.setProperty("origin", pins == null ? "reactor" : "pinned");
        producer(report, expected, PLUGIN, pluginFile());
        if (!generated.pluginHash().equals(report.getProperty(PLUGIN))) {
            throw new MojoFailureException("SK008: generator plugin changed during this run; rebuild with one version");
        }
        producer(report, expected, runtime.getArtifactId(), runtime.getFile().toPath());
        producer(report, expected, contracts.getArtifactId(), contracts.getFile().toPath());
        if (!"jar".equals(project.getPackaging()) || project.getArtifact().getFile() == null) {
            throw new MojoFailureException("SK008: package a plain or Spring Boot Application JAR before verification");
        }
        var dependencies = DependencyCheck.verify(project, session, pluginArtifacts, runtime, index, report);
        if (!generated.review().equals(ProfileInputs.check(project, generated.index(), report)))
            throw new MojoFailureException("SK007: profile changed during this run; repeat with the pinned review");
        var application = new ApplicationChecks(index, generated.basePackage());
        String review = System.getenv("KERNEL_CONFORMANCE_OPERATIONS");
        Path operations = review == null ? null : Path.of(review);
        if (operations != null) report.setProperty("review", PackageCheck.sha256(operations));
        application.verify(classes, operations, report, dependencies);
        var required = new TreeSet<>(application.requiredContracts());
        var routes = application.protectedRoutes();
        if (!routes.isEmpty()) {
            required.add("HttpRouteContract");
            required.addAll(routes);
        }
        required.add("StorageLifecycleContract");
        required.add("AuthorisedDisclosureContract");
        report.setProperty("contracts", String.join(",", required));
        var mappings = routes.isEmpty() ? java.util.Map.<String, String>of() : application.httpRegistrations();
        var cases = ContractProof.verifiedCases(contracts.getFile().toPath(), Path.of(build.getTestOutputDirectory()),
                Path.of(build.getDirectory()), session.getStartTime().toInstant(), required, generated.run(),
                routes.isEmpty() ? "" : mappings.toString(), application, index, report);
        report.setProperty("verified-cases", Integer.toString(cases.size()));
        for (int i = 0; i < cases.size(); i++) report.setProperty("verified-case." + i, cases.get(i));
        int number = 0;
        for (String route : new TreeSet<>(routes)) {
            String key = "verified-route." + number++ + ".";
            String request = route.substring("HTTP:".length());
            report.setProperty(key + "request", request);
            report.setProperty(key + "handler", mappings.get(request));
        }
    }

    private void producer(Properties report, Properties expected, String id, Path file) throws IOException, MojoFailureException {
        String hash = report.getProperty(id);
        if ("reactor".equals(report.getProperty("origin"))) {
            for (var module : session.getProjects()) {
                if (GROUP.equals(module.getGroupId()) && id.equals(module.getArtifactId())
                        && pluginVersion.equals(module.getVersion()) && module.getArtifact().getFile() != null
                        && Files.isSameFile(file, module.getArtifact().getFile().toPath())) return;
            }
        } else if (hash.equals(expected.getProperty(id))) return;
        String pin = expected.getProperty(id, "");
        throw new MojoFailureException("SK008: cannot match " + id + ":" + pluginVersion
                + " expected=" + (pin.matches("[a-f0-9]{64}") ? pin : "missing-or-invalid") + " actual=" + hash
                + "; build producers with -am or supply trusted -Dkernel.conformance.identities=<file>");
    }

    private Artifact dependency(String id, String scope) throws MojoFailureException {
        return project.getArtifacts().stream().filter(a -> GROUP.equals(a.getGroupId()) && id.equals(a.getArtifactId())
                        && pluginVersion.equals(a.getVersion()) && a.getClassifier() == null && scope.equals(a.getScope()))
                .findFirst().orElseThrow(() -> new MojoFailureException("SK008: require " + GROUP + ":" + id + ":"
                        + pluginVersion + " in " + scope + " scope"));
    }
}
