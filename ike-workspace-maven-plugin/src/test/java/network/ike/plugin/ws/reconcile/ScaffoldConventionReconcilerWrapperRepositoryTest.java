package network.ike.plugin.ws.reconcile;

import network.ike.plugin.ws.MavenWrapper;
import network.ike.plugin.ws.TestLog;
import network.ike.workspace.ManifestReader;
import network.ike.workspace.WorkspaceGraph;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The scaffold-convention {@code mvnw} step reports a workspace-root
 * wrapper that downloads Maven from Maven Central, so
 * {@code ws:scaffold-publish} moves it to the IKE Nexus
 * (IKE-Network/ike-issues#1451). Detect only: the reconciler's apply
 * also touches {@code ~/.gitignore_global}, which a test must not write.
 */
class ScaffoldConventionReconcilerWrapperRepositoryTest {

    private static final String VERSION = "4.0.0-rc-7";

    private static final String MANIFEST = """
            schema-version: "1.0"
            defaults:
              branch: main
              maven-version: "4.0.0-rc-7"
            subprojects: {}
            """;

    private static WorkspaceContext ctx(Path root) throws IOException {
        Path manifest = root.resolve("workspace.yaml");
        Files.writeString(manifest, MANIFEST, StandardCharsets.UTF_8);
        return new WorkspaceContext(
                root.toFile(),
                manifest,
                new WorkspaceGraph(ManifestReader.read(manifest)),
                new ReconcilerOptions(Map.of()),
                new TestLog());
    }

    @Test
    void centralRootWrapperIsDrift(@TempDir Path root) throws IOException {
        MavenWrapper.writeMissingFiles(root, VERSION);
        Files.writeString(root.resolve(".mvn/wrapper/maven-wrapper.properties"),
                "distributionType=only-script\n"
                + "distributionUrl=https://repo.maven.apache.org/maven2/org/"
                + "apache/maven/apache-maven/" + VERSION + "/apache-maven-"
                + VERSION + "-bin.zip\n",
                StandardCharsets.UTF_8);

        DriftReport drift = new ScaffoldConventionReconciler().detect(ctx(root));

        assertThat(drift.detailLines()).contains(
                "mvnw: download Maven from " + MavenWrapper.DISTRIBUTION_REPOSITORY
                + " (now https://repo.maven.apache.org/maven2)");
    }

    @Test
    void nexusRootWrapperIsNotDrift(@TempDir Path root) throws IOException {
        MavenWrapper.writeMissingFiles(root, VERSION);

        DriftReport drift = new ScaffoldConventionReconciler().detect(ctx(root));

        assertThat(drift.detailLines())
                .noneMatch(line -> line.startsWith("mvnw:"));
    }
}
