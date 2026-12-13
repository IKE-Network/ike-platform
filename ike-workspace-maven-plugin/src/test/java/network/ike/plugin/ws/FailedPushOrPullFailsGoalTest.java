package network.ike.plugin.ws;

import org.apache.maven.api.plugin.MojoException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * A failed push or pull fails the goal (IKE-Network/ike-issues#1467).
 *
 * <p>{@code ws:push} logged a refused push ("Repository not found") as
 * {@code Done: 0 pushed, 1 failed} and still ended {@code BUILD SUCCESS},
 * so a script checking the exit code took it as pushed. Each goal now tries
 * every repository, then fails naming each one that failed, with its report
 * written first.
 *
 * <p>No mocks: real repositories pushing to and pulling from bare
 * {@code file://} upstreams, one of which refuses pushes with a
 * {@code pre-receive} hook — what GitHub's refusal looks like to git.
 */
class FailedPushOrPullFailsGoalTest {

    private static final String[] MEMBERS = {"lib-a", "lib-b", "app-c"};

    @TempDir
    Path tempDir;

    private String originalUserDir;

    @BeforeEach
    void rememberUserDir() {
        originalUserDir = System.getProperty("user.dir");
    }

    @AfterEach
    void restoreUserDir() {
        System.setProperty("user.dir", originalUserDir);
    }

    // ── ws:push ──────────────────────────────────────────────────────

    @Test
    void singleRepository_refusedPushFailsGoalWithPlainRetry()
            throws Exception {
        // The incident's shape: a working set of one (ike-lab-documents),
        // run from inside the repository, whose remote refuses the push.
        // No workspace.yaml anywhere above it: a working set of one.
        Path bare = Files.createDirectories(upstream("lib-a"));
        exec(bare, "git", "init", "-q", "--bare", "-b", "main");
        Path libA = Files.createDirectories(tempDir.resolve("lib-a"));
        exec(libA, "git", "init", "-q", "-b", "main");
        configure(libA);
        Files.writeString(libA.resolve("README.md"), "readme\n",
                StandardCharsets.UTF_8);
        Files.writeString(libA.resolve(".gitignore"), "ws*.md\n.ike/\n",
                StandardCharsets.UTF_8);
        exec(libA, "git", "add", ".");
        exec(libA, "git", "commit", "-q", "-m", "Initial commit");
        exec(libA, "git", "remote", "add", "origin",
                bare.toAbsolutePath().toString());
        exec(libA, "git", "push", "-q", "-u", "origin", "main");
        Files.writeString(libA.resolve("new.txt"), "local work\n",
                StandardCharsets.UTF_8);
        exec(libA, "git", "add", "new.txt");
        exec(libA, "git", "commit", "-q", "-m", "feat: local work");
        refusePushes("lib-a");
        System.setProperty("user.dir", libA.toAbsolutePath().toString());

        PushMojo mojo = TestLog.createMojo(PushMojo.class);
        setField(mojo, "remote", "origin", PushMojo.class);

        WorkspaceReportException failure = expectFailure(mojo, "a failed push");

        assertThat(failure.getMessage())
                .contains("1 of 1 repository failed to push")
                .contains("✗ lib-a (main): remote: refused by the test's "
                        + "pre-receive hook")
                .contains("\n  git push origin main")
                .doesNotContain("(cd lib-a");
        assertThat(failure.report().content())
                .contains("**Push failed**")
                .contains("**lib-a**");
    }

    @Test
    void refusedPush_failsGoalNamingRepositoryAndReason() throws Exception {
        scaffoldWorkspace();
        commitEverywhere("feat: local work");
        refusePushes("lib-b");

        WorkspaceReportException failure = push(false);

        assertThat(failure.getMessage())
                .contains("ws:push")
                .contains("1 of 3 repositories failed to push")
                .contains("lib-b (main)")
                .contains("refused by the test's pre-receive hook")
                .contains("(cd lib-b && git push origin main)")
                .doesNotContain("lib-a (main)")
                .doesNotContain("app-c (main)");
    }

    @Test
    void refusedPush_othersStillPush() throws Exception {
        scaffoldWorkspace();
        commitEverywhere("feat: local work");
        refusePushes("lib-b");

        push(false);

        assertThat(upstreamHead("lib-a")).isEqualTo(localHead("lib-a"));
        assertThat(upstreamHead("app-c")).isEqualTo(localHead("app-c"));
        assertThat(upstreamHead("lib-b")).isNotEqualTo(localHead("lib-b"));
    }

    @Test
    void refusedPush_reportWrittenWithFailure() throws Exception {
        scaffoldWorkspace();
        commitEverywhere("feat: local work");
        refusePushes("lib-b");

        push(false);

        assertThat(readReport("push"))
                .contains("**Push failed**")
                .contains("1 of 3 repositories failed to push")
                .contains("2 pushed")
                .contains("1 failed")
                .contains("## Failures")
                .contains("**lib-b**")
                .contains("(cd lib-b && git push origin main)");
    }

    @Test
    void missingRemoteRepository_failsGoalNamingRepository() throws Exception {
        // GitHub's "Repository not found" — the remote is configured but
        // there is no repository behind it.
        scaffoldWorkspace();
        commitEverywhere("feat: local work");
        Path gone = tempDir.resolve(".upstreams").resolve("gone.git");
        exec(tempDir.resolve("lib-a"), "git", "remote", "set-url", "origin",
                gone.toUri().toString());

        WorkspaceReportException failure = push(false);

        assertThat(failure.getMessage())
                .contains("1 of 3 repositories failed to push")
                .contains("lib-a (main)")
                .contains("fatal:");
        assertThat(upstreamHead("lib-b")).isEqualTo(localHead("lib-b"));
    }

    @Test
    void failFast_stopsAtFirstFailureAndNamesTheRest() throws Exception {
        scaffoldWorkspace();
        commitEverywhere("feat: local work");
        refusePushes("lib-a");
        String libBBefore = upstreamHead("lib-b");
        String appCBefore = upstreamHead("app-c");

        WorkspaceReportException failure = push(true);

        assertThat(failure.getMessage())
                .contains("1 of 1 repository failed to push")
                .contains("lib-a (main)")
                .contains("not attempted: lib-b, app-c");
        assertThat(upstreamHead("lib-b")).isEqualTo(libBBefore);
        assertThat(upstreamHead("app-c")).isEqualTo(appCBefore);
        assertThat(readReport("push"))
                .contains("**Push failed**")
                .contains("2 not attempted")
                .contains("not attempted (`-DfailFast` stopped at the first failure)");
    }

    @Test
    void repositoryWithoutRemote_localOnlyAndGoalSucceeds() throws Exception {
        scaffoldWorkspace();
        commitEverywhere("feat: local work");
        exec(tempDir.resolve("app-c"), "git", "remote", "remove", "origin");

        PushMojo mojo = pushMojo(false);
        mojo.execute();

        assertThat(upstreamHead("lib-a")).isEqualTo(localHead("lib-a"));
        assertThat(readReport("push"))
                .contains("2 pushed")
                .contains("1 without 'origin' remote")
                .contains("no `origin` remote — local only")
                .doesNotContain("failed");
    }

    // ── ws:pull ──────────────────────────────────────────────────────

    @Test
    void conflictingPull_failsGoalAfterPullingTheOthers() throws Exception {
        scaffoldWorkspace();
        advanceUpstream("lib-a", "news.txt", "upstream news\n",
                "feat(remote): lib-a news");
        conflictIn("lib-b");

        PullWorkspaceMojo mojo = TestLog.createMojo(PullWorkspaceMojo.class);
        setField(mojo, "manifest", tempDir.resolve("workspace.yaml").toFile(),
                AbstractWorkspaceMojo.class);
        WorkspaceReportException failure = expectFailure(mojo, "a failed pull");

        assertThat(failure.getMessage())
                .contains("ws:pull")
                .contains("1 of 3 repositories failed to pull")
                .contains("lib-b (main)")
                .contains("conflict in shared.txt")
                .doesNotContain("lib-a (main)");
        assertThat(localHead("lib-a"))
                .as("lib-a pulled before the goal failed")
                .isEqualTo(upstreamHead("lib-a"));
        assertThat(readReport("pull"))
                .contains("**Pull failed**")
                .contains("**lib-b**");
    }

    // ── ws:sync ──────────────────────────────────────────────────────

    @Test
    void failedPull_failsSyncWithoutPushing() throws Exception {
        scaffoldWorkspace();
        Path libA = tempDir.resolve("lib-a");
        Files.writeString(libA.resolve("local.txt"), "mine\n",
                StandardCharsets.UTF_8);
        exec(libA, "git", "add", "local.txt");
        exec(libA, "git", "commit", "-m", "feat(local): lib-a work");
        String libABefore = upstreamHead("lib-a");
        conflictIn("lib-b");

        WsSyncMojo mojo = TestLog.createMojo(WsSyncMojo.class);
        setField(mojo, "manifest", tempDir.resolve("workspace.yaml").toFile(),
                AbstractWorkspaceMojo.class);
        setField(mojo, "remote", "origin", WsSyncMojo.class);
        WorkspaceReportException failure = expectFailure(mojo, "a failed pull");

        assertThat(failure.getMessage())
                .contains("ws:pull")
                .contains("lib-b (main)");
        assertThat(upstreamHead("lib-a"))
                .as("the push half did not run")
                .isEqualTo(libABefore);
        assertThat(readReport("sync"))
                .contains("**Sync failed**")
                .contains("**Pull failed**")
                .contains("_skipped — the pull failed_");
    }

    // ── Fixture ──────────────────────────────────────────────────────

    /**
     * A workspace of three subprojects, each a clone of its own bare
     * upstream, with git hooks isolated from the machine's global ones.
     */
    private void scaffoldWorkspace() throws Exception {
        new TestWorkspaceHelper(tempDir).buildWorkspaceWithUpstreams();
        for (String name : MEMBERS) {
            Path dir = tempDir.resolve(name);
            deleteRecursively(dir);
            exec(tempDir, "git", "clone", "-q",
                    upstream(name).toAbsolutePath().toString(), name);
            configure(dir);
        }
    }

    /** Commit one new file in every subproject. */
    private void commitEverywhere(String subject) throws Exception {
        for (String name : MEMBERS) {
            Path dir = tempDir.resolve(name);
            Files.writeString(dir.resolve("new.txt"), "added by " + name,
                    StandardCharsets.UTF_8);
            exec(dir, "git", "add", "new.txt");
            exec(dir, "git", "commit", "-m", subject + " in " + name);
        }
    }

    /**
     * Make {@code name}'s bare upstream refuse every push, the way a server
     * does: a {@code pre-receive} hook that says why and exits non-zero.
     */
    private void refusePushes(String name) throws Exception {
        Path hooks = Files.createDirectories(
                tempDir.resolve(".upstream-hooks").resolve(name));
        Path hook = hooks.resolve("pre-receive");
        Files.writeString(hook, """
                #!/bin/sh
                echo "refused by the test's pre-receive hook" >&2
                exit 1
                """, StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(hook,
                PosixFilePermissions.fromString("rwxr-xr-x"));
        // Local config, so a global core.hooksPath cannot shadow the hook.
        exec(upstream(name), "git", "config", "core.hooksPath",
                hooks.toAbsolutePath().toString());
    }

    /**
     * Commit a change to {@code shared.txt} locally and a different one on
     * the upstream, so a pull of {@code name} stops on a conflict.
     */
    private void conflictIn(String name) throws Exception {
        Path dir = tempDir.resolve(name);
        Files.writeString(dir.resolve("shared.txt"), "local line\n",
                StandardCharsets.UTF_8);
        exec(dir, "git", "add", "shared.txt");
        exec(dir, "git", "commit", "-m", "feat(local): shared.txt");
        advanceUpstream(name, "shared.txt", "upstream line\n",
                "feat(remote): shared.txt");
    }

    /** Commit {@code content} to {@code file} on the upstream, from a clone. */
    private void advanceUpstream(String name, String file, String content,
                                 String subject) throws Exception {
        Path clones = Files.createDirectories(tempDir.resolve(".advance"));
        Path clone = clones.resolve(name);
        exec(clones, "git", "clone", "-q",
                upstream(name).toAbsolutePath().toString(), name);
        configure(clone);
        Files.writeString(clone.resolve(file), content, StandardCharsets.UTF_8);
        exec(clone, "git", "add", file);
        exec(clone, "git", "commit", "-m", subject);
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

    private Path upstream(String name) {
        return tempDir.resolve(".upstreams").resolve("upstream-" + name + ".git");
    }

    private String localHead(String name) throws Exception {
        return capture(tempDir.resolve(name), "git", "rev-parse", "HEAD");
    }

    private String upstreamHead(String name) throws Exception {
        return capture(upstream(name), "git", "rev-parse", "refs/heads/main");
    }

    // ── Running the goals ────────────────────────────────────────────

    private PushMojo pushMojo(boolean failFast) throws Exception {
        PushMojo mojo = TestLog.createMojo(PushMojo.class);
        setField(mojo, "manifest", tempDir.resolve("workspace.yaml").toFile(),
                AbstractWorkspaceMojo.class);
        setField(mojo, "remote", "origin", PushMojo.class);
        setField(mojo, "failFast", failFast, PushMojo.class);
        return mojo;
    }

    /** Run {@code ws:push}, which must fail; return its failure. */
    private WorkspaceReportException push(boolean failFast) throws Exception {
        return expectFailure(pushMojo(failFast), "a failed push");
    }

    /**
     * Run {@code mojo} as Maven does, through {@code execute()}; it must
     * fail with a report to persist. Returns the failure.
     */
    private static WorkspaceReportException expectFailure(
            AbstractWorkspaceMojo mojo, String what) {
        Throwable thrown = catchThrowable(mojo::execute);
        assertThat(thrown)
                .as(what + " fails the goal, with its report written")
                .isInstanceOf(WorkspaceReportException.class)
                .isInstanceOf(MojoException.class);
        return (WorkspaceReportException) thrown;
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

    // ── Plumbing ─────────────────────────────────────────────────────

    private static void deleteRecursively(Path dir) throws Exception {
        if (!Files.exists(dir)) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.sorted(java.util.Comparator.reverseOrder())
                    .toList()) {
                Files.delete(p);
            }
        }
    }

    private static void exec(Path workDir, String... command) throws Exception {
        capture(workDir, command);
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

    private static void setField(Object target, String fieldName, Object value,
                                 Class<?> declaringClass) throws Exception {
        Field f = declaringClass.getDeclaredField(fieldName);
        f.setAccessible(true);
        f.set(target, value);
    }
}
