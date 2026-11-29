package network.ike.plugin.ws;

import org.apache.maven.api.plugin.MojoException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Integration tests for {@link FeatureStartSiblingDraftMojo}
 * (IKE-Network/ike-issues#770): the read-only preview of a sibling-clone
 * feature start. It writes a plan + preflight report and makes no clone.
 */
class FeatureStartSiblingDraftTest {

    private static final List<String> COMPONENTS = List.of("lib-a", "lib-b", "app-c");

    @TempDir
    Path tempDir;

    private Path primary;

    @BeforeEach
    void setUp() throws Exception {
        primary = new TestWorkspaceHelper(tempDir).buildSiblingScenario();
    }

    @Test
    void draft_writesPlanAndPreflight_makesNoClone() throws Exception {
        FeatureStartSiblingDraftMojo mojo =
                TestLog.createMojo(FeatureStartSiblingDraftMojo.class);
        mojo.manifest = primary.resolve("workspace.yaml").toFile();
        mojo.feature = "jira-456";

        mojo.execute();

        // No sibling directory created — this is a preview.
        assertThat(tempDir.resolve("primary꞉jira-456")).doesNotExist();

        // The primary is untouched, still on main.
        assertThat(branch(primary)).isEqualTo("main");

        String report = readReport("feature-start-sibling-draft");

        // Plan section: the sibling dir, branch, base, and every member.
        assertThat(report).contains("Preview").contains("no clone");
        assertThat(report).contains("primary꞉jira-456");
        assertThat(report).contains("feature/jira-456");
        assertThat(report).contains("Plan");
        assertThat(report).contains("primary").contains("aggregator");
        for (String name : COMPONENTS) {
            assertThat(report).as("plan row for " + name).contains(name);
        }

        // Preflight section with the checks (local-origin model, #992).
        assertThat(report).contains("Preflight");
        assertThat(report).contains("already exist");
        assertThat(report).contains("materialized");
        assertThat(report).contains("Base branch");

        // Clone-cost note: local-path clone, origin = parent member (#992).
        assertThat(report).contains("Clone cost")
                .contains("local member path").contains("origin");

        // Base resolved from main (the manifest base).
        assertThat(report).contains("**Base:** `main`");
    }

    @Test
    void draft_onFeatureBranch_withoutFrom_refusesWithGuard() throws Exception {
        // Off the manifest base, no -Dfrom — the same guard the publish mojo
        // applies must abort the preview.
        execCapture(primary, "git", "checkout", "-b", "feature/wip");

        FeatureStartSiblingDraftMojo mojo =
                TestLog.createMojo(FeatureStartSiblingDraftMojo.class);
        mojo.manifest = primary.resolve("workspace.yaml").toFile();
        mojo.feature = "jira-456";

        assertThatThrownBy(mojo::execute)
                .isInstanceOf(MojoException.class)
                .hasMessageContaining("not the base branch")
                .hasMessageContaining("-Dfrom=feature/wip");
    }

    @Test
    void draft_onFeatureBranch_withFrom_previews() throws Exception {
        execCapture(primary, "git", "checkout", "-b", "feature/wip");

        FeatureStartSiblingDraftMojo mojo =
                TestLog.createMojo(FeatureStartSiblingDraftMojo.class);
        mojo.manifest = primary.resolve("workspace.yaml").toFile();
        mojo.feature = "jira-456";
        mojo.from = "feature/wip";

        mojo.execute();

        assertThat(tempDir.resolve("primary꞉jira-456")).doesNotExist();
        String report = readReport("feature-start-sibling-draft");
        assertThat(report).contains("**Base:** `feature/wip`");
    }

    @Test
    void draft_previewsPinRemoval_andSaysWhichVersionsItKeeps() throws Exception {
        // The publish commits "build: remove intra-reactor version pins" in
        // every cloned member; the draft says so beforehand, and names the
        // versions it keeps because Maven 4 would not infer them
        // (IKE-Network/ike-issues#1137).
        Path libA = primary.resolve("lib-a");
        Path integration = writeReactor(libA);
        String integrationPom = Files.readString(integration, StandardCharsets.UTF_8);
        String headBefore = execCapture(libA, "git", "rev-parse", "HEAD");

        List<String> lines = new ArrayList<>();
        FeatureStartSiblingDraftMojo mojo = new FeatureStartSiblingDraftMojo();
        TestLog.injectInto(mojo, new TestLog() {
            @Override
            public void info(CharSequence message) {
                lines.add(message.toString());
            }
        });
        mojo.manifest = primary.resolve("workspace.yaml").toFile();
        mojo.feature = "jira-456";

        mojo.execute();

        assertThat(lines).anySatisfy(line -> assertThat(line)
                .contains("[draft] lib-a/sub-integration/pom.xml")
                .contains("intra-reactor pin sub-api ${project.version} would be removed"));
        assertThat(lines).anySatisfy(line -> assertThat(line)
                .contains("lib-a/sub-integration/pom.xml")
                .contains("sub-core ${project.version} is kept")
                .contains("its groupId ${project.groupId} is not literal"));
        assertThat(lines).noneMatch(line -> line.contains("sub-core ${project.version} would be removed"));

        // A preview: the member's POM and head are as they were.
        assertThat(Files.readString(integration, StandardCharsets.UTF_8)).isEqualTo(integrationPom);
        assertThat(execCapture(libA, "git", "rev-parse", "HEAD")).isEqualTo(headBefore);
        assertThat(execCapture(libA, "git", "status", "--porcelain")).isEmpty();
    }

    // ── Helpers ──────────────────────────────────────────────────────

    /**
     * Rewrites a member as a 4.1.0 reactor of sub-core, sub-api and
     * sub-integration, and commits it. sub-integration depends on sub-api
     * by its literal groupId and on sub-core by {@code ${project.groupId}},
     * both at {@code ${project.version}}.
     *
     * @param member the member's directory in the primary
     * @return sub-integration's POM
     */
    private Path writeReactor(Path member) throws Exception {
        String head = """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.1.0">
                    <modelVersion>4.1.0</modelVersion>
                """;
        String parent = """
                    <parent>
                        <groupId>com.test</groupId>
                        <artifactId>lib-a</artifactId>
                        <version>1.0.0-SNAPSHOT</version>
                    </parent>
                """;
        Files.writeString(member.resolve("pom.xml"), head + """
                    <groupId>com.test</groupId>
                    <artifactId>lib-a</artifactId>
                    <version>1.0.0-SNAPSHOT</version>
                    <packaging>pom</packaging>
                    <subprojects>
                        <subproject>sub-core</subproject>
                        <subproject>sub-api</subproject>
                        <subproject>sub-integration</subproject>
                    </subprojects>
                </project>
                """, StandardCharsets.UTF_8);
        for (String sub : List.of("sub-core", "sub-api")) {
            Files.createDirectories(member.resolve(sub));
            Files.writeString(member.resolve(sub).resolve("pom.xml"), head + parent
                    + "    <artifactId>" + sub + "</artifactId>\n</project>\n",
                    StandardCharsets.UTF_8);
        }
        Path integration = member.resolve("sub-integration").resolve("pom.xml");
        Files.createDirectories(integration.getParent());
        Files.writeString(integration, head + parent + """
                    <artifactId>sub-integration</artifactId>
                    <dependencies>
                        <dependency>
                            <groupId>com.test</groupId>
                            <artifactId>sub-api</artifactId>
                            <version>${project.version}</version>
                        </dependency>
                        <dependency>
                            <groupId>${project.groupId}</groupId>
                            <artifactId>sub-core</artifactId>
                            <version>${project.version}</version>
                        </dependency>
                    </dependencies>
                </project>
                """, StandardCharsets.UTF_8);
        execCapture(member, "git", "add", ".");
        execCapture(member, "git", "-c", "user.name=Test", "-c", "user.email=test@example.com",
                "commit", "-m", "Make lib-a a reactor with intra-reactor dependencies");
        return integration;
    }

    private String branch(Path repo) throws Exception {
        return execCapture(repo, "git", "rev-parse", "--abbrev-ref", "HEAD");
    }

    private String readReport(String goalStem) throws Exception {
        try (Stream<Path> stream = Files.list(primary)) {
            Path reportFile = stream
                    .filter(p -> p.getFileName().toString().endsWith(".md"))
                    .filter(p -> p.getFileName().toString().contains(goalStem))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError(
                            "No report file matching '" + goalStem
                                    + "' in " + primary));
            return Files.readString(reportFile, StandardCharsets.UTF_8);
        }
    }

    private String execCapture(Path workDir, String... command) throws Exception {
        Process process = new ProcessBuilder(command)
                .directory(workDir.toFile())
                .redirectErrorStream(true)
                .start();
        String output = new String(process.getInputStream().readAllBytes(),
                StandardCharsets.UTF_8).trim();
        int exitCode = process.waitFor();
        if (exitCode != 0) {
            throw new RuntimeException(
                    "Command failed (exit " + exitCode + "): "
                            + String.join(" ", command) + "\n" + output);
        }
        return output;
    }
}
