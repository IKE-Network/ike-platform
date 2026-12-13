package network.ike.plugin.ws;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code ws:pull} on a repository whose local commits include merges — a
 * working-set root carrying unpushed sibling landings
 * ({@code Merge feature/<x> into main}).
 *
 * <p>The incident (ike-komet-wsr, 2026-12-12): {@code ws:pull} ran
 * {@code git pull --rebase} in the root, which was 16 commits ahead of
 * GitHub with three landings while GitHub's root had not moved. The rebase
 * flattened the merges, replayed the landings' {@code feature: set version
 * …} commits in a line, and stopped on a {@code pom.xml} version conflict —
 * leaving the root detached, mid-rebase, with conflict markers the sync
 * layer carried to every machine, while the goal ended
 * {@code BUILD SUCCESS}.
 *
 * <p>The fixture lands features the way the workspace goals do: each
 * feature branch sets a qualified version, updates and restores the
 * branches in {@code workspace.yaml}, strips the qualifier, and is merged
 * {@code --no-ff}; the slowest feature is updated from main midway, so a
 * flattening rebase interleaves two features' version commits.
 */
class PullKeepsMergesTest {

    @TempDir
    Path tempDir;

    private String originalUserDir;

    @BeforeEach
    void setUp() {
        originalUserDir = System.getProperty("user.dir");
    }

    @AfterEach
    void tearDown() {
        System.setProperty("user.dir", originalUserDir);
    }

    /**
     * The fixture really is the incident: a plain rebase onto an upstream
     * that has not moved flattens the landings and stops on
     * {@code pom.xml}. Guards the other tests against passing vacuously.
     */
    @Test
    void fixture_plainRebaseFlattensLandingsAndStopsOnPom() throws Exception {
        Path repo = repoWithUpstream("repo");
        landThreeFeatures(repo);

        int exit = execExit(repo, "git", "rebase");
        assertThat(exit).as("plain rebase over the landings stops").isNotZero();
        assertThat(capture(repo, "git", "diff", "--name-only", "--diff-filter=U"))
                .contains("pom.xml");
        exec(repo, "git", "rebase", "--abort");
    }

    @Test
    void mergesAheadOfUnmovedUpstream_upToDateAndUntouched() throws Exception {
        Path repo = repoWithUpstream("repo");
        landThreeFeatures(repo);
        String head = capture(repo, "git", "rev-parse", "HEAD");
        assertThat(capture(repo, "git", "rev-list", "--count", "--merges",
                "@{u}..HEAD")).as("three landings and slow's update from main")
                .isEqualTo("4");

        // In-flight work, the normal state of a synced tree: an up-to-date
        // repository must not be stashed (nor its WIP pushed to origin).
        Path notes = repo.resolve("notes.txt");
        Files.writeString(notes, "work in flight\n", StandardCharsets.UTF_8);
        FileTime before = Files.getLastModifiedTime(notes);
        Path readme = repo.resolve("README.md");
        Files.writeString(readme, "edited, not committed\n",
                StandardCharsets.UTF_8);
        FileTime readmeBefore = Files.getLastModifiedTime(readme);

        String report = pullBare(repo);

        assertThat(capture(repo, "git", "rev-parse", "HEAD")).isEqualTo(head);
        assertThat(capture(repo, "git", "branch", "--show-current"))
                .isEqualTo("main");
        assertNotMidOperation(repo);
        assertThat(Files.readString(repo.resolve("pom.xml"))).doesNotContain("<<<<<<<");
        assertThat(Files.getLastModifiedTime(notes)).isEqualTo(before);
        assertThat(Files.getLastModifiedTime(readme)).isEqualTo(readmeBefore);
        assertThat(capture(repo, "git", "for-each-ref", "refs/ws-stash"))
                .as("no auto-stash for a repository with nothing to take in")
                .isEmpty();
        assertThat(capture(upstream("repo"), "git", "for-each-ref",
                "refs/ws-stash")).isEmpty();
        assertThat(report)
                .contains("= up-to-date (16 ahead)")
                .doesNotContain("failed");
    }

    @Test
    void mergesAheadOfMovedUpstream_rootRebasedKeepingMerges() throws Exception {
        TestWorkspaceHelper helper = new TestWorkspaceHelper(tempDir);
        Path primary = helper.buildSiblingScenario();
        configure(primary);
        landThreeFeatures(primary);

        // GitHub's root moves on, in a file no landing touched.
        Path work = tempDir.resolve(".upstreams").resolve("work-primary");
        exec(work, "git", "pull", "--quiet", "origin", "main");
        Files.writeString(work.resolve("CONTRIBUTING.md"), "upstream\n",
                StandardCharsets.UTF_8);
        exec(work, "git", "add", "CONTRIBUTING.md");
        exec(work, "git", "commit", "-m", "Upstream root commit");
        exec(work, "git", "push", "origin", "main");

        PullWorkspaceMojo mojo = TestLog.createMojo(PullWorkspaceMojo.class);
        setField(mojo, "manifest", primary.resolve("workspace.yaml").toFile());
        String report = mojo.runGoal().content();

        assertNotMidOperation(primary);
        assertThat(capture(primary, "git", "branch", "--show-current"))
                .isEqualTo("main");
        assertThat(execExit(primary, "git", "merge-base", "--is-ancestor",
                "@{u}", "HEAD")).as("the upstream commit was taken in").isZero();
        assertThat(capture(primary, "git", "rev-list", "--count", "--merges",
                "@{u}..HEAD")).as("the landings and the update are still merges")
                .isEqualTo("4");
        assertThat(Files.readString(primary.resolve("pom.xml")))
                .doesNotContain("<<<<<<<")
                .contains("<version>1-SNAPSHOT</version>");
        assertThat(Files.exists(primary.resolve("CONTRIBUTING.md"))).isTrue();
        assertThat(report)
                .contains("✓ pulled (rebase, merges kept)")
                .contains("Upstream root commit")
                .doesNotContain("failed");
    }

    @Test
    void conflictingPull_abortedNamedAndWipRestored() throws Exception {
        Path repo = repoWithUpstream("repo");
        landThreeFeatures(repo);
        String head = capture(repo, "git", "rev-parse", "HEAD");

        // GitHub moves the version line the landings also touched.
        advanceUpstream("repo", "pom.xml",
                Files.readString(repo.resolve("pom.xml"))
                        .replace("1-SNAPSHOT", "2-SNAPSHOT"),
                "post-release: bump to 2-SNAPSHOT");

        Path readme = repo.resolve("README.md");
        Files.writeString(readme, "edited, not committed\n",
                StandardCharsets.UTF_8);

        WorkspaceReportException failure = pullBareFailing(repo);
        String report = failure.report().content();

        assertThat(failure.getMessage())
                .as("the goal fails, naming the repository (#1467)")
                .contains("1 of 1 repository failed to pull")
                .contains("repo (main)")
                .contains("conflict in pom.xml");
        assertNotMidOperation(repo);
        assertThat(capture(repo, "git", "branch", "--show-current"))
                .as("not left detached").isEqualTo("main");
        assertThat(capture(repo, "git", "rev-parse", "HEAD")).isEqualTo(head);
        assertThat(Files.readString(repo.resolve("pom.xml")))
                .doesNotContain("<<<<<<<")
                .contains("<version>1-SNAPSHOT</version>");
        assertThat(Files.readString(readme))
                .as("WIP restored after the abort")
                .isEqualTo("edited, not committed\n");
        assertThat(report)
                .contains("**Pull failed**")
                .contains("✗ failed")
                .contains("**repo**")
                .contains("conflict in pom.xml")
                .contains("rebase aborted")
                .contains("git pull --rebase=merges");
    }

    @Test
    void behindOnly_fastForwards() throws Exception {
        Path repo = repoWithUpstream("repo");
        advanceUpstream("repo", "CHANGES.md", "news\n", "Upstream news");

        String report = pullBare(repo);

        assertThat(capture(repo, "git", "rev-parse", "HEAD"))
                .isEqualTo(capture(repo, "git", "rev-parse", "@{u}"));
        assertThat(report)
                .contains("✓ pulled (fast-forward)")
                .contains("Upstream news");
    }

    @Test
    void linearAheadAndBehind_rebases() throws Exception {
        Path repo = repoWithUpstream("repo");
        Files.writeString(repo.resolve("local.txt"), "mine\n",
                StandardCharsets.UTF_8);
        exec(repo, "git", "add", "local.txt");
        exec(repo, "git", "commit", "-m", "Local work");
        advanceUpstream("repo", "CHANGES.md", "news\n", "Upstream news");

        String report = pullBare(repo);

        assertThat(capture(repo, "git", "rev-list", "--count", "@{u}..HEAD"))
                .isEqualTo("1");
        assertThat(capture(repo, "git", "rev-list", "--count", "HEAD..@{u}"))
                .isEqualTo("0");
        assertThat(capture(repo, "git", "rev-list", "--count", "--merges",
                "HEAD")).isEqualTo("0");
        assertThat(report)
                .contains("✓ pulled (rebase)")
                .doesNotContain("merges kept");
    }

    @Test
    void repositoryAlreadyMidRebase_refusedAndLeftAlone() throws Exception {
        Path repo = repoWithUpstream("repo");
        landThreeFeatures(repo);
        assertThat(execExit(repo, "git", "rebase")).isNotZero();
        advanceUpstream("repo", "CHANGES.md", "news\n", "Upstream news");

        WorkspaceReportException failure = pullBareFailing(repo);
        String report = failure.report().content();

        assertThat(failure.getMessage())
                .as("the goal fails, naming the repository (#1467)")
                .contains("✗ repo: repo is mid-rebase");
        assertThat(Files.exists(repo.resolve(".git").resolve("rebase-merge")))
                .as("a rebase this goal did not start is not aborted by it")
                .isTrue();
        assertThat(report)
                .contains("✗ failed")
                .contains("mid-rebase");
        exec(repo, "git", "rebase", "--abort");
    }

    // ── Fixture ──────────────────────────────────────────────────────

    /**
     * Land three features the way the workspace goals do, in the order
     * the incident had: {@code slow} is cut first and stays open while
     * {@code quick} and {@code other} land; {@code slow} is then updated
     * from main and lands last. 16 commits ahead, four of them merges:
     * three landings and {@code slow}'s update from main.
     */
    private static void landThreeFeatures(Path repo) throws Exception {
        if (!Files.exists(repo.resolve("branches.txt"))) {
            // The branch line every feature moves and restores — the
            // stand-in for workspace.yaml's branch fields — starts upstream.
            Files.writeString(repo.resolve("branches.txt"), "branch: main\n",
                    StandardCharsets.UTF_8);
            exec(repo, "git", "add", "branches.txt");
            exec(repo, "git", "commit", "-q", "-m", "Track the branch line");
            exec(repo, "git", "push", "-q", "origin", "main");
        }
        startFeature(repo, "slow");
        startFeature(repo, "quick");
        finishFeature(repo, "quick");
        startFeature(repo, "other");
        finishFeature(repo, "other");
        exec(repo, "git", "checkout", "-q", "feature/slow");
        exec(repo, "git", "merge", "--no-ff", "-q", "main",
                "-m", "update: merge main into feature/slow");
        finishFeature(repo, "slow");
    }

    private static void startFeature(Path repo, String feature) throws Exception {
        exec(repo, "git", "checkout", "-q", "-b", "feature/" + feature, "@{u}");
        setVersion(repo, "1-" + feature + "-SNAPSHOT",
                "feature: set version 1-" + feature + "-SNAPSHOT for feature/"
                        + feature);
        appendBranchLine(repo, "feature/" + feature,
                "workspace: update branches for feature/" + feature);
        exec(repo, "git", "checkout", "-q", "main");
    }

    private static void finishFeature(Path repo, String feature) throws Exception {
        exec(repo, "git", "checkout", "-q", "feature/" + feature);
        appendBranchLine(repo, "main",
                "workspace: restore branches + versions to main after feature/"
                        + feature);
        setVersion(repo, "1-SNAPSHOT",
                "merge-prep: strip branch qualifier from aggregator → 1-SNAPSHOT");
        exec(repo, "git", "checkout", "-q", "main");
        exec(repo, "git", "merge", "--no-ff", "-q", "feature/" + feature,
                "-m", "Merge feature/" + feature + " into main");
    }

    private static void setVersion(Path repo, String version, String message)
            throws Exception {
        Path pom = repo.resolve("pom.xml");
        String text = Files.readString(pom, StandardCharsets.UTF_8)
                .replaceFirst("<version>[^<]*</version>",
                        "<version>" + version + "</version>");
        Files.writeString(pom, text, StandardCharsets.UTF_8);
        exec(repo, "git", "commit", "-q", "-am", message);
    }

    /** A branch line in its own file, so only the version line conflicts. */
    private static void appendBranchLine(Path repo, String branch, String message)
            throws Exception {
        Path branches = repo.resolve("branches.txt");
        Files.writeString(branches, "branch: " + branch + "\n",
                StandardCharsets.UTF_8);
        exec(repo, "git", "add", "branches.txt");
        exec(repo, "git", "commit", "-q", "-m", message);
    }

    /**
     * A repository on {@code main} with a {@code pom.xml} at
     * {@code 1-SNAPSHOT}, pushed with tracking to a bare upstream.
     */
    private Path repoWithUpstream(String name) throws Exception {
        Path bare = upstream(name);
        Files.createDirectories(bare);
        exec(bare, "git", "init", "-q", "--bare", "-b", "main");

        Path repo = tempDir.resolve(name);
        Files.createDirectories(repo);
        exec(repo, "git", "init", "-q", "-b", "main");
        configure(repo);
        Files.writeString(repo.resolve("pom.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>com.test</groupId>
                    <artifactId>%s</artifactId>
                    <version>1-SNAPSHOT</version>
                    <packaging>pom</packaging>
                </project>
                """.formatted(name), StandardCharsets.UTF_8);
        Files.writeString(repo.resolve("README.md"), "readme\n",
                StandardCharsets.UTF_8);
        Files.writeString(repo.resolve(".gitignore"), ".ike/\nws*.md\n",
                StandardCharsets.UTF_8);
        exec(repo, "git", "add", ".");
        exec(repo, "git", "commit", "-q", "-m", "Initial commit");
        exec(repo, "git", "remote", "add", "origin",
                bare.toAbsolutePath().toString());
        exec(repo, "git", "push", "-q", "-u", "origin", "main");
        return repo;
    }

    private Path upstream(String name) {
        return tempDir.resolve(".upstreams").resolve(name + ".git");
    }

    /** Commit {@code content} to {@code file} on the upstream, from a clone. */
    private void advanceUpstream(String name, String file, String content,
                                 String message) throws Exception {
        Path clone = tempDir.resolve(".upstreams").resolve(name + "-advance");
        if (!Files.exists(clone)) {
            exec(tempDir.resolve(".upstreams"), "git", "clone", "-q",
                    upstream(name).toAbsolutePath().toString(),
                    clone.getFileName().toString());
            configure(clone);
        }
        exec(clone, "git", "pull", "-q", "origin", "main");
        Files.writeString(clone.resolve(file), content, StandardCharsets.UTF_8);
        exec(clone, "git", "add", file);
        exec(clone, "git", "commit", "-q", "-m", message);
        exec(clone, "git", "push", "-q", "origin", "main");
    }

    private void configure(Path repo) throws Exception {
        Path noHooks = Files.createDirectories(tempDir.resolve(".nohooks"));
        exec(repo, "git", "config", "core.hooksPath",
                noHooks.toAbsolutePath().toString());
        exec(repo, "git", "config", "commit.gpgsign", "false");
        exec(repo, "git", "config", "user.email", "test@example.com");
        exec(repo, "git", "config", "user.name", "Test");
    }

    /** Run {@code ws:pull} on a working set of one; returns the report. */
    private String pullBare(Path repo) {
        System.setProperty("user.dir", repo.toAbsolutePath().toString());
        PullWorkspaceMojo mojo = TestLog.createMojo(PullWorkspaceMojo.class);
        return mojo.runGoal().content();
    }

    /**
     * Run {@code ws:pull} on a working set of one whose pull fails; returns
     * the failure, which carries the report the goal writes before it fails
     * (IKE-Network/ike-issues#1467).
     */
    private WorkspaceReportException pullBareFailing(Path repo) {
        System.setProperty("user.dir", repo.toAbsolutePath().toString());
        PullWorkspaceMojo mojo = TestLog.createMojo(PullWorkspaceMojo.class);
        Throwable thrown = org.assertj.core.api.Assertions.catchThrowable(
                mojo::runGoal);
        assertThat(thrown).as("a failed pull fails the goal")
                .isInstanceOf(WorkspaceReportException.class);
        return (WorkspaceReportException) thrown;
    }

    private static void assertNotMidOperation(Path repo) {
        Path git = repo.resolve(".git");
        assertThat(Files.exists(git.resolve("rebase-merge"))).isFalse();
        assertThat(Files.exists(git.resolve("rebase-apply"))).isFalse();
        assertThat(Files.exists(git.resolve("MERGE_HEAD"))).isFalse();
    }

    // ── Process helpers ──────────────────────────────────────────────

    private static void exec(Path workDir, String... command) throws Exception {
        Process process = new ProcessBuilder(command)
                .directory(workDir.toFile())
                .redirectErrorStream(true)
                .start();
        String out = new String(process.getInputStream().readAllBytes(),
                StandardCharsets.UTF_8);
        int exitCode = process.waitFor();
        if (exitCode != 0) {
            throw new RuntimeException("Command failed (exit " + exitCode
                    + "): " + String.join(" ", command) + "\n" + out);
        }
    }

    private static int execExit(Path workDir, String... command) throws Exception {
        Process process = new ProcessBuilder(command)
                .directory(workDir.toFile())
                .redirectErrorStream(true)
                .start();
        process.getInputStream().readAllBytes();
        return process.waitFor();
    }

    private static String capture(Path workDir, String... command)
            throws Exception {
        Process process = new ProcessBuilder(command)
                .directory(workDir.toFile())
                .redirectErrorStream(true)
                .start();
        String out = new String(process.getInputStream().readAllBytes(),
                StandardCharsets.UTF_8);
        int exitCode = process.waitFor();
        if (exitCode != 0) {
            throw new RuntimeException("Command failed (exit " + exitCode
                    + "): " + String.join(" ", command) + "\n" + out);
        }
        return out.strip();
    }

    private static void setField(Object target, String fieldName, Object value)
            throws Exception {
        Field f = AbstractWorkspaceMojo.class.getDeclaredField(fieldName);
        f.setAccessible(true);
        f.set(target, value);
    }
}
