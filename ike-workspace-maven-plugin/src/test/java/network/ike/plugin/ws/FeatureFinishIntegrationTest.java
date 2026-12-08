package network.ike.plugin.ws;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Integration tests for feature-finish goals using real temp workspaces.
 *
 * <p>Tests squash-merge (default strategy) and no-ff merge across
 * workspace components.
 */
class FeatureFinishIntegrationTest {

    private static final String FEATURE_NAME = "test-finish";
    private static final String BRANCH_NAME = "feature/" + FEATURE_NAME;

    @TempDir
    Path tempDir;

    private TestWorkspaceHelper helper;

    @BeforeEach
    void setUp() throws Exception {
        helper = new TestWorkspaceHelper(tempDir);
        helper.buildWorkspace();

        for (String name : new String[]{"lib-a", "lib-b", "app-c"}) {
            Path subDir = tempDir.resolve(name);

            exec(subDir, "git", "checkout", "-b", BRANCH_NAME);

            Path pom = subDir.resolve("pom.xml");
            String pomContent = Files.readString(pom, StandardCharsets.UTF_8);
            String qualified = pomContent.replaceFirst(
                    "<version>(\\d+\\.\\d+\\.\\d+)-SNAPSHOT</version>",
                    "<version>$1-test-finish-SNAPSHOT</version>");
            Files.writeString(pom, qualified, StandardCharsets.UTF_8);

            exec(subDir, "git", "add", "pom.xml");
            exec(subDir, "git", "commit", "-m",
                    "feature: set branch-qualified version");

            // Add actual feature work (beyond just version change)
            Files.writeString(subDir.resolve("feature-work.txt"),
                    "feature content for " + name, StandardCharsets.UTF_8);
            exec(subDir, "git", "add", "feature-work.txt");
            exec(subDir, "git", "commit", "-m", "feature: add feature work");
        }

        Path wsYaml = helper.workspaceYaml();
        String yaml = Files.readString(wsYaml, StandardCharsets.UTF_8);
        yaml = yaml.replace("version: \"1.0.0-SNAPSHOT\"",
                            "version: \"1.0.0-test-finish-SNAPSHOT\"");
        yaml = yaml.replace("version: \"2.0.0-SNAPSHOT\"",
                            "version: \"2.0.0-test-finish-SNAPSHOT\"");
        yaml = yaml.replace("version: \"3.0.0-SNAPSHOT\"",
                            "version: \"3.0.0-test-finish-SNAPSHOT\"");
        // Update branch fields to match git — simulating what ws:feature-start does
        yaml = yaml.replace("branch: main", "branch: " + BRANCH_NAME);
        Files.writeString(wsYaml, yaml, StandardCharsets.UTF_8);
    }

    @Test
    void squash_dryRun_noMerge() throws Exception {
        FeatureFinishSquashDraftMojo mojo = TestLog.createMojo(FeatureFinishSquashDraftMojo.class);
        mojo.manifest = helper.workspaceYaml().toFile();
        mojo.feature = FEATURE_NAME;
        mojo.targetBranch = "main";
        mojo.message = "Should not happen";
        mojo.publish = false;

        mojo.execute();

        for (String name : new String[]{"lib-a", "lib-b", "app-c"}) {
            String branch = execCapture(tempDir.resolve(name),
                    "git", "rev-parse", "--abbrev-ref", "HEAD");
            assertThat(branch).isEqualTo(BRANCH_NAME);
        }
    }

    @Test
    void squash_mergesAndStripsVersions() throws Exception {
        FeatureFinishSquashDraftMojo mojo = TestLog.createMojo(FeatureFinishSquashDraftMojo.class);
        mojo.manifest = helper.workspaceYaml().toFile();
        mojo.feature = FEATURE_NAME;
        mojo.targetBranch = "main";
        mojo.message = "Squash feature";
        mojo.publish = true;

        mojo.execute();

        for (String name : new String[]{"lib-a", "lib-b", "app-c"}) {
            String branch = execCapture(tempDir.resolve(name),
                    "git", "rev-parse", "--abbrev-ref", "HEAD");
            assertThat(branch).isEqualTo("main");
        }

        // Versions stripped
        for (String name : new String[]{"lib-a", "lib-b", "app-c"}) {
            String pomContent = Files.readString(
                    tempDir.resolve(name).resolve("pom.xml"), StandardCharsets.UTF_8);
            assertThat(pomContent).doesNotContain("test-finish");
            assertThat(pomContent).contains("SNAPSHOT");
        }

        // Squash commits present (no "Merge" commits)
        for (String name : new String[]{"lib-a", "lib-b", "app-c"}) {
            String log = execCapture(tempDir.resolve(name),
                    "git", "log", "--oneline", "-3");
            assertThat(log).contains("Squash feature");
        }
    }

    // ── #1158: finish commit messages ────────────────────────────

    private static final String AUTHORED_MESSAGE = """
            Ship the widget

            - lib-a: the widget itself
            - app-c: shows it

            Refs: IKE-Network/ike-issues#1158""";

    private void addOwnCommit(String name) throws Exception {
        Path subDir = tempDir.resolve(name);
        Files.writeString(subDir.resolve("only-" + name + ".txt"), name, StandardCharsets.UTF_8);
        exec(subDir, "git", "add", "only-" + name + ".txt");
        exec(subDir, "git", "commit", "-m", name + ": work only in " + name);
    }

    private String lastMessage(String name) throws Exception {
        return execCapture(tempDir.resolve(name), "git", "log", "-1", "--format=%B");
    }

    @Test
    void squash_userMessage_isCommittedExactlyAsGiven() throws Exception {
        FeatureFinishSquashDraftMojo mojo = TestLog.createMojo(FeatureFinishSquashDraftMojo.class);
        mojo.manifest = helper.workspaceYaml().toFile();
        mojo.feature = FEATURE_NAME;
        mojo.targetBranch = "main";
        mojo.message = AUTHORED_MESSAGE;
        mojo.publish = true;

        mojo.execute();

        for (String name : new String[]{"lib-a", "lib-b", "app-c"}) {
            assertThat(lastMessage(name))
                    .as("%s squash message is -Dmessage, nothing appended", name)
                    .isEqualTo(AUTHORED_MESSAGE);
        }
    }

    @Test
    void squash_generatedMessage_listsOnlyTheMembersOwnCommits() throws Exception {
        addOwnCommit("lib-a");
        addOwnCommit("app-c");
        FeatureFinishSquashDraftMojo mojo = TestLog.createMojo(FeatureFinishSquashDraftMojo.class);
        mojo.manifest = helper.workspaceYaml().toFile();
        mojo.feature = FEATURE_NAME;
        mojo.targetBranch = "main";
        mojo.publish = true;

        mojo.execute();

        String libA = lastMessage("lib-a");
        String libB = lastMessage("lib-b");
        String appC = lastMessage("app-c");
        assertThat(libA).startsWith(BRANCH_NAME)
                .contains("lib-a: work only in lib-a", "feature: add feature work")
                .doesNotContain("app-c: work only in app-c");
        assertThat(appC).contains("app-c: work only in app-c")
                .doesNotContain("lib-a: work only in lib-a");
        assertThat(libB).contains("feature: add feature work")
                .doesNotContain("work only in");
        for (String message : new String[]{libA, libB, appC}) {
            assertThat(message).as("no per-repository sections").doesNotContain("## ");
        }
    }

    @Test
    void merge_userMessage_isCommittedExactlyAsGiven() throws Exception {
        FeatureFinishMergeDraftMojo mojo = TestLog.createMojo(FeatureFinishMergeDraftMojo.class);
        mojo.manifest = helper.workspaceYaml().toFile();
        mojo.feature = FEATURE_NAME;
        mojo.targetBranch = "main";
        mojo.message = AUTHORED_MESSAGE;
        mojo.publish = true;

        mojo.execute();

        for (String name : new String[]{"lib-a", "lib-b", "app-c"}) {
            assertThat(lastMessage(name))
                    .as("%s merge message is -Dmessage, nothing appended", name)
                    .isEqualTo(AUTHORED_MESSAGE);
        }
    }

    @Test
    void merge_generatedMessage_listsOnlyTheMembersOwnCommits() throws Exception {
        addOwnCommit("lib-b");
        FeatureFinishMergeDraftMojo mojo = TestLog.createMojo(FeatureFinishMergeDraftMojo.class);
        mojo.manifest = helper.workspaceYaml().toFile();
        mojo.feature = FEATURE_NAME;
        mojo.targetBranch = "main";
        mojo.publish = true;

        mojo.execute();

        assertThat(lastMessage("lib-b")).contains("lib-b: work only in lib-b");
        assertThat(lastMessage("lib-a")).doesNotContain("work only in");
        assertThat(lastMessage("app-c")).doesNotContain("work only in");
    }

    @Test
    void merge_preservesHistory() throws Exception {
        FeatureFinishMergeDraftMojo mojo = TestLog.createMojo(FeatureFinishMergeDraftMojo.class);
        mojo.manifest = helper.workspaceYaml().toFile();
        mojo.feature = FEATURE_NAME;
        mojo.targetBranch = "main";
        mojo.publish = true;

        mojo.execute();

        for (String name : new String[]{"lib-a", "lib-b", "app-c"}) {
            String branch = execCapture(tempDir.resolve(name),
                    "git", "rev-parse", "--abbrev-ref", "HEAD");
            assertThat(branch).isEqualTo("main");
        }

        // Merge commits present
        for (String name : new String[]{"lib-a", "lib-b", "app-c"}) {
            String log = execCapture(tempDir.resolve(name),
                    "git", "log", "--oneline", "-5");
            assertThat(log).contains(BRANCH_NAME);
        }
    }

    @Test
    void merge_dequalifiesAggregator_rootPomAndWorkspaceYaml()
            throws Exception {
        // The default setUp qualifies the subprojects + workspace.yaml but
        // leaves the workspace ROOT git-less. Build a coherent aggregator
        // timeline — main holds the base state, feature/test-finish holds the
        // qualified state, exactly what ws:feature-start produces — so finish
        // must de-qualify the root pom AND the manifest version fields
        // (ike-issues#768/#763), not just the subprojects.
        Path wsYaml = helper.workspaceYaml();
        // setUp left this qualified + branches=feature.
        String qualifiedYaml = Files.readString(wsYaml, StandardCharsets.UTF_8);
        String baseYaml = qualifiedYaml
                .replace("-test-finish-SNAPSHOT", "-SNAPSHOT")
                .replace("branch: " + BRANCH_NAME, "branch: main");
        String basePom = """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>com.test</groupId>
                    <artifactId>aggregator-root</artifactId>
                    <version>9.9.9-SNAPSHOT</version>
                    <packaging>pom</packaging>
                </project>
                """;

        // main = base aggregator state. The subproject dirs are their own git
        // repos, so the aggregator repo .gitignores them (as a real workspace
        // does) — otherwise the finish precondition sees them as uncommitted
        // changes.
        Files.writeString(wsYaml, baseYaml, StandardCharsets.UTF_8);
        Files.writeString(tempDir.resolve("pom.xml"), basePom, StandardCharsets.UTF_8);
        Files.writeString(tempDir.resolve(".gitignore"),
                "/lib-a/\n/lib-b/\n/app-c/\n*.md\n", StandardCharsets.UTF_8);
        exec(tempDir, "git", "init", "-b", "main");
        exec(tempDir, "git", "config", "commit.gpgsign", "false");
        exec(tempDir, "git", "config", "user.email", "root@example.com");
        exec(tempDir, "git", "config", "user.name", "Root");
        exec(tempDir, "git", "add", "pom.xml", "workspace.yaml", ".gitignore");
        exec(tempDir, "git", "commit", "-m", "base workspace root");

        // feature/test-finish = qualified aggregator state.
        exec(tempDir, "git", "checkout", "-b", BRANCH_NAME);
        Files.writeString(wsYaml, qualifiedYaml, StandardCharsets.UTF_8);
        Files.writeString(tempDir.resolve("pom.xml"),
                basePom.replace("9.9.9-SNAPSHOT", "9.9.9-test-finish-SNAPSHOT"),
                StandardCharsets.UTF_8);
        exec(tempDir, "git", "add", "pom.xml", "workspace.yaml");
        exec(tempDir, "git", "commit", "-m", "feature: qualify aggregator");

        FeatureFinishMergeDraftMojo mojo =
                TestLog.createMojo(FeatureFinishMergeDraftMojo.class);
        mojo.manifest = wsYaml.toFile();
        mojo.feature = FEATURE_NAME;
        mojo.targetBranch = "main";
        mojo.publish = true;
        mojo.execute();

        // The aggregator is back on main, fully de-qualified — the #763 fix.
        assertThat(execCapture(tempDir, "git", "rev-parse", "--abbrev-ref", "HEAD"))
                .isEqualTo("main");
        String rootPom = Files.readString(tempDir.resolve("pom.xml"),
                StandardCharsets.UTF_8);
        assertThat(rootPom).contains("<version>9.9.9-SNAPSHOT</version>");
        assertThat(rootPom).doesNotContain("test-finish");
        assertThat(Files.readString(wsYaml, StandardCharsets.UTF_8))
                .as("workspace.yaml version fields de-qualified (#763)")
                .doesNotContain("-test-finish-SNAPSHOT");
        // #768 acceptance: no qualifier anywhere in the working set.
        for (String name : new String[]{"lib-a", "lib-b", "app-c"}) {
            assertThat(Files.readString(tempDir.resolve(name).resolve("pom.xml"),
                    StandardCharsets.UTF_8)).doesNotContain("test-finish");
        }
    }

    /**
     * A checkpoint landed on main after the branch point (IKE-Network/
     * ike-issues#1099): its {@code sha:} pins sit under every {@code branch:}
     * line the feature branch rewrote, and next to the {@code version:}
     * lines it qualified. The finish restores the manifest's branch and
     * version fields on the feature branch BEFORE merging the root, so the
     * feature side's end state on those lines equals the merge base and the
     * no-ff merge cannot conflict by adjacency.
     */
    @Test
    void merge_rootStraddlesCheckpoint_finishesWithoutManifestConflict()
            throws Exception {
        buildAggregatorStraddlingCheckpoint();

        FeatureFinishMergeDraftMojo mojo =
                TestLog.createMojo(FeatureFinishMergeDraftMojo.class);
        mojo.manifest = helper.workspaceYaml().toFile();
        mojo.feature = FEATURE_NAME;
        mojo.targetBranch = "main";
        mojo.publish = true;
        mojo.execute();

        assertRootLandedWithCheckpoint();
    }

    @Test
    void squash_rootStraddlesCheckpoint_finishesWithoutManifestConflict()
            throws Exception {
        buildAggregatorStraddlingCheckpoint();

        FeatureFinishSquashDraftMojo mojo =
                TestLog.createMojo(FeatureFinishSquashDraftMojo.class);
        mojo.manifest = helper.workspaceYaml().toFile();
        mojo.feature = FEATURE_NAME;
        mojo.targetBranch = "main";
        mojo.publish = true;
        mojo.execute();

        assertRootLandedWithCheckpoint();
    }

    private static final String CHECKPOINT_SHA = "0123456789abcdef0123456789abcdef01234567";

    /**
     * The aggregator as a real working set has it when a checkpoint lands on
     * main after the branch point: main = base manifest plus a checkpoint's
     * {@code sha:} pin under every subproject {@code branch:} line; the
     * feature branch = branch fields on the feature and qualified versions
     * (what setUp already wrote to the manifest). The feature's edits and the
     * checkpoint's insertions are adjacent — the manifest conflict of
     * IKE-Network/ike-issues#1099.
     */
    private void buildAggregatorStraddlingCheckpoint() throws Exception {
        Path wsYaml = helper.workspaceYaml();
        String qualifiedYaml = Files.readString(wsYaml, StandardCharsets.UTF_8);
        String baseYaml = qualifiedYaml
                .replace("-test-finish-SNAPSHOT", "-SNAPSHOT")
                .replace("branch: " + BRANCH_NAME, "branch: main");
        String basePom = """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>com.test</groupId>
                    <artifactId>aggregator-root</artifactId>
                    <version>9.9.9-SNAPSHOT</version>
                    <packaging>pom</packaging>
                </project>
                """;

        Files.writeString(wsYaml, baseYaml, StandardCharsets.UTF_8);
        Files.writeString(tempDir.resolve("pom.xml"), basePom, StandardCharsets.UTF_8);
        Files.writeString(tempDir.resolve(".gitignore"),
                "/lib-a/\n/lib-b/\n/app-c/\n*.md\nws\uA789*.md\n", StandardCharsets.UTF_8);
        exec(tempDir, "git", "init", "-b", "main");
        exec(tempDir, "git", "config", "commit.gpgsign", "false");
        exec(tempDir, "git", "config", "user.email", "root@example.com");
        exec(tempDir, "git", "config", "user.name", "Root");
        exec(tempDir, "git", "add", "pom.xml", "workspace.yaml", ".gitignore");
        exec(tempDir, "git", "commit", "-m", "base workspace root");

        exec(tempDir, "git", "checkout", "-b", BRANCH_NAME);
        Files.writeString(wsYaml, qualifiedYaml, StandardCharsets.UTF_8);
        Files.writeString(tempDir.resolve("pom.xml"),
                basePom.replace("9.9.9-SNAPSHOT", "9.9.9-test-finish-SNAPSHOT"),
                StandardCharsets.UTF_8);
        exec(tempDir, "git", "add", "pom.xml", "workspace.yaml");
        exec(tempDir, "git", "commit", "-m", "feature: qualify aggregator");

        // The checkpoint on main, after the branch point.
        exec(tempDir, "git", "checkout", "main");
        Files.writeString(wsYaml, baseYaml.replace("    branch: main\n",
                "    branch: main\n    sha: \"" + CHECKPOINT_SHA + "\"\n"),
                StandardCharsets.UTF_8);
        exec(tempDir, "git", "add", "workspace.yaml");
        exec(tempDir, "git", "commit", "-m", "checkpoint: main-20260916-142630");
        exec(tempDir, "git", "checkout", BRANCH_NAME);
    }

    private void assertRootLandedWithCheckpoint() throws Exception {
        assertThat(execCapture(tempDir, "git", "rev-parse", "--abbrev-ref", "HEAD"))
                .as("the aggregator landed on main").isEqualTo("main");
        assertThat(execCapture(tempDir, "git", "status", "--porcelain"))
                .as("no uncommitted changes and no merge in progress").isEmpty();
        assertThat(tempDir.resolve(".git").resolve("MERGE_HEAD")).doesNotExist();
        String yaml = Files.readString(helper.workspaceYaml(), StandardCharsets.UTF_8);
        assertThat(yaml).doesNotContain("<<<<<<<").doesNotContain(">>>>>>>");
        // The subproject branch fields (four-space indent) are restored; the
        // defaults block is not this finish's to touch (setUp pointed it at the
        // feature branch, as the #535 test notes).
        assertThat(yaml.split("    branch: main", -1))
                .as("every subproject branch field restored to main").hasSize(4);
        assertThat(yaml).as("no subproject left on the feature branch")
                .doesNotContain("    branch: " + BRANCH_NAME);
        assertThat(yaml).as("versions de-qualified").doesNotContain("-test-finish-SNAPSHOT");
        assertThat(yaml.split("    sha: \"" + CHECKPOINT_SHA + "\"", -1))
                .as("the checkpoint's three pins survive the landing").hasSize(4);
        assertThat(Files.readString(tempDir.resolve("pom.xml"), StandardCharsets.UTF_8))
                .contains("<version>9.9.9-SNAPSHOT</version>");
    }

    @Test
    void merge_dequalifiesWorkspaceRootVersion_schema11Manifest()
            throws Exception {
        // Schema-1.1 sibling of merge_dequalifiesAggregator_*: the manifest
        // now carries a `workspace-root:` block whose `version:` is itself
        // qualified on the feature branch. finish must de-qualify that
        // workspace-root version too — the ManifestWriter.stripVersionQualifiers
        // path applied to the workspace-root field, end-to-end (#769/#768/#763).
        Path wsYaml = helper.workspaceYaml();
        // setUp left this qualified (subproject versions + branches=feature).
        // Promote it to schema 1.1 and prepend a qualified workspace-root block.
        String qualifiedSubprojectYaml =
                Files.readString(wsYaml, StandardCharsets.UTF_8)
                        .replace("schema-version: \"1.0\"",
                                 "schema-version: \"1.1\"");
        String qualifiedYaml = qualifiedSubprojectYaml.replace(
                "subprojects:",
                """
                workspace-root:
                  groupId: com.test
                  artifactId: aggregator-root
                  version: "1-test-finish-SNAPSHOT"

                subprojects:""");
        // The de-qualified (main) counterpart: workspace-root + subproject
        // versions back to base, branches back to main.
        String baseYaml = qualifiedYaml
                .replace("-test-finish-SNAPSHOT", "-SNAPSHOT")
                .replace("branch: " + BRANCH_NAME, "branch: main");
        String basePom = """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>com.test</groupId>
                    <artifactId>aggregator-root</artifactId>
                    <version>1-SNAPSHOT</version>
                    <packaging>pom</packaging>
                </project>
                """;

        // main = base aggregator state. The subproject dirs are their own git
        // repos, so the aggregator repo .gitignores them (as a real workspace
        // does) — otherwise the finish precondition sees them as uncommitted
        // changes.
        Files.writeString(wsYaml, baseYaml, StandardCharsets.UTF_8);
        Files.writeString(tempDir.resolve("pom.xml"), basePom, StandardCharsets.UTF_8);
        Files.writeString(tempDir.resolve(".gitignore"),
                "/lib-a/\n/lib-b/\n/app-c/\n*.md\n", StandardCharsets.UTF_8);
        exec(tempDir, "git", "init", "-b", "main");
        exec(tempDir, "git", "config", "commit.gpgsign", "false");
        exec(tempDir, "git", "config", "user.email", "root@example.com");
        exec(tempDir, "git", "config", "user.name", "Root");
        exec(tempDir, "git", "add", "pom.xml", "workspace.yaml", ".gitignore");
        exec(tempDir, "git", "commit", "-m", "base workspace root");

        // feature/test-finish = qualified aggregator state, including the
        // qualified workspace-root version.
        exec(tempDir, "git", "checkout", "-b", BRANCH_NAME);
        Files.writeString(wsYaml, qualifiedYaml, StandardCharsets.UTF_8);
        Files.writeString(tempDir.resolve("pom.xml"),
                basePom.replace("1-SNAPSHOT", "1-test-finish-SNAPSHOT"),
                StandardCharsets.UTF_8);
        exec(tempDir, "git", "add", "pom.xml", "workspace.yaml");
        exec(tempDir, "git", "commit", "-m", "feature: qualify aggregator");

        FeatureFinishMergeDraftMojo mojo =
                TestLog.createMojo(FeatureFinishMergeDraftMojo.class);
        mojo.manifest = wsYaml.toFile();
        mojo.feature = FEATURE_NAME;
        mojo.targetBranch = "main";
        mojo.publish = true;
        mojo.execute();

        // The aggregator is back on main, and the schema-1.1 workspace-root
        // version field is de-qualified to its base — the #769 acceptance.
        assertThat(execCapture(tempDir, "git", "rev-parse", "--abbrev-ref", "HEAD"))
                .isEqualTo("main");
        String yamlAfter = Files.readString(wsYaml, StandardCharsets.UTF_8);
        assertThat(yamlAfter)
                .as("workspace-root version de-qualified to base (#769)")
                .contains("version: \"1-SNAPSHOT\"")
                .doesNotContain("1-test-finish-SNAPSHOT");
        // No qualifier survives anywhere in the manifest's version fields.
        assertThat(yamlAfter)
                .as("no branch qualifier left in any manifest version field")
                .doesNotContain("-test-finish-SNAPSHOT");
    }

    @Test
    void inconsistentYamlBranch_skipsComponent() throws Exception {
        // Set workspace.yaml branches back to "main" while git is on feature
        Path wsYaml = helper.workspaceYaml();
        String yaml = Files.readString(wsYaml, StandardCharsets.UTF_8);
        yaml = yaml.replace("branch: " + BRANCH_NAME, "branch: main");
        Files.writeString(wsYaml, yaml, StandardCharsets.UTF_8);

        FeatureFinishSquashDraftMojo mojo = TestLog.createMojo(FeatureFinishSquashDraftMojo.class);
        mojo.manifest = helper.workspaceYaml().toFile();
        mojo.feature = FEATURE_NAME;
        mojo.targetBranch = "main";
        mojo.message = "Should skip all";
        mojo.publish = true;

        mojo.execute();

        // All components should still be on the feature branch — the
        // consistency check should have skipped them all.
        for (String name : new String[]{"lib-a", "lib-b", "app-c"}) {
            String branch = execCapture(tempDir.resolve(name),
                    "git", "rev-parse", "--abbrev-ref", "HEAD");
            assertThat(branch).isEqualTo(BRANCH_NAME);
        }
    }

    // ── #535: workspace.yaml reconciliation across partial runs ──

    @Test
    void squash_priorRunLeftYamlStale_reconcilesAlongsideFreshSquashes()
            throws Exception {
        // Simulate the user's two-step recovery from #532's pre-fix
        // abort: lib-a was processed by a prior run (local now on main,
        // local feature branch deleted) but workspace.yaml still pins
        // it to feature/test-finish. The current invocation should
        // squash lib-b and app-c AND reconcile lib-a's yaml entry, not
        // leave it stale.
        Path libA = tempDir.resolve("lib-a");
        exec(libA, "git", "checkout", "main");
        // Roll lib-a's main forward to where the squash would have left
        // it: just take the feature branch's final state as a single
        // commit on main.
        exec(libA, "git", "merge", "--squash", BRANCH_NAME);
        exec(libA, "git", "commit", "-m", "Prior-run squash of "
                + BRANCH_NAME);
        // Mirror the prior-run cleanup — local feature branch gone.
        exec(libA, "git", "branch", "-D", BRANCH_NAME);

        // Sanity-check the precondition: git on main, yaml still on
        // feature.
        String yaml = Files.readString(helper.workspaceYaml(),
                StandardCharsets.UTF_8);
        assertThat(yaml)
                .as("precondition: yaml still pins lib-a to feature branch")
                .contains("lib-a:")
                .contains("branch: " + BRANCH_NAME);

        FeatureFinishSquashDraftMojo mojo = TestLog.createMojo(
                FeatureFinishSquashDraftMojo.class);
        mojo.manifest = helper.workspaceYaml().toFile();
        mojo.feature = FEATURE_NAME;
        mojo.targetBranch = "main";
        mojo.message = "Finish across partial-run boundary";
        mojo.publish = true;

        mojo.execute();

        // Every subproject ends up on main.
        for (String name : new String[]{"lib-a", "lib-b", "app-c"}) {
            assertThat(execCapture(tempDir.resolve(name),
                    "git", "rev-parse", "--abbrev-ref", "HEAD"))
                    .as("subproject " + name + " should end on main")
                    .isEqualTo("main");
        }

        // workspace.yaml's lib-a branch is now main, not the stale
        // feature branch. Check the lib-a section specifically — the
        // workspace-level defaults block can still reference the
        // feature branch without affecting subproject pinning.
        String yamlAfter = Files.readString(helper.workspaceYaml(),
                StandardCharsets.UTF_8);
        int libAStart = yamlAfter.indexOf("  lib-a:");
        int libAEnd = yamlAfter.indexOf("  lib-b:");
        assertThat(libAStart).as("lib-a section must exist").isGreaterThan(0);
        assertThat(libAEnd).as("lib-b section must exist").isGreaterThan(libAStart);
        String libASection = yamlAfter.substring(libAStart, libAEnd);
        assertThat(libASection)
                .as("lib-a's workspace.yaml branch must be reconciled (#535)")
                .contains("branch: main")
                .doesNotContain("branch: " + BRANCH_NAME);
    }

    // ── #544: per-subproject squash kind + target HEAD in report ──

    @Test
    void squash_report_includesTargetHeadShaAndVersionOnlyMarker()
            throws Exception {
        // Roll lib-a's feature branch back so it has only the
        // version-qualifier commit — i.e. nothing the squash would
        // commit on main. lib-b and app-c keep their feature-work
        // commits as the helper set them up.
        Path libA = tempDir.resolve("lib-a");
        exec(libA, "git", "rm", "feature-work.txt");
        exec(libA, "git", "commit", "-m", "feature: revert feature work");

        FeatureFinishSquashDraftMojo mojo = TestLog.createMojo(
                FeatureFinishSquashDraftMojo.class);
        mojo.manifest = helper.workspaceYaml().toFile();
        mojo.feature = FEATURE_NAME;
        mojo.targetBranch = "main";
        mojo.message = "#544 report shape";
        mojo.publish = true;
        mojo.execute();

        String report = readReport("feature-finish-squash-publish");

        // #764: the report now renders through the shared
        // WorkingSetReportTable — uniform Member/Kind/Version/Branch/SHA/
        // Effect columns rather than the old Subproject/Status/<target> HEAD.
        assertThat(report)
                .as("table must use the shared working-set columns")
                .contains("Member")
                .contains("Kind")
                .contains("Version")
                .contains("Effect");

        // lib-a's row is the version-only no-op (after we removed
        // its feature-work commit). The Effect text now exposes this
        // explicitly rather than collapsing it into the count.
        assertThat(report)
                .as("version-only row must be marked, not silently absorbed")
                .contains("lib-a")
                .contains("version-only");

        // lib-b and app-c shipped real content, so their row's
        // target-HEAD SHA differs from main's pre-squash state.
        // Read the actual SHAs and assert they appear in the report
        // (shortened to 7 chars).
        String libBHead = execCapture(tempDir.resolve("lib-b"),
                "git", "rev-parse", "--short=7", "HEAD").trim();
        String appCHead = execCapture(tempDir.resolve("app-c"),
                "git", "rev-parse", "--short=7", "HEAD").trim();
        assertThat(report)
                .as("real-content subprojects expose their target SHA")
                .contains(libBHead)
                .contains(appCHead);

        // #763/#764: the workspace-root aggregator now has its own row,
        // labelled "aggregator" — it was previously absent from the table
        // even though the workspace repo is squash-merged like a subproject.
        assertThat(report)
                .as("the workspace-root aggregator must appear as a row")
                .contains("aggregator")
                .contains(tempDir.getFileName().toString());
    }

    // ── #763/#764: aggregator row carries the root POM version ──

    @Test
    void squash_report_includesAggregatorRowWithRootVersion()
            throws Exception {
        // Give the workspace root a real git repo + aggregator POM so the
        // aggregator row can carry a concrete version (the #763 fix: the
        // root's readPomVersion is now gathered like a subproject's). The
        // default helper scaffold leaves the root pom-less and git-less.
        String rootVersion = "9.9.9-aggregator-SNAPSHOT";
        Files.writeString(tempDir.resolve("pom.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>com.test</groupId>
                    <artifactId>aggregator-root</artifactId>
                    <version>%s</version>
                    <packaging>pom</packaging>
                </project>
                """.formatted(rootVersion), StandardCharsets.UTF_8);
        exec(tempDir, "git", "init", "-b", "main");
        exec(tempDir, "git", "config", "commit.gpgsign", "false");
        exec(tempDir, "git", "config", "user.email", "root@example.com");
        exec(tempDir, "git", "config", "user.name", "Root");
        exec(tempDir, "git", "add", "pom.xml", "workspace.yaml");
        exec(tempDir, "git", "commit", "-m", "Initial workspace root");

        FeatureFinishSquashDraftMojo mojo = TestLog.createMojo(
                FeatureFinishSquashDraftMojo.class);
        mojo.manifest = helper.workspaceYaml().toFile();
        mojo.feature = FEATURE_NAME;
        mojo.targetBranch = "main";
        mojo.message = "aggregator-row report";
        mojo.publish = false; // draft — read-only, leaves the tree intact
        mojo.execute();

        String report = readReport("feature-finish-squash-draft");

        // The aggregator row is present, labelled "aggregator", named for
        // the workspace-root directory, and — the #763 fix — carries the
        // root POM's version that a subproject-only table would have hidden.
        assertThat(report)
                .as("aggregator row must appear with its kind label")
                .contains("aggregator");
        assertThat(report)
                .as("aggregator row must be named for the workspace-root dir")
                .contains(tempDir.getFileName().toString());
        assertThat(report)
                .as("#763 fix: the root POM version must surface in the table")
                .contains(rootVersion);
    }

    // ── #569: draft report quality (preview effects + remediation) ──

    @Test
    void merge_draft_previewsEffectsAndPublishCommand() throws Exception {
        FeatureFinishMergeDraftMojo mojo = TestLog.createMojo(
                FeatureFinishMergeDraftMojo.class);
        mojo.manifest = helper.workspaceYaml().toFile();
        mojo.feature = FEATURE_NAME;
        mojo.targetBranch = "main";
        mojo.publish = false; // draft

        mojo.execute();

        // Preview-only: every subproject stays on the feature branch.
        for (String name : new String[]{"lib-a", "lib-b", "app-c"}) {
            assertThat(execCapture(tempDir.resolve(name),
                    "git", "rev-parse", "--abbrev-ref", "HEAD"))
                    .isEqualTo(BRANCH_NAME);
        }

        // The draft report now previews the consequential effects and
        // emits a copy-pasteable publish command (#569), reaching parity
        // with the squash variant.
        String report = readReport("feature-finish-merge-draft");
        assertThat(report)
                .contains("would merge")
                .contains("What publish will do")
                .contains("To publish")
                .contains("mvn " + WsGoal.FEATURE_FINISH_MERGE_PUBLISH.qualified());
    }

    @Test
    void squash_draft_predictsVersionOnlyNoop() throws Exception {
        // Revert lib-a's feature work so its branch carries only the
        // version-qualifier commit — a version-only branch the squash
        // would not commit on main.
        Path libA = tempDir.resolve("lib-a");
        exec(libA, "git", "rm", "feature-work.txt");
        exec(libA, "git", "commit", "-m", "feature: revert feature work");

        FeatureFinishSquashDraftMojo mojo = TestLog.createMojo(
                FeatureFinishSquashDraftMojo.class);
        mojo.manifest = helper.workspaceYaml().toFile();
        mojo.feature = FEATURE_NAME;
        mojo.targetBranch = "main";
        mojo.message = "draft prediction";
        mojo.publish = false; // draft

        mojo.execute();

        // Draft predicts lib-a as version-only while lib-b / app-c are
        // real content squashes — no longer a blanket "would squash".
        String report = readReport("feature-finish-squash-draft");
        assertThat(report)
                .contains("version-only — no commit expected")
                .contains("would squash");

        // Preview-only: lib-a stays on the feature branch.
        assertThat(execCapture(libA, "git", "rev-parse", "--abbrev-ref", "HEAD"))
                .isEqualTo(BRANCH_NAME);
    }

    @Test
    void squash_draft_pomContentIsNotVersionOnly() throws Exception {
        // #990: every member below changes only pom.xml, but only lib-a's
        // change is the branch qualifier merge-prep strips. The draft once
        // called all three version-only because no other file changed.
        Path libA = tempDir.resolve("lib-a");
        exec(libA, "git", "rm", "feature-work.txt");
        exec(libA, "git", "commit", "-m", "feature: revert feature work");

        // lib-b gains a real property, as komet-desktop gained a property
        // and an artifactItem when ike-komet-wsr꞉listing-colours finished.
        Path libB = tempDir.resolve("lib-b");
        exec(libB, "git", "rm", "feature-work.txt");
        Path libBPom = libB.resolve("pom.xml");
        Files.writeString(libBPom, Files.readString(libBPom, StandardCharsets.UTF_8)
                .replace("</project>", """
                            <properties>
                                <listing.colours>true</listing.colours>
                            </properties>
                        </project>"""), StandardCharsets.UTF_8);
        exec(libB, "git", "add", "pom.xml");
        exec(libB, "git", "commit", "-m", "feature: add a property");

        // app-c loses its dependency's version pin, as tinkar-core did on
        // 2026-11-16: one removed line, no qualifier involved.
        Path appC = tempDir.resolve("app-c");
        exec(appC, "git", "rm", "feature-work.txt");
        Path appCPom = appC.resolve("pom.xml");
        String appCContent = Files.readString(appCPom, StandardCharsets.UTF_8);
        String unpinned = appCContent.replace(
                "            <version>1.0.0-SNAPSHOT</version>\n", "");
        assertThat(unpinned).as("fixture: app-c's dependency carries a pin")
                .isNotEqualTo(appCContent);
        Files.writeString(appCPom, unpinned, StandardCharsets.UTF_8);
        exec(appC, "git", "add", "pom.xml");
        exec(appC, "git", "commit", "-m", "build: remove intra-reactor version pins");

        FeatureFinishSquashDraftMojo draft = TestLog.createMojo(
                FeatureFinishSquashDraftMojo.class);
        draft.manifest = helper.workspaceYaml().toFile();
        draft.feature = FEATURE_NAME;
        draft.targetBranch = "main";
        draft.publish = false;
        draft.execute();

        String draftReport = readReport("feature-finish-squash-draft");
        assertThat(reportRow(draftReport, "lib-a"))
                .as("a qualifier-only POM change is version-only")
                .contains("version-only — no commit expected");
        assertThat(reportRow(draftReport, "lib-b"))
                .as("an added property is content, not version-only")
                .contains("would squash-merge")
                .doesNotContain("version-only");
        assertThat(reportRow(draftReport, "app-c"))
                .as("a removed version pin is content, not version-only")
                .contains("would squash-merge")
                .doesNotContain("version-only");

        // The prediction agrees with what publish then does.
        FeatureFinishSquashDraftMojo publish = TestLog.createMojo(
                FeatureFinishSquashDraftMojo.class);
        publish.manifest = helper.workspaceYaml().toFile();
        publish.feature = FEATURE_NAME;
        publish.targetBranch = "main";
        publish.publish = true;
        publish.execute();

        String publishReport = readReport("feature-finish-squash-publish");
        assertThat(reportRow(publishReport, "lib-a"))
                .contains("version-only — no commit");
        assertThat(reportRow(publishReport, "lib-b"))
                .contains("squash-merged")
                .doesNotContain("version-only");
        assertThat(reportRow(publishReport, "app-c"))
                .contains("squash-merged")
                .doesNotContain("version-only");
        assertThat(Files.readString(libBPom, StandardCharsets.UTF_8))
                .as("lib-b's property landed on main")
                .contains("<listing.colours>true</listing.colours>")
                .doesNotContain(FEATURE_NAME);
    }

    /**
     * The report table row for {@code member}: the Markdown line whose
     * first cell names it.
     */
    private static String reportRow(String report, String member) {
        Pattern firstCell = Pattern.compile(
                "^\\|\\s*`?" + Pattern.quote(member) + "`?\\s*\\|.*");
        return report.lines()
                .filter(line -> firstCell.matcher(line).matches())
                .findFirst()
                .orElseThrow(() -> new AssertionError(
                        "No report row for " + member + " in:\n" + report));
    }

    private String readReport(String goalStem) throws Exception {
        try (Stream<Path> stream = Files.list(tempDir)) {
            Path reportFile = stream
                    .filter(p -> p.getFileName().toString().endsWith(".md"))
                    .filter(p -> p.getFileName().toString().contains(goalStem))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError(
                            "No report file matching '" + goalStem
                                    + "' in " + tempDir));
            return Files.readString(reportFile, StandardCharsets.UTF_8);
        }
    }

    // ── Helpers ──────────────────────────────────────────────────

    private void exec(Path workDir, String... command) throws Exception {
        Process process = new ProcessBuilder(command)
                .directory(workDir.toFile())
                .redirectErrorStream(true)
                .start();
        process.getInputStream().readAllBytes();
        int exitCode = process.waitFor();
        if (exitCode != 0) {
            throw new RuntimeException(
                    "Command failed (exit " + exitCode + "): "
                            + String.join(" ", command));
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
                            + String.join(" ", command));
        }
        return output;
    }
}
