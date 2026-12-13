package network.ike.plugin.ws;

import network.ike.plugin.support.GoalReportBuilder;
import network.ike.plugin.ws.vcs.VcsOperations;

import network.ike.workspace.WorkingSet;
import network.ike.workspace.WorkspaceGraph;
import org.apache.maven.api.plugin.MojoException;
import org.apache.maven.api.plugin.annotations.Mojo;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Pull latest changes across the workspace.
 *
 * <p>When the workspace root is itself a git repository (i.e., it has a
 * {@code .git} directory), it is pulled first so any changes to the root
 * POM or {@code workspace.yaml} land before subproject operations run.
 * Then each cloned subproject is pulled in topological order
 * (dependencies first). Uninitialized components are skipped with a
 * warning.
 *
 * <p>Each repository is pulled the least invasive way that takes its
 * upstream's commits in:
 * <ul>
 *   <li><b>Up to date</b> — the upstream is already an ancestor of
 *       {@code HEAD} (however many local commits, merges included, are
 *       ahead): reported, not touched.</li>
 *   <li><b>Behind only</b> — fast-forward.</li>
 *   <li><b>Diverged</b> — rebase the local commits onto the upstream;
 *       with {@code --rebase-merges} when they include merge commits (a
 *       working-set root's sibling landings), so merges are kept, never
 *       flattened.</li>
 * </ul>
 * A pull that stops is aborted, so a repository is never left
 * mid-rebase; the report names it and the conflicting files.
 *
 * <p>When any repository's pull failed — stopped and aborted, refused
 * because the repository is mid-rebase or mid-merge, or a failed fetch —
 * the goal fails once every repository has been tried, naming each one,
 * after writing its report (IKE-Network/ike-issues#1467). A repository
 * with no upstream is reported, not failed.
 *
 * <p><strong>Single repo (no {@code workspace.yaml})</strong>: operates on
 * the current repository only — a working set of one — pulling its tracked
 * branch the same way. The scope is resolved via
 * {@link #resolveWorkingSet()} (IKE-Network/ike-issues#703, completing the
 * #611 working-set migration so {@code ws:pull} matches {@code ws:commit} /
 * {@code ws:push}).
 *
 * <pre>{@code
 * mvn ws:pull
 * }</pre>
 */
@Mojo(name = "pull", projectRequired = false, aggregator = true)
public class PullWorkspaceMojo extends AbstractWorkspaceMojo {

    /** Creates this goal instance. */
    public PullWorkspaceMojo() {}

    @Override
    protected WorkspaceReportSpec runGoal() throws MojoException {
        // Resolve the scope once: a workspace pulls its subprojects + root;
        // a bare repo is a working set of one (IKE-Network/ike-issues#703,
        // completing the #611 working-set migration).
        WorkingSet workingSet = resolveWorkingSet();
        if (!workingSet.isWorkspace()) {
            return pullSingleRepo(workingSet.root().toFile(),
                    workingSet.members().getFirst().name());
        }
        return pullWorkspace();
    }

    /**
     * Pull every member of a workspace: the workspace root first (so any
     * update to the root POM or {@code workspace.yaml} is observed before
     * subproject pulls, #179), then each cloned subproject in topological
     * order. Gated by a workspace-wide working-tree-clean preflight
     * (#132/#154).
     *
     * @return the pull report for the workspace
     */
    private WorkspaceReportSpec pullWorkspace() throws MojoException {
        WorkspaceGraph graph = loadGraph();
        File root = workspaceRoot();

        Set<String> targets = graph.manifest().subprojects().keySet();

        List<String> sorted = graph.topologicalSort(new LinkedHashSet<>(targets));

        // Sync goal (#780): rather than refuse on uncommitted work — the
        // normal state of a Syncthing-bridged workspace — each repo's WIP is
        // auto-stashed before its pull and re-applied after (see pullStashed).
        printPullBanner();

        List<PullRow> rows = new ArrayList<>();

        // Pull workspace root if it has a .git directory (#179). Must run
        // before subproject pulls so any update to the root POM or
        // workspace.yaml is observed by downstream steps.
        if (new File(root, ".git").exists()) {
            rows.add(pullStashed(root, "workspace root", true));
        }

        for (String name : sorted) {
            File dir = new File(root, name);
            File gitDir = new File(dir, ".git");

            if (!gitDir.exists()) {
                getLog().info(Ansi.yellow("  ⚠ ") + name + " — not cloned, skipping");
                rows.add(PullRow.notCloned(name));
                continue;
            }
            rows.add(pullStashed(dir, name, false));
        }

        WorkspaceReportSpec spec = pullReport(rows);
        PostMutationSync.refresh(root, getLog());
        return failOnFailedPulls(rows, spec);
    }

    /**
     * Pull a single repository — a working set of one (no
     * {@code workspace.yaml}, IKE-Network/ike-issues#703). Applies the same
     * per-repo pull logic the workspace path uses for
     * each member, with no workspace preflight ({@code git}'s own rebase
     * guard rejects a dirty tree) and no {@link PostMutationSync}
     * (workspace-only).
     *
     * @param dir  the single repository's directory
     * @param name the repository's directory name, used as the report label
     * @return the pull report for the one repository
     */
    private WorkspaceReportSpec pullSingleRepo(File dir, String name) {
        printPullBanner();
        if (!new File(dir, ".git").exists()) {
            throw new MojoException("ws:pull: " + dir
                    + " is not a git repository.");
        }
        List<PullRow> rows = List.of(pullStashed(dir, name, true));
        return failOnFailedPulls(rows, pullReport(rows));
    }

    /**
     * Fail the goal when any repository's pull failed, once every
     * repository has been tried (IKE-Network/ike-issues#1467): the report
     * is written first, with a failure banner, and the failure names each
     * repository and why, so a script checking the exit code never takes a
     * failed pull as pulled. A repository with no upstream is advisory and
     * does not fail the goal.
     *
     * @param rows the per-repository pull outcomes
     * @param spec the pull report
     * @return {@code spec}, when no pull failed
     * @throws WorkspaceReportException when any pull failed
     */
    private WorkspaceReportSpec failOnFailedPulls(List<PullRow> rows,
                                                  WorkspaceReportSpec spec) {
        List<PullRow> failures = rows.stream()
                .filter(r -> r.outcome == Outcome.FAILED).toList();
        if (failures.isEmpty()) {
            return spec;
        }
        int attempted = (int) rows.stream()
                .filter(r -> r.outcome != Outcome.NOT_CLONED).count();
        String counted = failures.size() + " of " + attempted
                + (attempted == 1 ? " repository" : " repositories");
        StringBuilder message = new StringBuilder(WsGoal.PULL.qualified())
                .append(": ").append(counted).append(" failed to pull:");
        for (PullRow r : failures) {
            message.append("\n  ✗ ").append(r.label)
                    .append(PushMojo.onBranch(r.branch)).append(": ")
                    .append(firstLine(r.failureMessage));
        }
        message.append("\nEach was left where it was. To pull one by hand:");
        for (PullRow r : failures) {
            message.append("\n  ").append(r.retryCommand);
        }
        String banner = "> ⚠️ **Pull failed** — " + counted
                + " failed to pull. The goal failed; see **Failures** "
                + "below.\n\n";
        throw new WorkspaceReportException(message.toString(),
                new WorkspaceReportSpec(spec.goal(), banner + spec.content()));
    }

    /**
     * Pull {@code dir}. The repository is first assessed without touching
     * it — fetch its upstream, count the commits on each side — and a
     * repository with nothing to take in (its upstream already an ancestor
     * of {@code HEAD}) is reported up to date and left exactly as it was:
     * no stash, no rebase. Only a repository that is behind is
     * integrated, auto-stashing any uncommitted work first and restoring
     * it after (#780) — so a routine pull never refuses on the in-flight
     * edits that are the normal state of a Syncthing-bridged workspace.
     * Restore runs in a {@code finally}; a restore failure is reported
     * (the WIP survives on {@code refs/ws-stash}) rather than masking the
     * pull result, and the WIP is never re-applied onto a repository that
     * is still mid-rebase.
     *
     * @param dir   the repository directory
     * @param label the report label
     * @param atCwd whether {@code dir} is the invocation directory
     * @return the pull report row for {@code dir}
     * @throws MojoException if the tree is dirty but cannot be stashed (e.g.
     *                       {@code git user.email} is unset)
     */
    private PullRow pullStashed(File dir, String label, boolean atCwd)
            throws MojoException {
        Assessment assessment = assess(dir, label, atCwd);
        if (assessment.settled() != null) {
            return assessment.settled();
        }
        boolean stashed = AutoStashGuard.stashIfDirty(dir, getLog());
        try {
            return integrate(dir, label, atCwd, assessment);
        } finally {
            Optional<String> stuck = VcsOperations.operationInProgress(dir);
            if (stashed && stuck.isPresent()) {
                getLog().warn("  " + label + " is still mid-" + stuck.get()
                        + " — stashed WIP not restored; recover it from "
                        + "refs/ws-stash once the " + stuck.get()
                        + " is finished or aborted.");
            } else {
                try {
                    AutoStashGuard.restoreIfStashed(dir, getLog(), stashed);
                } catch (MojoException e) {
                    getLog().warn("  could not restore stashed WIP in " + label
                            + " — recover it from refs/ws-stash. "
                            + e.getMessage());
                }
            }
        }
    }

    /** Print the goal banner, shared by the workspace and bare paths. */
    private void printPullBanner() {
        getLog().info("");
        getLog().info(header("Pull"));
        getLog().info("══════════════════════════════════════════════════════════════");
        getLog().info("");
    }

    /**
     * Tally the per-repo outcomes, log the one-line summary, and build the
     * {@link WorkspaceReportSpec}. Shared by the workspace and single-repo
     * paths so both render an identical report shape.
     *
     * @param rows the per-repository pull outcomes
     * @return the pull report
     */
    private WorkspaceReportSpec pullReport(List<PullRow> rows) {
        int pulled = (int) rows.stream().filter(r -> r.outcome == Outcome.PULLED).count();
        int upToDate = (int) rows.stream().filter(r -> r.outcome == Outcome.UP_TO_DATE).count();
        int noUpstream = (int) rows.stream().filter(r -> r.outcome == Outcome.NO_UPSTREAM).count();
        int notCloned = (int) rows.stream().filter(r -> r.outcome == Outcome.NOT_CLONED).count();
        int failed = (int) rows.stream().filter(r -> r.outcome == Outcome.FAILED).count();

        getLog().info("");
        StringBuilder summary = new StringBuilder();
        summary.append(pulled).append(" pulled");
        if (upToDate > 0) summary.append(", ").append(upToDate).append(" up-to-date");
        if (noUpstream > 0) summary.append(", ").append(noUpstream).append(" without upstream");
        if (notCloned > 0) summary.append(", ").append(notCloned).append(" not cloned");
        if (failed > 0) summary.append(", ").append(failed).append(" failed");
        getLog().info("  Done: " + summary);
        getLog().info("");

        return new WorkspaceReportSpec(WsGoal.PULL,
                buildPullReport(rows, summary.toString()));
    }

    /**
     * How a repository that is behind its upstream takes the upstream's
     * commits in. Chosen from the commits on the local side only, so a
     * repository is never rebased when a fast-forward does, and local
     * merges are never flattened.
     */
    enum Strategy {
        /** No local commits: fast-forward to the upstream. */
        FAST_FORWARD("fast-forward", "git pull --ff-only"),
        /** Linear local commits: rebase them onto the upstream. */
        REBASE("rebase", "git pull --rebase"),
        /**
         * Local commits include merges — a working-set root's sibling
         * landings ({@code Merge feature/<x> into main}): rebase keeping
         * them as merges. Flattened, the landings' {@code feature: set
         * version …} commits replay in a line and stop on a
         * {@code pom.xml} version conflict.
         */
        REBASE_MERGES("rebase, merges kept", "git pull --rebase=merges");

        /** Report wording, e.g. {@code "fast-forward"}. */
        final String label;
        /** The same pull by hand, offered as the retry command. */
        final String command;

        Strategy(String label, String command) {
            this.label = label;
            this.command = command;
        }
    }

    /**
     * What a pull must do in one repository, decided before anything in
     * it is touched: either a {@code settled} row (up to date, no
     * upstream, or a failure to assess) or the {@code strategy} to
     * integrate with.
     *
     * @param settled  the final row when nothing is to be integrated,
     *                 else {@code null}
     * @param branch   the current branch
     * @param preHead  {@code HEAD} before the pull
     * @param ahead    local commits not on the upstream
     * @param behind   upstream commits not local
     * @param strategy how to integrate, when {@code settled} is null
     */
    record Assessment(PullRow settled, String branch, String preHead,
                      int ahead, int behind, Strategy strategy) {

        static Assessment settled(PullRow row) {
            return new Assessment(row, row.branch(), null, 0, 0, null);
        }
    }

    /**
     * Assess {@code dir} for a pull without changing its branch, index or
     * working tree (#541's audit detail, plus the up-to-date test that
     * keeps a pull from rebasing a repository it has nothing to bring
     * into): fetch the upstream, then count the commits on each side.
     *
     * <ul>
     *   <li>Mid-rebase, mid-merge, mid-cherry-pick — refused, never
     *       pulled on top of and never aborted here: the operation is
     *       not this goal's.</li>
     *   <li>No upstream — reported with a set-upstream command.</li>
     *   <li>Nothing behind (the upstream is an ancestor of
     *       {@code HEAD}) — up to date, however many local commits or
     *       merges are ahead.</li>
     *   <li>Behind — {@link Strategy#FAST_FORWARD} with nothing ahead,
     *       {@link Strategy#REBASE_MERGES} when the commits ahead include
     *       a merge, else {@link Strategy#REBASE}.</li>
     * </ul>
     *
     * @param dir   the repository directory
     * @param label the report label ("workspace root", a subproject name,
     *              or a single repository's directory name)
     * @param atCwd {@code true} when {@code dir} is the invocation directory
     *              (the workspace root, or the lone repo of a working set of
     *              one) — recovery commands are then emitted plain; {@code
     *              false} for a subproject, which gets a {@code cd} prefix
     * @return the assessment
     */
    private Assessment assess(File dir, String label, boolean atCwd) {
        String branch;
        try {
            branch = VcsOperations.currentBranch(dir);
        } catch (MojoException e) {
            getLog().warn(Ansi.red("  ✗ ") + label + " — "
                    + e.getMessage());
            return Assessment.settled(PullRow.failure(label, "?",
                    e.getMessage(), buildRetryCommand(label, atCwd, null)));
        }

        Optional<String> inProgress = VcsOperations.operationInProgress(dir);
        if (inProgress.isPresent()) {
            String op = inProgress.get();
            String msg = label + " is mid-" + op + " — not pulled; finish it ("
                    + "git " + op + " --continue) or abort it (git " + op
                    + " --abort) first";
            getLog().warn(Ansi.red("  ✗ ") + msg);
            return Assessment.settled(PullRow.failure(label, branch, msg,
                    buildRetryCommand(label, atCwd, null)));
        }

        // Detect "no upstream" up front: the pre-check is reliable and
        // surfaces the right recovery command
        // (drafts-actionable-remediation).
        if (VcsOperations.aheadBehindUpstream(dir).isEmpty()) {
            getLog().warn(Ansi.yellow("  ⚠ ") + label
                    + " — no upstream configured");
            return Assessment.settled(PullRow.noUpstream(label, branch,
                    buildSetUpstreamCommand(label, branch, atCwd)));
        }

        String preHead;
        try {
            preHead = VcsOperations.headSha(dir);
            VcsOperations.fetchUpstream(dir, getLog());
        } catch (MojoException e) {
            String msg = firstLine(e.getMessage());
            getLog().warn(Ansi.red("  ✗ ") + label + " — " + msg);
            return Assessment.settled(PullRow.failure(label, branch, msg,
                    buildRetryCommand(label, atCwd, null)));
        }

        Optional<int[]> counts = VcsOperations.aheadBehindUpstream(dir);
        if (counts.isEmpty()) {
            String msg = "could not compare " + branch
                    + " with its upstream after the fetch";
            getLog().warn(Ansi.red("  ✗ ") + label + " — " + msg);
            return Assessment.settled(PullRow.failure(label, branch, msg,
                    buildRetryCommand(label, atCwd, null)));
        }
        int ahead = counts.get()[0];
        int behind = counts.get()[1];

        if (behind == 0) {
            getLog().info(Ansi.green("  = ") + label
                    + " — already up-to-date (" + shorten(preHead)
                    + (ahead > 0 ? ", " + ahead + " local commit"
                            + (ahead == 1 ? "" : "s") + " ahead" : "")
                    + ")");
            return Assessment.settled(
                    PullRow.upToDate(label, branch, preHead, ahead));
        }

        Strategy strategy;
        if (ahead == 0) {
            strategy = Strategy.FAST_FORWARD;
        } else {
            try {
                strategy = VcsOperations.mergeCommitCount(dir, "@{u}..HEAD") > 0
                        ? Strategy.REBASE_MERGES : Strategy.REBASE;
            } catch (MojoException e) {
                // Unknown: keep merges — on a linear history the result
                // is the same as a plain rebase.
                strategy = Strategy.REBASE_MERGES;
            }
        }
        return new Assessment(null, branch, preHead, ahead, behind, strategy);
    }

    /**
     * Take the upstream's commits into {@code dir} by the assessed
     * strategy, and capture enough state to render an audit-quality row
     * in the markdown report (#541): pre/post {@code HEAD}, and the
     * upstream commits taken in. A pull that stops is never left
     * mid-rebase: it is aborted, which returns the branch, index and
     * working tree to where they were, and the row names the repository
     * and the conflicting files.
     *
     * @param dir        the repository directory
     * @param label      the report label
     * @param atCwd      whether {@code dir} is the invocation directory
     * @param assessment the assessment from {@link #assess}, with a
     *                   strategy
     * @return the populated row
     */
    private PullRow integrate(File dir, String label, boolean atCwd,
                              Assessment assessment) {
        Strategy strategy = assessment.strategy();
        String preHead = assessment.preHead();
        getLog().info(Ansi.cyan("  ↓ ") + label + " — "
                + assessment.behind() + " behind"
                + (assessment.ahead() > 0
                        ? ", " + assessment.ahead() + " ahead" : "")
                + " (" + strategy.label + ")");

        // The upstream commits being taken in, read before the pull while
        // preHead..@{u} still names exactly them (after a rebase,
        // preHead..HEAD would also list the replayed local commits).
        List<String> commits = safeCommitLog(dir, preHead, "@{u}");

        try {
            switch (strategy) {
                case FAST_FORWARD -> VcsOperations.mergeFfOnly(dir, getLog(), "@{u}");
                case REBASE -> VcsOperations.rebaseOntoUpstream(dir, getLog(), false);
                case REBASE_MERGES -> VcsOperations.rebaseOntoUpstream(dir, getLog(), true);
            }
        } catch (MojoException e) {
            return failedIntegration(dir, label, atCwd, assessment, e);
        }

        String postHead;
        try {
            postHead = VcsOperations.headSha(dir);
        } catch (MojoException e) {
            // The pull succeeded but we can't read HEAD — treat as
            // pulled with unknown delta rather than fabricating one.
            getLog().debug("Could not read HEAD after pull in " + label
                    + ": " + e.getMessage());
            return PullRow.pulledUnknown(label, assessment.branch(), strategy);
        }

        int commitCount = commits.size();
        List<String> subjects = capCommitSubjects(commits);

        getLog().info(Ansi.green("  ✓ ") + label + " — "
                + shorten(preHead) + ".." + shorten(postHead)
                + " (" + commitCount + " commit"
                + (commitCount == 1 ? "" : "s") + ", " + strategy.label + ")");
        return PullRow.pulled(label, assessment.branch(), preHead, postHead,
                commitCount, subjects, strategy);
    }

    /**
     * Report a pull that stopped, after aborting the rebase (or merge)
     * it left in progress so the repository is back where it was — never
     * left detached with conflict markers for the sync layer to carry to
     * other machines.
     *
     * @param dir        the repository directory
     * @param label      the report label
     * @param atCwd      whether {@code dir} is the invocation directory
     * @param assessment the assessment the pull ran from
     * @param failure    the failure the pull raised
     * @return the failure row
     */
    private PullRow failedIntegration(File dir, String label, boolean atCwd,
                                      Assessment assessment,
                                      MojoException failure) {
        Strategy strategy = assessment.strategy();
        List<String> conflicts = VcsOperations.conflictingFiles(dir);
        String why = conflicts.isEmpty()
                ? gitReason(failure.getMessage())
                : "conflict in " + String.join(", ", conflicts);

        String state;
        try {
            Optional<String> aborted = VcsOperations.abortInProgress(dir, getLog());
            String head = VcsOperations.headSha(dir);
            String branchNow = VcsOperations.currentBranch(dir);
            String where = shorten(head)
                    + (branchNow.isBlank() ? " (detached)" : " on " + branchNow);
            if (!head.equals(assessment.preHead())) {
                state = (aborted.isPresent() ? aborted.get() + " aborted, but " : "")
                        + label + " is at " + where + ", not where it was ("
                        + shorten(assessment.preHead()) + ") — check it";
            } else if (aborted.isPresent()) {
                state = aborted.get() + " aborted; " + label
                        + " is back where it was, at " + where;
            } else {
                state = label + " unchanged, at " + where;
            }
        } catch (MojoException abortFailure) {
            state = "could NOT abort — " + label + " is mid-rebase; run "
                    + "`git rebase --abort` there: "
                    + firstLine(abortFailure.getMessage());
        }

        String msg = "pull (" + strategy.label + ") stopped: " + why + "; "
                + state;
        getLog().warn(Ansi.red("  ✗ ") + label + " — " + msg);
        return PullRow.failure(label, assessment.branch(), msg,
                buildRetryCommand(label, atCwd, strategy));
    }

    /**
     * The line of git's output that says why a command stopped — the
     * first {@code CONFLICT}, {@code error:} or {@code fatal:} line, else
     * the first line.
     */
    private static String gitReason(String message) {
        String text = String.valueOf(message);
        for (String line : text.split("\n")) {
            String trimmed = line.strip();
            if (trimmed.startsWith("CONFLICT") || trimmed.startsWith("error:")
                    || trimmed.startsWith("fatal:")) {
                return trimmed;
            }
        }
        return firstLine(text);
    }

    private static String firstLine(String message) {
        String text = String.valueOf(message).strip();
        int nl = text.indexOf('\n');
        return nl < 0 ? text : text.substring(0, nl).strip();
    }

    /**
     * The pull by hand, for the report's retry block. Without a strategy
     * (the repository could not be assessed) it is
     * {@code git pull --rebase=merges}, which never flattens local merges
     * and on a linear history does what {@code --rebase} does.
     */
    private static String buildRetryCommand(String label, boolean atCwd,
                                            Strategy strategy) {
        String command = strategy == null
                ? Strategy.REBASE_MERGES.command : strategy.command;
        if (atCwd) {
            return command;
        }
        return "(cd " + label + " && " + command + ")";
    }

    private static String buildSetUpstreamCommand(String label, String branch,
                                                  boolean atCwd) {
        if (atCwd) {
            return "git push -u origin " + branch;
        }
        return "(cd " + label + " && git push -u origin " + branch + ")";
    }

    private List<String> safeCommitLog(File dir, String base, String head) {
        try {
            return VcsOperations.commitLog(dir, base, head);
        } catch (MojoException e) {
            getLog().debug("Could not compute commit log " + base
                    + ".." + head + ": " + e.getMessage());
            return List.of();
        }
    }

    private static String shorten(String sha) {
        if (sha == null || sha.length() <= 7) return sha;
        return sha.substring(0, 7);
    }

    private static List<String> capCommitSubjects(List<String> commits) {
        if (commits.isEmpty()) return List.of();
        int max = Math.min(5, commits.size());
        List<String> capped = new ArrayList<>(max);
        for (int i = 0; i < max; i++) {
            String line = commits.get(i);
            int sp = line.indexOf(' ');
            capped.add(sp >= 0 ? line.substring(sp + 1) : line);
        }
        return capped;
    }

    /**
     * Render the pull markdown report — Subprojects table with the
     * per-subproject SHA delta and a Merged commits section listing
     * subjects (#541). Failures and no-upstream cases both get a
     * copy-pasteable recovery command (drafts-actionable-remediation).
     */
    private String buildPullReport(List<PullRow> rows, String summary) {
        GoalReportBuilder report = new GoalReportBuilder();
        report.paragraph("**Result:** " + summary + ".");

        List<String[]> tableRows = new ArrayList<>();
        for (PullRow r : rows) {
            String shaDelta;
            String commits;
            switch (r.outcome) {
                case PULLED -> {
                    shaDelta = "`" + shorten(r.preHead) + "`..`"
                            + shorten(r.postHead) + "`";
                    commits = String.valueOf(r.commitCount);
                }
                case UP_TO_DATE -> {
                    shaDelta = "`" + shorten(r.preHead) + "`";
                    commits = "0";
                }
                default -> {
                    shaDelta = "—";
                    commits = "—";
                }
            }
            String status = switch (r.outcome) {
                case PULLED -> "✓ pulled (" + (r.strategy == null
                        ? "?" : r.strategy.label) + ")";
                case UP_TO_DATE -> "= up-to-date" + (r.ahead > 0
                        ? " (" + r.ahead + " ahead)" : "");
                case NO_UPSTREAM -> "⚠ no upstream";
                case NOT_CLONED -> "not cloned";
                case FAILED -> "✗ failed";
            };
            tableRows.add(new String[]{r.label, r.branch, shaDelta, commits, status});
        }
        report.section("Subprojects")
                .table(List.of("Subproject", "Branch", "SHA delta",
                        "Commits", "Status"), tableRows);

        // Detail: per-subproject subject lines for the actually-pulled ones.
        List<PullRow> withSubjects = rows.stream()
                .filter(r -> r.outcome == Outcome.PULLED
                        && !r.subjects.isEmpty()).toList();
        if (!withSubjects.isEmpty()) {
            report.section("Merged commits");
            for (PullRow r : withSubjects) {
                report.bullet("**" + r.label + "** — `"
                        + shorten(r.preHead) + "`..`"
                        + shorten(r.postHead) + "`");
                for (String s : r.subjects) {
                    report.bullet("    • " + s);
                }
                if (r.commitCount > r.subjects.size()) {
                    report.bullet("    • +" + (r.commitCount - r.subjects.size())
                            + " more");
                }
            }
        }

        // Subprojects whose branch has no upstream — copy-paste recovery.
        List<PullRow> noUpstream = rows.stream()
                .filter(r -> r.outcome == Outcome.NO_UPSTREAM).toList();
        if (!noUpstream.isEmpty()) {
            report.section("No upstream configured");
            report.paragraph("These subprojects' current branch has no "
                    + "tracking branch on `origin`. To set one and "
                    + "establish a baseline:");
            StringBuilder fix = new StringBuilder();
            for (PullRow r : noUpstream) {
                fix.append(r.retryCommand).append("\n");
            }
            report.codeBlock("bash", fix.toString().stripTrailing());
        }

        List<PullRow> failures = rows.stream()
                .filter(r -> r.outcome == Outcome.FAILED).toList();
        if (!failures.isEmpty()) {
            report.section("Failures");
            for (PullRow r : failures) {
                report.bullet("**" + r.label + "** — `" + r.failureMessage + "`");
            }
            StringBuilder retry = new StringBuilder();
            for (PullRow r : failures) {
                retry.append(r.retryCommand).append("\n");
            }
            report.paragraph("Each failed repository was left where it "
                    + "was: a pull that stopped was aborted, never left "
                    + "mid-rebase. To take the upstream's commits by hand, "
                    + "resolving any conflicts:");
            report.codeBlock("bash", retry.toString().stripTrailing());
        }

        return report.build();
    }

    /** Outcome state for a single subproject's pull attempt. */
    enum Outcome {PULLED, UP_TO_DATE, NO_UPSTREAM, NOT_CLONED, FAILED}

    /**
     * One row of per-subproject pull detail. Capture-once,
     * render-many: the CLI log emits a one-line summary as work
     * progresses; the markdown report consumes the full record at
     * the end of the goal.
     */
    record PullRow(
            String label,
            String branch,
            Outcome outcome,
            String preHead,
            String postHead,
            int commitCount,
            List<String> subjects,
            String failureMessage,
            String retryCommand,
            Strategy strategy,
            int ahead) {

        static PullRow pulled(String label, String branch, String preHead,
                              String postHead, int commits,
                              List<String> subjects, Strategy strategy) {
            return new PullRow(label, branch, Outcome.PULLED, preHead, postHead,
                    commits, subjects, null, null, strategy, 0);
        }

        static PullRow pulledUnknown(String label, String branch,
                                     Strategy strategy) {
            return new PullRow(label, branch, Outcome.PULLED, null, null,
                    0, List.of(), null, null, strategy, 0);
        }

        // An up-to-date repository may carry local commits not yet
        // pushed; ahead counts them, and nothing in it was touched.
        static PullRow upToDate(String label, String branch, String headSha,
                                int ahead) {
            return new PullRow(label, branch, Outcome.UP_TO_DATE,
                    headSha, headSha, 0, List.of(), null, null, null, ahead);
        }

        // A NO_UPSTREAM row never also FAILS, so it reuses the
        // retryCommand slot to carry its set-upstream recovery command.
        static PullRow noUpstream(String label, String branch,
                                  String recoveryCommand) {
            return new PullRow(label, branch, Outcome.NO_UPSTREAM,
                    null, null, 0, List.of(), null, recoveryCommand, null, 0);
        }

        static PullRow notCloned(String name) {
            return new PullRow(name, "—", Outcome.NOT_CLONED,
                    null, null, 0, List.of(), null, null, null, 0);
        }

        static PullRow failure(String label, String branch, String message,
                                String retry) {
            return new PullRow(label, branch, Outcome.FAILED,
                    null, null, 0, List.of(), message, retry, null, 0);
        }
    }
}
