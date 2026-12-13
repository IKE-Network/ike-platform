package network.ike.plugin.ws;

import network.ike.plugin.ChildMaven;
import network.ike.plugin.ReleaseSupport;

import network.ike.workspace.Cohort;
import network.ike.workspace.CohortResolver;
import network.ike.workspace.FeatureName;
import network.ike.workspace.Manifest;
import network.ike.workspace.ManifestException;
import network.ike.workspace.ManifestReader;
import network.ike.workspace.MavenVersion;
import network.ike.workspace.SubprojectName;
import network.ike.workspace.WorkingSet;
import network.ike.workspace.WorkingSetResolver;
import network.ike.workspace.WorkspaceGraph;
import network.ike.plugin.support.ConsoleIkePrompter;
import network.ike.plugin.support.IkePrompter;
import network.ike.plugin.ws.preflight.PreflightCondition;
import network.ike.plugin.ws.preflight.PreflightContext;
import org.apache.maven.api.Session;
import org.apache.maven.api.di.Inject;
import org.apache.maven.api.plugin.Log;
import org.apache.maven.api.plugin.Mojo;
import org.apache.maven.api.plugin.MojoException;
import org.apache.maven.api.plugin.annotations.Parameter;

import java.io.File;
import java.nio.file.Path;
import java.util.List;

/**
 * Base class for workspace goals that read {@code workspace.yaml}.
 *
 * <p>Resolves the manifest by searching upward from the invocation
 * directory for a file named {@code workspace.yaml}. All workspace
 * goals inherit this resolution logic.
 */
abstract class AbstractWorkspaceMojo implements Mojo {

    /**
     * Maven logger, injected by the Maven 4 DI container.
     */
    @Inject
    private Log log;

    /**
     * Maven session, injected by the DI container — consulted for
     * {@code interactiveMode} when building the {@link IkePrompter}.
     */
    @Inject
    private Session session;

    /**
     * Interactive-prompt abstraction (IKE-Network/ike-issues#385).
     * Lazily built by {@link #getPrompter()} from the session's
     * interactive flag; package-private setter injects a
     * {@link network.ike.plugin.support.ScriptedIkePrompter} in tests.
     */
    private IkePrompter prompter;

    /**
     * The caller's settings for a Maven this goal starts, read once from
     * the session by {@link #childMaven()}.
     */
    private ChildMaven childMaven;

    /**
     * Runs this goal's commands on the IKE site host (removing a finished
     * feature's snapshot sites). Not a parameter: goals run them as
     * subprocesses; the plugin's tests set a runner that records each
     * command and runs nothing, so the test suite never reaches the site
     * host (IKE-Network/ike-issues#982).
     */
    private SiteHost.Runner siteHost = SiteHost.SUBPROCESS;

    /**
     * Path to workspace.yaml. If not set, searches upward from the
     * current directory. Package-private for test access.
     */
    @Parameter(property = "workspace.manifest")
    File manifest;

    /**
     * Escape hatch for the {@link TreePreflight#REQUIRE_UNMODIFIED} preflight
     * (#780): when {@code true}, a goal that would otherwise refuse to run on a
     * working tree with uncommitted changes proceeds anyway. For the documented
     * roll-forward (interrupted release) and fold-into-feature cases.
     *
     * <p>Inert until the per-goal preflight wiring lands (the #780 migration
     * slice); declared here so every goal inherits the same flag.
     */
    @Parameter(property = "allow-uncommitted", defaultValue = "false")
    boolean allowUncommitted;

    /**
     * Cascade hand-off flag (#780): when a {@code COORDINATING} goal is invoked
     * as a sub-step of another goal that owns the commit, the caller sets
     * {@code -Ddefer-commit} so the goal writes its paths but performs NEITHER
     * its {@link TreePreflight#REQUIRE_UNMODIFIED} preflight NOR its
     * {@link AuthoredCommit#IN_ISOLATION} commit — collapsing
     * {@link GoalBehavior#COORDINATING} to the
     * {@link AuthoredCommit#DEFER_TO_CALLER} contract for that one invocation.
     * The caller then owns committing the deferred output. Independent of
     * {@code -Dallow-uncommitted} (which relaxes only the preflight); inert for
     * goals with no preflight/commit wiring.
     */
    @Parameter(property = "defer-commit", defaultValue = "false")
    boolean deferCommit;

    /**
     * Access the Maven logger.
     *
     * @return the logger instance
     */
    protected Log getLog() {
        return log;
    }

    /**
     * Whether the {@code -Dallow-uncommitted} escape hatch is set — bypasses a
     * {@link TreePreflight#REQUIRE_UNMODIFIED} preflight (#780).
     *
     * @return {@code true} to proceed despite an uncommitted working tree
     */
    protected boolean allowUncommitted() {
        return allowUncommitted;
    }

    /**
     * Whether the {@code -Ddefer-commit} cascade hand-off is set — the goal
     * skips its own {@link TreePreflight#REQUIRE_UNMODIFIED} preflight and
     * {@link AuthoredCommit#IN_ISOLATION} commit so the invoking goal owns the
     * commit ({@link AuthoredCommit#DEFER_TO_CALLER}, #780).
     *
     * @return {@code true} to defer the preflight + commit to the caller
     */
    protected boolean deferCommit() {
        return deferCommit;
    }

    /**
     * Access the Maven session injected by Maven 4's plugin DI.
     *
     * @return the injected session (may be {@code null} in unit tests)
     */
    protected Session getSession() {
        return session;
    }

    /**
     * The caller's settings, for every Maven this goal starts
     * (IKE-Network/ike-issues#1469). A child Maven is started with its
     * goals only, so on its own it reads the settings of whichever user
     * runs it, not the {@code -s} or {@code -Dmaven.repo.local} given
     * here. Build each child's command with {@link ChildMaven#command}:
     * it puts the user settings file, the installation and project
     * settings and the local repository this Maven was given, each only
     * when given, between the executable and the goals.
     *
     * @return the caller's settings; {@link ChildMaven#NONE} when no
     *         session was injected (a mojo built in a unit test)
     */
    protected ChildMaven childMaven() {
        if (childMaven == null) {
            childMaven = ChildMaven.of(session, getLog());
        }
        return childMaven;
    }

    /**
     * Replace the logger. Used when a mojo is constructed directly
     * (not via Maven's DI container) and so never had a logger
     * injected — {@link WsSyncMojo} drives {@link PullWorkspaceMojo}
     * and {@link PushMojo} instances it created itself.
     *
     * @param log the replacement logger
     */
    protected void setLog(Log log) {
        this.log = log;
    }

    /**
     * Inject an {@link IkePrompter} (typically a
     * {@link network.ike.plugin.support.ScriptedIkePrompter}) for
     * tests. Production code lets {@link #getPrompter()} build one.
     *
     * @param prompter the prompter implementation to use
     */
    void setPrompter(IkePrompter prompter) {
        this.prompter = prompter;
    }

    /**
     * Replace the runner for site host commands — for tests, which must
     * never reach the site host (IKE-Network/ike-issues#982).
     *
     * @param siteHost the runner to use
     */
    void setSiteHost(SiteHost.Runner siteHost) {
        this.siteHost = siteHost;
    }

    /**
     * The runner for this goal's site host commands.
     *
     * @return {@link SiteHost#SUBPROCESS}, or the runner a test set
     */
    protected SiteHost.Runner getSiteHost() {
        return siteHost;
    }

    /**
     * The {@link IkePrompter} for this goal — built lazily from the
     * session's interactive flag, or the test-injected instance.
     * Callers that pass it to a static helper (e.g.
     * {@link FeatureFinishSupport#promptStaleBranchCleanup}) use this.
     *
     * @return the prompter (never {@code null})
     */
    protected IkePrompter getPrompter() {
        if (prompter == null) {
            // No session (unit tests) or batch mode -> not interactive,
            // so the prompter declines rather than blocking on stdin.
            boolean interactive = session != null
                    && session.getSettings().isInteractiveMode();
            prompter = new ConsoleIkePrompter(getLog(), interactive);
        }
        return prompter;
    }

    /**
     * Load the manifest and build the workspace graph.
     *
     * @return the workspace dependency graph
     * @throws MojoException if the manifest cannot be read
     */
    protected WorkspaceGraph loadGraph() {
        Path manifestPath = resolveManifest();
        getLog().debug("Reading manifest: " + manifestPath);
        try {
            Manifest m = ManifestReader.read(manifestPath);
            return new WorkspaceGraph(m);
        } catch (ManifestException e) {
            throw new MojoException(
                    "Failed to read workspace manifest: " + e.getMessage(), e);
        }
    }

    /**
     * Resolve the manifest path — explicit parameter, or search upward.
     *
     * @return path to the workspace manifest file
     * @throws MojoException if the manifest cannot be found
     */
    protected Path resolveManifest() {
        if (manifest != null && manifest.exists()) {
            return manifest.toPath();
        }

        // Search upward from current directory
        Path dir = Path.of(System.getProperty("user.dir"));
        while (dir != null) {
            Path candidate = Manifests.findUpward(dir);
            if (candidate != null) {
                return candidate;
            }
            dir = dir.getParent();
        }

        throw new MojoException(
                "Cannot find workspace.yaml. Specify -Dworkspace.manifest=<path> "
                        + "or run from within a workspace directory.");
    }

    /**
     * Resolve the working-set root directory: the parent of the manifest in
     * a declared working set, or the repository itself in a bare repo, a
     * working set of one (IKE-Network/ike-issues#611). The {@code -publish}
     * goals confirm the lease and short-hold a sibling's parent through this
     * root, so a bare repo must resolve one rather than fail on the manifest
     * it never had.
     *
     * @return the working-set root directory
     */
    protected File workspaceRoot() {
        if (isWorkspaceMode()) {
            return resolveManifest().getParent().toFile();
        }
        return resolveWorkingSet().root().toFile();
    }

    /**
     * Confirms this machine holds the working set's lease before a goal
     * rewrites branches, versions or history.
     *
     * <p>Called by the {@code -publish} goals only. The {@code -draft} goals
     * are dry runs — they print what they would do and touch nothing — so
     * making one wait out a propagation window, or fail on a lease, would be
     * a cost with no writer to protect.
     *
     * <p>Confirmation is the read-back, not merely the claim: two machines
     * taking the same free lease inside the sync layer's propagation
     * window both succeed, and the loser is never told. It costs about 25
     * seconds, which is nothing against a release and is the difference
     * between one writer and two. IKE-Network/ike-issues#1005.
     *
     * <p>Silent and harmless where the lease protocol does not exist — no
     * {@code lease.sh}, no machine identity, or a project outside
     * {@code ~/ike-dev}. See {@link WorkingSetLease}.
     *
     * @throws MojoException if another machine holds the working set
     */
    protected void confirmWorkingSetLease() {
        WorkingSetLease.Decision decision =
                WorkingSetLease.confirm(workspaceRoot().toPath());
        switch (decision.verdict()) {
            case NOT_APPLICABLE -> { }
            case HELD -> getLog().info(
                    "  Working-set lease: confirmed for " + decision.detail());
            case FENCED -> throw new MojoException(
                    "This machine does not hold the working set's lease, so "
                            + "writing here would collide with the machine that "
                            + "does.\n" + decision.detail());
        }
    }

    /**
     * Run {@code git status --porcelain} on a subproject directory and
     * return the output (empty string = clean).
     *
     * @param subprojectDir the subproject directory to check
     * @return git status output, empty if clean
     */
    protected String gitStatus(File subprojectDir) {
        try {
            return ReleaseSupport.execCapture(subprojectDir,
                    "git", "status", "--porcelain");
        } catch (Exception e) {
            return "ERROR: " + e.getMessage();
        }
    }

    /**
     * Get the current branch of a subproject directory.
     *
     * @param subprojectDir the subproject directory to check
     * @return the current branch name
     */
    protected String gitBranch(File subprojectDir) {
        try {
            return ReleaseSupport.execCapture(subprojectDir,
                    "git", "rev-parse", "--abbrev-ref", "HEAD");
        } catch (Exception e) {
            return "unknown";
        }
    }

    /**
     * Get the short SHA of HEAD for a subproject directory.
     *
     * @param subprojectDir the subproject directory to check
     * @return the short SHA of HEAD
     */
    protected String gitShortSha(File subprojectDir) {
        try {
            return ReleaseSupport.execCapture(subprojectDir,
                    "git", "rev-parse", "--short", "HEAD");
        } catch (Exception e) {
            return "???????";
        }
    }

    /**
     * Check whether a workspace.yaml exists in the directory hierarchy.
     * Does not throw — returns false if no manifest is found.
     *
     * @return true if running inside a workspace, false for a bare repo
     */
    protected boolean isWorkspaceMode() {
        try {
            resolveManifest();
            return true;
        } catch (MojoException e) {
            return false;
        }
    }

    /**
     * Resolve the {@link WorkingSet} this goal acts on, honoring the
     * {@code -Dworkspace.manifest} override and the
     * workspace-vs-single-repo decision in one place
     * (IKE-Network/ike-issues#611). When a {@code workspace.yaml} is
     * configured or found by searching upward, the working set is that
     * workspace's subprojects plus the root; otherwise it is the current
     * repository — a working set of one. This is the single home for the
     * {@code isWorkspaceMode()} + bare-mode branch the working-tree goals
     * otherwise each carry, delegating to the shared
     * {@link WorkingSetResolver}.
     *
     * @return the resolved working set (never {@code null})
     */
    protected WorkingSet resolveWorkingSet() {
        File configured = this.manifest;
        Path startDir = (configured != null && configured.exists())
                ? configured.getAbsoluteFile().toPath().getParent()
                : Path.of(System.getProperty("user.dir"));
        return WorkingSetResolver.resolve(startDir);
    }

    /**
     * Resolve the {@link Cohort} an artifact / release-style goal acts on,
     * honoring {@code -Dworkspace.manifest} (IKE-Network/ike-issues#612).
     * When a {@code workspace.yaml} is configured or found by searching
     * upward, the cohort is its subprojects in topological order (the
     * aggregator root excluded); otherwise it is the current repository — a
     * cohort of one. The dependency-ordered counterpart to
     * {@link #resolveWorkingSet()}, delegating to the shared
     * {@link CohortResolver}.
     *
     * @return the resolved cohort (never {@code null})
     */
    protected Cohort resolveCohort() {
        File configured = this.manifest;
        Path startDir = (configured != null && configured.exists())
                ? configured.getAbsoluteFile().toPath().getParent()
                : Path.of(System.getProperty("user.dir"));
        return CohortResolver.resolve(startDir);
    }

    /**
     * Prompt the user interactively for a required parameter when it
     * was not supplied on the command line.
     *
     * <p>Delegates to the {@link IkePrompter} (IKE-Network/ike-issues#385):
     * an inline prompt on a real terminal, an own-line prompt in a
     * piped IDE runner. In batch mode it throws a clear error
     * directing the user to pass the property explicitly.
     *
     * @param currentValue the value from the {@code @Parameter} field (may be null)
     * @param propertyName the {@code -D} property name (for the error message)
     * @param promptLabel  human-readable label shown in the prompt;
     *                     callers pass it without trailing punctuation
     *                     (a {@code ": "} separator is appended here)
     * @return the resolved value — either the original or user-supplied
     * @throws MojoException if no value can be obtained
     */
    protected String requireParam(String currentValue, String propertyName,
                                  String promptLabel) {
        if (currentValue != null && !currentValue.isBlank()) {
            return currentValue.trim();
        }
        IkePrompter p = getPrompter();
        if (p.isInteractive()) {
            String input = p.prompt(promptLabel + ": ");
            if (input != null && !input.isBlank()) {
                return input.trim();
            }
        }
        throw new MojoException(
                propertyName + " is required. Specify -D" + propertyName
                        + "=<value> or run interactively.");
    }

    /**
     * Validate a feature-name string with {@link FeatureName#of} and
     * surface any rule violation as a clean {@link MojoException} (the
     * raw {@code IllegalArgumentException} would otherwise bubble up
     * as a Maven internal error). Use this anywhere a feature name
     * leaves the {@code -Dfeature=} command-line boundary
     * (ike-issues#205).
     *
     * @param feature the candidate feature name (must already be
     *                resolved — i.e. non-null after
     *                {@link #requireParam} or auto-detection)
     * @return the validated {@link FeatureName} value
     * @throws MojoException if {@code feature} fails the
     *                       {@code FeatureName} syntax rules
     */
    protected static FeatureName validateFeatureName(String feature) {
        try {
            return FeatureName.of(feature);
        } catch (IllegalArgumentException e) {
            throw new MojoException(e.getMessage());
        }
    }

    /**
     * Validate a subproject-name string with {@link SubprojectName#of}
     * and surface any rule violation as a {@link MojoException}
     * (ike-issues#295).
     *
     * @param subproject the candidate subproject name (already
     *                   resolved — non-null after
     *                   {@link #requireParam} or POM derivation)
     * @return the validated {@link SubprojectName} value
     * @throws MojoException if {@code subproject} fails the
     *                       {@code SubprojectName} syntax rules
     */
    protected static SubprojectName validateSubprojectName(String subproject) {
        try {
            return SubprojectName.of(subproject);
        } catch (IllegalArgumentException e) {
            throw new MojoException(e.getMessage());
        }
    }

    /**
     * Validate a Maven version string with {@link MavenVersion#of}
     * and surface any rule violation as a {@link MojoException}
     * (ike-issues#295). Per
     * {@code feedback_no_semver_assumption} the validator accepts
     * single-segment monotonic, semver-like, calendar-based, and
     * branch-qualified versions; it does not enforce semver.
     *
     * @param version the candidate version string
     * @return the validated {@link MavenVersion} value
     * @throws MojoException if {@code version} fails the
     *                       {@code MavenVersion} syntax rules
     */
    protected static MavenVersion validateMavenVersion(String version) {
        try {
            return MavenVersion.of(version);
        } catch (IllegalArgumentException e) {
            throw new MojoException(e.getMessage());
        }
    }

    /**
     * Prompt the user with a yes/no question, accepting "y"/"yes"/"n"/"no"
     * (case-insensitive). When invoked in a non-interactive context, the
     * default is used.
     *
     * @param label      the question to display (without trailing punctuation)
     * @param defaultYes whether {@code true} (yes) is the default
     * @return {@code true} for yes, {@code false} for no
     * @throws MojoException if no answer can be obtained
     */
    protected boolean confirm(String label, boolean defaultYes) {
        return getPrompter().confirm(label, defaultYes);
    }

    /**
     * Prompt the user to pick from a numbered list. Returns the chosen
     * option, or {@code null} when the list is empty.
     *
     * @param label   prompt header (printed via the Prompter as a message)
     * @param options ordered list of choices
     * @return the chosen option, or {@code null} if {@code options} is empty
     * @throws MojoException if no valid choice can be obtained
     */
    protected String selectFromList(String label, List<String> options) {
        if (options == null || options.isEmpty()) {
            return null;
        }
        String chosen = getPrompter().select(label, options);
        if (chosen == null) {
            throw new MojoException(
                    "Could not read a valid selection for: " + label);
        }
        return chosen;
    }

    /**
     * Read the workspace name from the root POM's artifactId.
     * Falls back to "Workspace" if the POM cannot be read.
     *
     * @return the workspace name derived from the root POM artifactId
     */
    protected String workspaceName() {
        try {
            File rootPom = new File(workspaceRoot(), "pom.xml");
            if (rootPom.exists()) {
                return ReleaseSupport.readPomArtifactId(rootPom);
            }
        } catch (Exception e) {
            // Fall through
        }
        return "Workspace";
    }

    /**
     * Format a goal header line using the workspace name.
     * Example: "komet-ws — Status"
     *
     * @param goalName the goal name to display in the header
     * @return the formatted header string
     */
    protected String header(String goalName) {
        return workspaceName() + " — " + goalName;
    }

    /**
     * Run the goal and write its report.
     *
     * <p>This method is {@code final}: every {@code ws:*} goal follows
     * the same template — do the work, then write exactly one report.
     * Subclasses supply the work and the report content by implementing
     * {@link #runGoal()}; they cannot override {@code execute()} to skip
     * the report. That is what makes report-writing structural — a goal
     * that compiles necessarily writes a report, so the #407 bug class
     * (a goal runs fine but silently writes none) becomes
     * compiler-impossible (IKE-Network/ike-issues#413).
     *
     * <p>The report lands in its per-goal file at the workspace root
     * ({@code ws꞉goal-name.md}); {@link WorkspaceReport} self-heals the
     * nearest {@code .gitignore} so reports never land in git. A
     * {@code -publish} run does not delete the matching {@code -draft}
     * report — both are timestamped history (ike-issues#413).
     *
     * @throws MojoException if the goal fails
     */
    @Override
    public final void execute() throws MojoException {
        surfaceBranchIncoherence();
        WorkspaceReportSpec report;
        try {
            report = runGoal();
        } catch (WorkspaceReportException e) {
            // #935: the goal failed but still produced findings worth
            // recording. Persist its report (stamped by WorkspaceReport with
            // this run's timestamp) before the failure propagates, so a stale
            // prior report can never masquerade as the current one.
            writeReport(e.report());
            throw e;
        }
        writeReport(report);
    }

    /**
     * Write one {@code ws:*} goal report to its per-goal file at the
     * workspace root, swallowing a missing-workspace-root resolution error
     * to a debug line (the goal's own failure, if any, has already been
     * surfaced).
     *
     * @param report the report to persist
     */
    /**
     * Write the goal's report at the working set's root: the workspace root
     * in a workspace, the repository itself in a working set of one
     * (IKE-Network/ike-issues#1283 — resolving through the manifest wrote
     * no report at all in a single repository).
     *
     * @param report the goal's report
     */
    private void writeReport(WorkspaceReportSpec report) {
        Path root;
        try {
            root = resolveWorkingSet().root();
        } catch (RuntimeException e) {
            getLog().debug("Could not resolve the working set for the report: "
                    + e.getMessage());
            return;
        }
        WorkspaceReport.write(root, report.goal().qualified(),
                report.content(), getLog());
    }

    /**
     * Warn — never fail — when any subproject's three branch axes disagree:
     * the {@code workspace.yaml} declaration, the on-disk checkout, and the
     * {@code .ike/vcs-state} record. Runs before every goal from this final
     * {@code execute()} template, because the ike-starter-set deviation ran
     * silent for a week of commit/push cycles while the VCS-bridge sync
     * actively enforced the state file OVER the manifest — three-way
     * disagreement must be loud on every goal, with the copy-pasteable fix
     * in hand (IKE-Network/ike-issues#904). Remediation goals themselves
     * must still run against an incoherent workspace, so this never blocks;
     * {@code ws:lint} and the release preflights decide severity.
     *
     * <p>Outside a workspace (or with an unreadable manifest) the advisory
     * stays quiet — the goal itself owns surfacing real resolution errors.
     */
    private void surfaceBranchIncoherence() {
        try {
            WorkspaceGraph graph = loadGraph();
            File root = workspaceRoot();
            PreflightCondition.BRANCH_COHERENCE
                    .check(PreflightContext.of(root, graph,
                            List.copyOf(graph.manifest().subprojects().keySet())))
                    .ifPresent(msg -> {
                        getLog().warn("");
                        getLog().warn("⚠ Branch coherence:");
                        for (String line : msg.split("\n")) {
                            getLog().warn(line);
                        }
                        getLog().warn("");
                    });
        } catch (RuntimeException e) {
            getLog().debug("Branch-coherence advisory skipped: "
                    + e.getMessage());
        }
    }

    /**
     * Run this goal's work and return the report it produced.
     *
     * <p>Implementations do the goal's actual work here and return a
     * {@link WorkspaceReportSpec} — the goal identity and the Markdown
     * body. The base class resolves the workspace root and writes the
     * file. A goal cannot be implemented without producing a report,
     * which is the structural fix for the missing-report bug class
     * (IKE-Network/ike-issues#413 / #407).
     *
     * <p>On failure, throw {@link MojoException} as usual — a failed
     * goal produces no report, and Maven surfaces the exception. When a
     * goal fails <em>after</em> gathering findings worth recording (a
     * partial multi-subproject walk, say), throw a
     * {@link WorkspaceReportException} instead: {@code execute()} persists
     * its carried report before propagating the failure, so a stale prior
     * report cannot masquerade as the current one (IKE-Network/ike-issues#935).
     *
     * @return the report this goal produced (never {@code null})
     * @throws MojoException if the goal fails
     */
    protected abstract WorkspaceReportSpec runGoal() throws MojoException;
}
