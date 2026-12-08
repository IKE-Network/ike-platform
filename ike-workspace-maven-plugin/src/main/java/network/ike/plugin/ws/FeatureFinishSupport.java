package network.ike.plugin.ws;

import network.ike.plugin.PomRewriter;

import network.ike.plugin.ReleaseSupport;

import network.ike.workspace.Subproject;
import network.ike.workspace.ManifestWriter;
import network.ike.workspace.VersionSupport;
import network.ike.workspace.WorkspaceGraph;
import network.ike.plugin.ws.vcs.VcsOperations;
import network.ike.plugin.ws.vcs.VcsState;
import org.apache.maven.api.model.Dependency;
import org.apache.maven.api.model.Parent;
import org.apache.maven.api.plugin.MojoException;
import org.apache.maven.api.plugin.Log;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Shared logic for feature-finish goals (squash, merge, rebase).
 *
 * <p>Each strategy goal delegates to this class for validation,
 * version stripping, workspace.yaml updates, branch deletion,
 * and state file writing. The actual merge operation is performed
 * by the strategy goal itself.
 */
class FeatureFinishSupport {

    private FeatureFinishSupport() {}

    /**
     * Detect the feature branch name from subproject branches.
     * If all subprojects on a feature branch agree on the name,
     * returns it. Also checks the workspace root branch.
     *
     * @param root       workspace root directory
     * @param components subproject names to scan
     * @param mojo       the calling mojo (for gitBranch access)
     * @param log        Maven logger
     * @return the detected feature name (without "feature/" prefix)
     * @throws MojoException if no feature branch is detected
     */
    static String detectFeature(File root, List<String> components,
                                 AbstractWorkspaceMojo mojo, Log log)
            throws MojoException {
        Set<String> features = new TreeSet<>();

        // Check workspace root branch
        if (new File(root, ".git").exists()) {
            String wsBranch = mojo.gitBranch(root);
            if (wsBranch.startsWith("feature/")) {
                features.add(wsBranch.substring("feature/".length()));
            }
        }

        // Check subproject branches
        for (String name : components) {
            File dir = new File(root, name);
            if (!new File(dir, ".git").exists()) continue;
            String branch = mojo.gitBranch(dir);
            if (branch.startsWith("feature/")) {
                features.add(branch.substring("feature/".length()));
            }
        }

        if (features.isEmpty()) {
            throw new MojoException(
                    "No components are on a feature branch. "
                    + "Specify -Dfeature=<name> or switch to a feature branch.");
        }

        if (features.size() == 1) {
            String detected = features.iterator().next();
            log.info("  Detected feature: " + detected);
            return detected;
        }

        // Multiple features — list them for the user
        throw new MojoException(
                "Multiple feature branches detected: " + features
                + ". Specify -Dfeature=<name> to disambiguate.");
    }

    /**
     * Sentinel returned by {@link #validateComponent} when a subproject's
     * local checkout is on the target branch but workspace.yaml still
     * names the feature branch. Indicates the subproject was processed
     * by a prior, partially-failed invocation (its squash/merge already
     * landed) and the only remaining work is to bring workspace.yaml in
     * line. Callers should auto-reconcile the yaml rather than skip.
     * IKE-Network/ike-issues#535.
     */
    static final String ALREADY_DONE = "ALREADY_DONE";

    /**
     * Validate that a subproject is eligible for feature-finish.
     *
     * <p>Checks three consistency requirements:
     * <ol>
     *   <li>The git working tree must be on the expected feature branch</li>
     *   <li>The workspace.yaml branch field must agree with git</li>
     *   <li>The working tree must have no uncommitted changes</li>
     * </ol>
     *
     * <p>A mismatch between git and workspace.yaml indicates that
     * branches were switched outside the {@code ws:} workflow, which
     * is not supported. The build fails with a diagnostic rather than
     * silently proceeding with inconsistent state.
     *
     * @param root         workspace root directory
     * @param name         subproject name
     * @param branchName   expected git branch (e.g., "feature/my-work")
     * @param targetBranch branch the feature merges into (e.g., "main");
     *                     used to recognize prior partially-completed runs
     * @param subproject   the workspace.yaml subproject record
     * @param mojo         the calling mojo (for git operations)
     * @return null if eligible, "MODIFIED" for uncommitted changes,
     *         {@link #ALREADY_DONE} for a prior partially-completed run,
     *         or a descriptive skip/error reason string
     */
    static String validateComponent(File root, String name, String branchName,
                                     String targetBranch,
                                     Subproject subproject,
                                     AbstractWorkspaceMojo mojo) {
        File dir = new File(root, name);
        File gitDir = new File(dir, ".git");

        if (!gitDir.exists()) {
            return "not cloned";
        }

        String currentBranch = mojo.gitBranch(dir);
        String yamlBranch = subproject.branch();
        if (!currentBranch.equals(branchName)) {
            // #535: distinguish the "already done from a prior partial
            // run" state (local on target, yaml still on the feature
            // branch) from a generic skip. A subsequent re-run treats
            // these as needing yaml reconciliation only.
            if (targetBranch != null
                    && currentBranch.equals(targetBranch)
                    && yamlBranch != null
                    && yamlBranch.equals(branchName)) {
                return ALREADY_DONE;
            }
            return "on " + currentBranch + ", not " + branchName;
        }

        // Verify workspace.yaml agrees with git — a mismatch means
        // branches were switched outside the ws: workflow.
        if (yamlBranch != null && !yamlBranch.equals(currentBranch)) {
            return "INCONSISTENT: git is on " + currentBranch
                    + " but workspace.yaml says " + yamlBranch
                    + " — resolve with ws:feature-start or update workspace.yaml";
        }

        String status = mojo.gitStatus(dir);
        if (!status.isEmpty()) {
            return "MODIFIED";  // Caller should throw
        }

        return null;
    }

    /**
     * The finish commit message for one member (IKE-Network/ike-issues#1158).
     *
     * <p>A message given with {@code -Dmessage} is the author's account of the
     * change, so it is used exactly as given, with nothing appended. Without
     * one, the message is {@code subject}, then this member's own
     * feature-branch commit subjects. Only this member's: a repository's
     * history records what landed in it, never what landed in its siblings.
     *
     * @param dir          the member's working tree
     * @param subject      the first line of a generated message
     * @param branchName   the feature branch, such as {@code feature/x}
     * @param targetBranch the branch the feature finishes into
     * @param userMessage  the {@code -Dmessage} value, or {@code null}
     * @param log          reports a history that cannot be read
     * @return the message to commit in this member; never blank
     */
    static String finishMessage(File dir, String subject, String branchName,
                                String targetBranch, String userMessage, Log log) {
        if (userMessage != null && !userMessage.isBlank()) {
            return userMessage.strip();
        }
        StringBuilder sb = new StringBuilder(subject);
        try {
            List<String> commits = VcsOperations.commitLog(dir, targetBranch, branchName);
            if (!commits.isEmpty()) {
                sb.append("\n\n").append(commits.size())
                  .append(commits.size() == 1 ? " commit" : " commits")
                  .append(" on ").append(branchName).append(":\n");
                for (String line : commits) {
                    String msg = line.contains(" ")
                            ? line.substring(line.indexOf(' ') + 1) : line;
                    sb.append("- ").append(msg).append("\n");
                }
            }
        } catch (MojoException e) {
            log.debug("Could not get log for " + dir.getName() + ": " + e.getMessage());
        }
        return sb.toString().stripTrailing();
    }

    /**
     * The finish commit message for each member, in member order: the
     * {@code -Dmessage} value for all of them when one is given, otherwise
     * each member's own generated message (IKE-Network/ike-issues#1158).
     * Read before any merge or version strip, so the histories are the
     * feature branch's own.
     *
     * @param root         the workspace root
     * @param components   the members being finished
     * @param branchName   the feature branch
     * @param targetBranch the branch the feature finishes into
     * @param userMessage  the {@code -Dmessage} value, or {@code null}
     * @param log          reports a history that cannot be read
     * @return member name to its message
     */
    static Map<String, String> finishMessages(File root, List<String> components,
                                              String branchName, String targetBranch,
                                              String userMessage, Log log) {
        Map<String, String> messages = new LinkedHashMap<>();
        for (String name : components) {
            messages.put(name, finishMessage(new File(root, name), branchName,
                    branchName, targetBranch, userMessage, log));
        }
        return messages;
    }

    /**
     * Writes the finish messages to the log: once when {@code -Dmessage} was
     * given (every member gets it as written), otherwise per member, so the
     * draft shows exactly what each repository will record.
     *
     * @param messages    member name to its message, from {@link #finishMessages}
     * @param userMessage the {@code -Dmessage} value, or {@code null}
     * @param log         the goal's log
     */
    static void logFinishMessages(Map<String, String> messages, String userMessage, Log log) {
        if (userMessage != null && !userMessage.isBlank()) {
            log.info("  Commit message (from -Dmessage, used as given in every member):");
            for (String line : userMessage.strip().split("\n")) {
                log.info("    " + line);
            }
        } else {
            log.info("  Commit messages (generated; each member lists only its own commits):");
            for (Map.Entry<String, String> entry : messages.entrySet()) {
                log.info("    ── " + entry.getKey());
                for (String line : entry.getValue().split("\n")) {
                    log.info("    " + line);
                }
            }
        }
        log.info("");
    }

    /**
     * The finish messages as one text block for the goal report.
     *
     * @param messages    member name to its message
     * @param userMessage the {@code -Dmessage} value, or {@code null}
     * @return the message, or each member's message under its name
     */
    static String describeFinishMessages(Map<String, String> messages, String userMessage) {
        if (userMessage != null && !userMessage.isBlank()) {
            return userMessage.strip();
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> entry : messages.entrySet()) {
            if (!sb.isEmpty()) {
                sb.append("\n\n");
            }
            sb.append("── ").append(entry.getKey()).append("\n").append(entry.getValue());
        }
        return sb.toString();
    }

    /**
     * Build the crash-recovery guidance message thrown when a subproject's
     * merge sequence fails partway through the merge pass (ike-issues#667).
     *
     * <p>By the time the merge pass runs, the prep pass has already
     * stripped the branch qualifier from <em>every</em> eligible
     * subproject's feature-branch POM (a {@code merge-prep} commit on the
     * feature branch), so the workspace compiles regardless of where the
     * merge pass stopped. The message states exactly that, names which
     * subprojects already merged, which one failed, and which remain, and
     * emits the resume command — re-running the same publish goal skips
     * already-merged subprojects via {@link #ALREADY_DONE} and finishes
     * the rest.
     *
     * @param goal       the publish goal to resume with (e.g.
     *                   {@code FEATURE_FINISH_MERGE_PUBLISH})
     * @param feature    the feature name (for the {@code -Dfeature=} flag)
     * @param mergedSoFar subprojects whose merge completed before the failure
     * @param failed     the subproject whose merge sequence threw
     * @param remaining  eligible subprojects not yet attempted
     * @return the formatted guidance message
     */
    static String resumeGuidance(WsGoal goal, String feature,
                                  List<String> mergedSoFar, String failed,
                                  List<String> remaining) {
        StringBuilder sb = new StringBuilder();
        sb.append("Feature-finish failed while merging '").append(failed)
                .append("'.\n\n");
        sb.append("The version strip is already applied to all subprojects, "
                + "so the workspace still compiles — no subproject is left on "
                + "a branch-qualified version.\n\n");
        if (mergedSoFar.isEmpty()) {
            sb.append("Merged before the failure: (none)\n");
        } else {
            sb.append("Merged before the failure: ")
                    .append(String.join(", ", mergedSoFar)).append("\n");
        }
        sb.append("Failed: ").append(failed).append("\n");
        if (remaining.isEmpty()) {
            sb.append("Remaining: (none)\n");
        } else {
            sb.append("Remaining: ").append(String.join(", ", remaining))
                    .append("\n");
        }
        sb.append("\nFix the cause above, then re-run the same goal to resume "
                + "— already-merged subprojects are skipped automatically:\n\n");
        sb.append("  ./mvnw ").append(goal.qualified())
                .append(" -Dfeature=").append(feature);
        return sb.toString();
    }

    /**
     * Strip branch-qualified version back to base SNAPSHOT.
     * Returns the base version, or null if no stripping was needed.
     *
     * <p>Idempotent: when the POM version is already a plain
     * {@code -SNAPSHOT} (the qualifier was stripped by an earlier run),
     * {@code containsBranchQualifier} returns {@code false} and the method
     * returns {@code null} without staging or committing. This makes the
     * front-loaded prep pass safe to repeat on resume (ike-issues#667).
     */
    static String stripBranchVersion(File dir, Subproject subproject,
                                      String branchName, Log log)
            throws MojoException {
        // Read actual version from POM on disk — workspace.yaml may be stale
        // if the branch update commit failed (#83).
        String currentVersion = readCurrentVersion(dir, log);
        String qualifier = qualifierFromBranch(branchName);
        if (currentVersion == null
                || !containsBranchQualifier(currentVersion, qualifier)) {
            return null;
        }

        String baseVersion = stripQualifier(currentVersion, qualifier);

        log.info("    version: " + currentVersion + " → " + baseVersion);
        setAllVersions(dir, currentVersion, baseVersion, log);

        // Also strip any other branch-qualified versions in the POM tree
        // (BOM imports, version properties, etc. set by cascadeBomProperties
        // and cascadeBomImports during feature-start).
        stripAllBranchQualifiedVersions(dir, qualifier, log);

        ReleaseSupport.exec(dir, log, "git", "add", "-A");
        ReleaseSupport.exec(dir, log, "git", "commit", "-m",
                "merge-prep: strip branch qualifier → " + baseVersion);

        return baseVersion;
    }

    /**
     * Refresh a bare-mode repository's local target branch from its
     * {@code origin} before a finish lands the feature on it — the
     * single-repository counterpart of the workspace finish's
     * {@link RefreshMainSupport#refreshOrThrowWithRoot} call, and the same
     * call bare {@code ws:update-feature} makes.
     *
     * <p>For a local-origin sibling (IKE-Network/ike-issues#992) the origin
     * is the parent checkout, so this brings in whatever the parent's
     * target branch gained since the sibling was cut; without it the
     * finish lands on a stale base and the parent refuses the
     * fast-forward (IKE-Network/ike-issues#1441). A repository with no
     * {@code origin} is skipped.
     *
     * @param dir          the repository root (bare mode's only member)
     * @param targetBranch the branch the feature is finished into
     * @param publish      {@code true} refreshes the local branch;
     *                     {@code false} (draft) only reports what a refresh
     *                     would do, never moving a local ref (#570)
     * @param log          Maven logger
     * @throws MojoException on a refresh that would conflict (publish)
     */
    static void refreshBareTarget(File dir, String targetBranch,
                                  boolean publish, Log log)
            throws MojoException {
        // The repo's parent folder as root, so new File(root, name)
        // resolves back to the repo (as in bare ws:update-feature).
        Path repo = dir.toPath().toAbsolutePath().normalize();
        File root = repo.getParent().toFile();
        List<String> self = List.of(repo.getFileName().toString());
        if (publish) {
            RefreshMainSupport.refreshOrThrow(root, self, targetBranch, log);
        } else {
            RefreshMainSupport.previewRefresh(root, self, targetBranch, log);
        }
    }

    /**
     * Strip branch-qualified version in bare mode.
     */
    static String stripBranchVersionBare(File dir, String branchName, Log log)
            throws MojoException {
        File pom = new File(dir, "pom.xml");
        if (!pom.exists()) return null;

        String currentVersion;
        try {
            currentVersion = ReleaseSupport.readPomVersion(pom);
        } catch (MojoException e) {
            return null;
        }

        String qualifier = qualifierFromBranch(branchName);
        if (currentVersion == null
                || !containsBranchQualifier(currentVersion, qualifier)) {
            return null;
        }

        String baseVersion = stripQualifier(currentVersion, qualifier);

        log.info("  Version: " + currentVersion + " → " + baseVersion);
        setAllVersions(dir, currentVersion, baseVersion, log);
        stripAllBranchQualifiedVersions(dir, qualifier, log);
        ReleaseSupport.exec(dir, log, "git", "add", "-A");
        ReleaseSupport.exec(dir, log, "git", "commit", "-m",
                "merge-prep: strip branch qualifier → " + baseVersion);

        return baseVersion;
    }

    /**
     * Delete the local branch and, unless {@code keepRemoteBranch} is
     * set, attempt to delete the matching {@code origin/<branch>}.
     * Remote-deletion failures are <strong>soft</strong> — the method
     * logs a warning and returns the failure reason so the caller can
     * aggregate undeleted branches into the end-of-run report rather
     * than aborting the whole feature-finish (IKE-Network/ike-issues#532).
     *
     * <p>Local deletion still throws on failure — that's a real
     * problem, not a typical branch-protection rule.
     *
     * @param dir              repository root
     * @param log              Maven logger
     * @param branchName       branch to delete
     * @param keepRemoteBranch when {@code true}, skip the remote
     *                         deletion entirely (e.g. branch protection
     *                         is known to forbid it)
     * @return {@code null} on success (or no remote present, or
     *         {@code keepRemoteBranch=true}); the underlying git error
     *         message when the remote deletion was attempted and failed
     * @throws MojoException if the local branch deletion fails
     */
    static String deleteBranch(File dir, Log log, String branchName,
                                boolean keepRemoteBranch) throws MojoException {
        VcsOperations.deleteBranch(dir, log, branchName);
        log.info("    deleted local branch: " + branchName);

        if (keepRemoteBranch) {
            log.info("    -DkeepRemoteBranch=true — keeping origin/"
                    + branchName);
            return null;
        }

        Optional<String> remoteSha = VcsOperations.remoteSha(dir, "origin", branchName);
        if (remoteSha.isEmpty()) {
            log.info("    remote branch origin/" + branchName
                    + " does not exist (never pushed) — skipping");
            return null;
        }

        try {
            VcsOperations.deleteRemoteBranch(dir, log, "origin", branchName);
            log.info("    deleted remote branch: origin/" + branchName);
            return null;
        } catch (MojoException e) {
            String reason = e.getMessage();
            log.warn("    ⚠ could not delete remote branch origin/"
                    + branchName + ": " + reason);
            return reason;
        }
    }

    /**
     * Convenience overload that calls {@link #deleteBranch(File, Log,
     * String, boolean)} with {@code keepRemoteBranch=false} and treats
     * a soft-fail as a no-op. Existing callers (e.g. the workspace-repo
     * merge step) used to depend on the void-returning behaviour and
     * just wanted a best-effort delete; preserved here so they keep
     * working without per-call refactoring.
     *
     * @param dir        repository root
     * @param log        Maven logger
     * @param branchName branch to delete
     * @throws MojoException if the local branch deletion fails
     */
    static void deleteBranch(File dir, Log log, String branchName)
            throws MojoException {
        deleteBranch(dir, log, branchName, false);
    }

    /**
     * Remove the feature branch's snapshot site of each component from the
     * site host. Best-effort: the finish goes on when a removal fails.
     *
     * <p>Removing a site that was never published succeeds ({@code rm -rf}),
     * so a failure means the host was not reached or refused the command —
     * a problem the next removals would share. The first failure therefore
     * stops the cleanup with one warning that names every site left in
     * place and the command to remove them by hand, instead of waiting on
     * the host once per component (IKE-Network/ike-issues#982).
     *
     * @param root       workspace root
     * @param components components whose sites to remove
     * @param branchName the feature branch, e.g. {@code feature/x}
     * @param siteHost   runs the removal commands
     * @param log        Maven logger
     */
    static void cleanFeatureSites(File root, List<String> components,
                                  String branchName, SiteHost.Runner siteHost,
                                  Log log) {
        String featurePath = ReleaseSupport.branchToSitePath(branchName);
        List<String> sites = new ArrayList<>();
        for (String name : components) {
            sites.add(ReleaseSupport.siteDiskPath(name, "snapshot", featurePath));
        }
        for (int i = 0; i < components.size(); i++) {
            try {
                siteHost.run(new File(root, components.get(i)),
                        SiteHost.removeDirectory(sites.get(i)), log);
            } catch (MojoException e) {
                List<String> left = sites.subList(i, sites.size());
                log.warn("Snapshot sites not removed from "
                        + ReleaseSupport.SITE_SSH_HOST + ": "
                        + String.join(", ", left));
                log.warn("  " + e.getMessage());
                log.warn("  Remove them by hand: ssh "
                        + ReleaseSupport.SITE_SSH_HOST + " rm -rf "
                        + String.join(" ", left));
                return;
            }
        }
    }

    /**
     * Restore workspace.yaml branch AND version fields after a feature lands,
     * and commit. Branches go back to {@code targetBranch}; every {@code
     * version:} field carrying the feature qualifier is de-qualified to base
     * (#768/#763) — otherwise the manifest is stranded on
     * {@code X-<feature>-SNAPSHOT} while the poms it declares are already at
     * base.
     */
    static void updateWorkspaceYaml(Path manifestPath, List<String> components,
                                      String targetBranch, String feature,
                                      Log log) {
        try {
            Map<String, String> updates = new LinkedHashMap<>();
            for (String name : components) {
                updates.put(name, targetBranch);
            }
            ManifestWriter.updateBranches(manifestPath, updates);
            log.info("  Updated workspace.yaml branches → " + targetBranch);

            // De-qualify the version: fields too (#768/#763): the inverse of
            // the qualification ws:feature-start applied. Without this the
            // manifest is left inconsistent with the subprojects and the
            // workspace root, whose poms are already de-qualified.
            String qualifier = qualifierFromBranch("feature/" + feature);
            ManifestWriter.stripVersionQualifiers(manifestPath, qualifier);
            log.info("  Restored workspace.yaml versions (stripped '"
                    + qualifier + "')");

            File wsRoot = manifestPath.getParent().toFile();
            File wsGit = new File(wsRoot, ".git");
            if (wsGit.exists()) {
                ReleaseSupport.exec(wsRoot, log, "git", "add", Manifests.name(wsRoot));
                if (VcsOperations.hasStagedChanges(wsRoot)) {
                    ReleaseSupport.exec(wsRoot, log, "git", "commit", "-m",
                            "workspace: restore branches + versions to "
                                    + targetBranch + " after feature/" + feature);
                }
            }
        } catch (IOException | MojoException e) {
            log.warn("  Could not update workspace.yaml: " + e.getMessage());
        }
    }

    /**
     * Merge the workspace aggregator repo from the feature branch to the
     * target branch. Mirrors the per-subproject merge: checkout target,
     * no-ff merge.
     *
     * <p>Deliberately performs <em>no push and no branch deletion</em>:
     * pushing belongs to the verified push phase that runs after the
     * workspace.yaml reconciliation commit (so the reconciliation commit
     * is never left behind, IKE-Network/ike-issues#791), and branch
     * deletion belongs to the delete phase that runs only after every
     * member's target push is confirmed (IKE-Network/ike-issues#858).
     *
     * @param manifestPath path to workspace.yaml
     * @param branchName   the feature branch being finished
     * @param targetBranch branch the feature merges into (e.g. "main")
     * @param log          Maven logger
     * @throws MojoException if the merge sequence fails
     */
    static void mergeWorkspaceRepo(Path manifestPath, String branchName,
                                     String targetBranch, Log log)
            throws MojoException {
        File wsRoot = manifestPath.getParent().toFile();
        if (!new File(wsRoot, ".git").exists()) return;

        String wsBranch = null;
        try {
            wsBranch = VcsOperations.currentBranch(wsRoot);
        } catch (MojoException e) {
            return;
        }

        if (wsBranch != null && wsBranch.equals(branchName)) {
            // merge-prep: de-qualify the aggregator's own pom on the feature
            // branch — mirroring the per-subproject strip — so the no-ff merge
            // carries the base version onto the target instead of stranding the
            // workspace root on X-<feature>-SNAPSHOT (ike-issues#768/#763).
            stripWorkspaceRootPom(wsRoot, branchName, log);
            log.info("  Merging workspace repo: " + branchName + " → " + targetBranch);
            VcsOperations.checkout(wsRoot, log, targetBranch);
            VcsOperations.mergeNoFf(wsRoot, log, branchName,
                    "Merge " + branchName + " into " + targetBranch);
        }

        // Write state file for ws
        if (VcsState.isIkeManaged(wsRoot.toPath())) {
            VcsOperations.writeVcsState(wsRoot, VcsState.Action.FEATURE_FINISH);
        }
    }

    // ── Verified push phase + gated delete phase (#858/#791/#857) ──

    /**
     * Outcome of one member's verified target-branch push in the push
     * phase. {@code pushed} is {@code true} only when the push command
     * succeeded AND {@code origin/<target>} was confirmed (via
     * {@code ls-remote}) to be at the local target SHA afterwards.
     * A repo with no {@code origin} remote is vacuously satisfied
     * ({@code pushed=true}, reason {@code "no remote"}) — there is no
     * remote to strand work against.
     *
     * @param member the working-set member name (or
     *               {@link RefreshMainSupport#ROOT_LABEL})
     * @param pushed whether the push is confirmed on the remote
     * @param detail human-readable outcome detail (SHA, or failure reason)
     */
    record PushResult(String member, boolean pushed, String detail) {}

    /**
     * Push {@code targetBranch} for every given member directory and
     * verify each push against the remote ({@code ls-remote}), never
     * aborting mid-loop — every member gets its push attempt, and the
     * caller decides how to act on failures. Phase 1 of the two-phase
     * finish contract of IKE-Network/ike-issues#858: branch deletion is
     * only permitted once every result reports {@code pushed}.
     *
     * @param memberDirs   member name → repository directory, in push order
     * @param targetBranch the branch to push (e.g. "main")
     * @param log          Maven logger
     * @return one result per member, in iteration order
     */
    static List<PushResult> pushTargetsVerified(Map<String, File> memberDirs,
                                                String targetBranch, Log log) {
        List<PushResult> results = new ArrayList<>();
        for (Map.Entry<String, File> entry : memberDirs.entrySet()) {
            String member = entry.getKey();
            File dir = entry.getValue();
            if (!new File(dir, ".git").exists()) {
                results.add(new PushResult(member, true, "no git repo"));
                continue;
            }
            if (!network.ike.plugin.ReleaseSupport.hasRemote(dir, "origin")) {
                log.info("    " + member + " — no origin remote; local only");
                results.add(new PushResult(member, true, "no remote"));
                continue;
            }
            try {
                VcsOperations.push(dir, log, "origin", targetBranch);
                String localSha = VcsOperations.branchSha(dir, targetBranch);
                Optional<String> remote = VcsOperations.remoteSha(
                        dir, "origin", targetBranch);
                if (remote.isPresent() && localSha.equals(remote.get())) {
                    log.info("    " + Ansi.green("✓ ") + member + " — "
                            + targetBranch + " pushed (" + localSha + ")");
                    results.add(new PushResult(member, true, localSha));
                } else {
                    String seen = remote.map(s -> "origin/" + targetBranch
                            + " is at " + s).orElse("origin/" + targetBranch
                            + " is unreadable");
                    log.warn("    " + Ansi.red("✗ ") + member
                            + " — push verification failed: " + seen);
                    results.add(new PushResult(member, false,
                            "verification failed: " + seen));
                }
            } catch (MojoException e) {
                log.warn("    " + Ansi.red("✗ ") + member + " — push failed: "
                        + e.getMessage());
                results.add(new PushResult(member, false, e.getMessage()));
            }
        }
        return results;
    }

    /**
     * Whether any of the given directories has an {@code origin} remote.
     * The #858 stranding hazard only exists when a remote exists — a
     * purely local working set can delete feature branches without a
     * push phase (the squash already lives on local {@code target}).
     *
     * @param dirs directories to test
     * @return true if at least one has an {@code origin} remote
     */
    static boolean anyHasOriginRemote(Iterable<File> dirs) {
        for (File dir : dirs) {
            if (new File(dir, ".git").exists()
                    && network.ike.plugin.ReleaseSupport.hasRemote(dir, "origin")) {
                return true;
            }
        }
        return false;
    }

    /**
     * The gated delete phase of the two-phase finish (#858): delete the
     * feature branch (local + remote) for every member and the workspace
     * root — but only when it is safe. Deletion is skipped entirely
     * (returning the reason) when {@code keepBranch} is set, when any
     * push in the push phase failed, or when {@code push=false} while at
     * least one member has an {@code origin} remote (deleting remote
     * feature branches with unpushed target commits is exactly how work
     * ends up on no remote). A fully local working set — no member has
     * an {@code origin} — deletes freely with {@code push=false}.
     *
     * @param root             workspace root directory
     * @param members          member names whose branches to delete
     * @param branchName       the feature branch to delete
     * @param targetBranch     the merge target (for the kept-reason text)
     * @param keepBranch       {@code -DkeepBranch=true}
     * @param push             whether the push phase ran ({@code -Dpush})
     * @param anyPushFailure   whether any push-phase result failed
     * @param keepRemoteBranch {@code -DkeepRemoteBranch=true} (#532)
     * @param undeletedRemote  out-param: member → git error for remote
     *                         deletions that soft-failed (#532)
     * @param log              Maven logger
     * @return the reason branches were kept, or {@code null} when the
     *         deletion ran
     */
    static String deletePhase(File root, List<String> members,
                              String branchName, String targetBranch,
                              boolean keepBranch, boolean push,
                              boolean anyPushFailure, boolean keepRemoteBranch,
                              Map<String, String> undeletedRemote, Log log) {
        if (keepBranch) {
            return "-DkeepBranch=true";
        }
        if (anyPushFailure) {
            return "push failures (see below)";
        }
        List<File> dirs = new ArrayList<>();
        for (String name : members) {
            dirs.add(new File(root, name));
        }
        dirs.add(root);
        if (!push && anyHasOriginRemote(dirs)) {
            return "-Dpush=false — branches are only deleted after a "
                    + "confirmed push of " + targetBranch + "; run "
                    + WsGoal.PUSH.qualified() + ", then "
                    + WsGoal.CLEANUP_PUBLISH.qualified();
        }
        for (String name : members) {
            File dir = new File(root, name);
            if (!new File(dir, ".git").exists()
                    || !VcsOperations.localBranchExists(dir, branchName)) {
                continue;   // already gone (prior run / never created)
            }
            try {
                String remoteFailReason = deleteBranch(
                        dir, log, branchName, keepRemoteBranch);
                if (remoteFailReason != null) {
                    undeletedRemote.put(name, remoteFailReason);
                }
            } catch (MojoException e) {
                log.warn("    could not delete " + name + "/" + branchName
                        + ": " + e.getMessage());
            }
        }
        if (new File(root, ".git").exists()
                && VcsOperations.localBranchExists(root, branchName)) {
            try {
                deleteBranch(root, log, branchName, keepRemoteBranch);
            } catch (MojoException e) {
                log.warn("  Could not delete ws branch: " + e.getMessage());
            }
        }
        return null;
    }

    // ── Parent-workspace sync (#934) ──────────────────────────────

    /**
     * The sibling-clone separator (U+A789 {@code ꞉}) between a workspace
     * name and its feature suffix: {@code <workspace>꞉<feature>}.
     */
    static final char SIBLING_SEPARATOR = '꞉';

    /**
     * Derive the parent workspace a sibling clone was cut from, by the
     * naming convention {@code <parent>꞉<feature>} — siblings are created
     * as filesystem siblings of their parent (ws:feature-start-sibling).
     * Convention-derived on purpose (settled #934): no marker file to go
     * stale, and it works for siblings created before this feature.
     *
     * @param wsRoot the (possibly sibling) workspace root directory
     * @return the parent directory, or empty when {@code wsRoot} is not a
     *         sibling clone or the derived parent does not exist
     */
    static Optional<File> deriveParentWorkspace(File wsRoot) {
        String name = wsRoot.getName();
        int idx = name.indexOf(SIBLING_SEPARATOR);
        if (idx <= 0) {
            return Optional.empty();
        }
        File parent = new File(wsRoot.getParentFile(), name.substring(0, idx));
        if (!parent.isDirectory() || !new File(parent, ".git").exists()) {
            return Optional.empty();
        }
        return Optional.of(parent);
    }

    /**
     * Propagate a finished feature back to the parent workspace the
     * sibling was cut from (IKE-Network/ike-issues#934, settled
     * 2026-07-27): fast-forward-only refresh of {@code targetBranch}
     * across the parent working set — root repo and every subproject.
     *
     * <p>Runs only after the verified push phase has confirmed every
     * member's target push, so {@code origin/<target>} is current and the
     * parent update is a pure FF in the common case. Semantics per
     * member: fast-forward applied (ref-only when checked out elsewhere);
     * local-ahead left alone; divergence warned and skipped — never a
     * stash, never a merge, never a touched working tree. Best-effort
     * throughout: any failure warns and returns; the finish never fails
     * on parent propagation.
     *
     * @param wsRoot       the sibling workspace root the finish ran in
     * @param targetBranch the branch that was finished into (e.g. "main")
     * @param log          Maven logger
     */
    static void propagateToParent(File wsRoot, String targetBranch, Log log) {
        try {
            Optional<File> derived = deriveParentWorkspace(wsRoot);
            if (derived.isEmpty()) {
                return;   // not a sibling clone — nothing to sync
            }
            File parent = derived.get();
            log.info("");
            log.info("  " + Ansi.cyan("→ ") + "Syncing parent workspace '"
                    + parent.getName() + "' (" + targetBranch
                    + ", fast-forward only; -DsyncParent=false to skip)...");

            Map<String, File> memberDirs = new LinkedHashMap<>();
            Path parentManifest = Manifests.path(parent);
            if (Files.exists(parentManifest)) {
                for (String name : network.ike.workspace.ManifestReader
                        .read(parentManifest).subprojects().keySet()) {
                    memberDirs.put(name, new File(parent, name));
                }
            }
            memberDirs.put(RefreshMainSupport.ROOT_LABEL, parent);

            for (Map.Entry<String, File> entry : memberDirs.entrySet()) {
                String label = entry.getKey();
                File dir = entry.getValue();
                if (!new File(dir, ".git").exists()) {
                    continue;
                }
                try {
                    RefreshMainSupport.Outcome outcome = RefreshMainSupport
                            .refresh(dir, label, targetBranch,
                                    RefreshMainSupport.DEFAULT_REMOTE, log, true);
                    switch (outcome) {
                        case RefreshMainSupport.FastForwarded(String c, int n) -> {
                            RefreshMainSupport.applyFastForward(
                                    dir, targetBranch, log);
                            log.info("    " + Ansi.green("✓ ") + c
                                    + " — fast-forwarded (" + n + " commit"
                                    + (n == 1 ? "" : "s") + ")");
                        }
                        case RefreshMainSupport.CreatedFromRemote(String c) -> {
                            RefreshMainSupport.applyFastForward(
                                    dir, targetBranch, log);
                            log.info("    " + Ansi.green("✓ ") + c
                                    + " — " + targetBranch
                                    + " created from origin");
                        }
                        case RefreshMainSupport.UpToDate(String c) ->
                                log.info("    " + c + " — up to date");
                        case RefreshMainSupport.AheadOnly(String c, int n) ->
                                log.info("    " + c + " — local "
                                        + targetBranch + " has " + n
                                        + " unpushed commit"
                                        + (n == 1 ? "" : "s") + "; left alone");
                        case RefreshMainSupport.AutoResolved(
                                String c, int l, int r) ->
                                log.warn("    " + Ansi.yellow("⚠ ") + c
                                        + " — diverged from origin/"
                                        + targetBranch + "; skipped — run "
                                        + WsGoal.PULL.qualified()
                                        + " in the parent to reconcile");
                        case RefreshMainSupport.Conflicts(
                                String c, List<String> files) ->
                                log.warn("    " + Ansi.yellow("⚠ ") + c
                                        + " — diverged with " + files.size()
                                        + " conflicting file"
                                        + (files.size() == 1 ? "" : "s")
                                        + "; skipped — resolve in the parent");
                        case RefreshMainSupport.Skipped(String c, String r) ->
                                log.debug("    " + c + " — skipped (" + r + ")");
                    }
                } catch (MojoException e) {
                    log.warn("    " + Ansi.yellow("⚠ ") + label
                            + " — parent sync skipped: " + e.getMessage());
                }
            }
        } catch (Exception e) {
            // Best-effort by contract (#934): the finish never fails on
            // parent propagation.
            log.warn("  Parent workspace sync skipped: " + e.getMessage());
        }
    }

    /**
     * Build the failure message thrown when the push phase left members
     * stranded (commit on local {@code target} only). Names each stranded
     * member with its reason, states explicitly that <em>no feature
     * branch was deleted</em> (the #858 safety contract), and emits the
     * copy-pasteable recovery: {@code ws:push} to land the stranded
     * targets, then {@code ws:cleanup-publish} to collect the kept
     * feature branches (workspace.yaml is already reconciled by the time
     * the push phase runs, so a finish re-run would read the members as
     * plain skips — cleanup is the sanctioned deletion path).
     *
     * @param failures     the failed push results
     * @param targetBranch the target branch that could not be fully pushed
     * @return the formatted failure message
     */
    static String pushPhaseFailureMessage(List<PushResult> failures,
                                          String targetBranch) {
        StringBuilder sb = new StringBuilder();
        sb.append("Feature-finish stopped: ").append(failures.size())
                .append(" member(s) failed to push ").append(targetBranch)
                .append(" — their merge commits exist on local ")
                .append(targetBranch).append(" only:\n");
        for (PushResult r : failures) {
            sb.append("  ").append(r.member()).append(" — ")
                    .append(r.detail()).append("\n");
        }
        sb.append("\nNo feature branch was deleted (branches are only "
                + "deleted after every ").append(targetBranch)
                .append(" push is confirmed).\n\n");
        sb.append("Recover with:\n");
        sb.append("  ./mvnw ").append(WsGoal.PUSH.qualified())
                .append("               # lands the stranded ")
                .append(targetBranch).append(" commits\n");
        sb.append("  ./mvnw ").append(WsGoal.CLEANUP_PUBLISH.qualified())
                .append("    # collects the kept feature branches");
        return sb.toString();
    }

    /**
     * De-qualify the aggregator's own {@code pom.xml} version on the current
     * (feature) branch, mirroring the per-subproject {@link #stripBranchVersion}
     * so a subsequent no-ff merge carries the base version onto the target
     * (ike-issues#768/#763).
     *
     * <p>Unlike {@code stripBranchVersion}, this touches ONLY the workspace
     * root {@code pom.xml} — never the subproject poms beneath it, which are
     * separate git repositories de-qualified individually. Idempotent: a no-op
     * when the root is already at its base {@code -SNAPSHOT}.
     *
     * @param wsRoot     the workspace root directory (its own git repo)
     * @param branchName the feature branch being finished
     * @param log        Maven logger
     * @throws MojoException if the pom cannot be rewritten or committed
     */
    private static void stripWorkspaceRootPom(File wsRoot, String branchName,
                                              Log log) throws MojoException {
        String qualifier = qualifierFromBranch(branchName);
        String current = readCurrentVersion(wsRoot, log);
        if (current == null || !containsBranchQualifier(current, qualifier)) {
            return;
        }
        String base = stripQualifier(current, qualifier);
        ReleaseSupport.setPomVersion(new File(wsRoot, "pom.xml"), current, base);
        log.info("    workspace root version: " + current + " → " + base);
        ReleaseSupport.exec(wsRoot, log, "git", "add", "pom.xml");
        ReleaseSupport.exec(wsRoot, log, "git", "commit", "-m",
                "merge-prep: strip branch qualifier from aggregator → " + base);
    }

    /**
     * Scan for stale feature branches across all subprojects and offer
     * interactive cleanup after a successful feature-finish.
     *
     * <p>Stale branches are feature branches that are fully merged into
     * the target branch and are not the branch just finished. The
     * interactive prompt defaults to "no" so unattended/batch runs
     * leave stale branches in place rather than deleting them
     * silently.
     *
     * @param root           workspace root directory
     * @param components     subproject names to scan
     * @param finishedBranch the branch that was just finished (excluded
     *                       from the stale list)
     * @param targetBranch   the merge target (e.g., "main")
     * @param prompter       prompter for the cleanup confirmation
     * @param log            Maven logger
     */
    static void promptStaleBranchCleanup(File root, List<String> components,
                                           String finishedBranch, String targetBranch,
                                           network.ike.plugin.support.IkePrompter prompter,
                                           Log log) {
        // Collect stale branches across all subprojects
        Map<String, List<String>> staleBranches = new LinkedHashMap<>();
        for (String name : components) {
            File dir = new File(root, name);
            if (!new File(dir, ".git").exists()) continue;

            List<String> merged = VcsOperations.mergedBranches(
                    dir, targetBranch, "feature/");
            List<String> stale = merged.stream()
                    .filter(b -> !b.equals(finishedBranch))
                    .toList();
            if (!stale.isEmpty()) {
                staleBranches.put(name, stale);
            }
        }

        if (staleBranches.isEmpty()) return;

        // Collect unique branch names with last-commit dates
        Set<String> uniqueBranches = new TreeSet<>();
        staleBranches.values().forEach(uniqueBranches::addAll);

        log.info("");
        log.info("  Stale feature branches (merged into " + targetBranch + "):");
        for (String branch : uniqueBranches) {
            // Get date from first subproject that has it
            String date = "unknown";
            for (Map.Entry<String, List<String>> entry : staleBranches.entrySet()) {
                if (entry.getValue().contains(branch)) {
                    date = VcsOperations.branchLastCommitDate(
                            new File(root, entry.getKey()), branch);
                    break;
                }
            }
            int subprojectCount = (int) staleBranches.values().stream()
                    .filter(list -> list.contains(branch))
                    .count();
            log.info("    " + branch + " (" + subprojectCount
                    + " subproject" + (subprojectCount == 1 ? "" : "s")
                    + ", last commit: " + date + ")");
        }

        // Prompt for deletion. Default "no" so non-interactive runs
        // (batch mode) leave the branches in place.
        log.info("");
        String prompt = "Delete " + uniqueBranches.size() + " stale branch"
                + (uniqueBranches.size() == 1 ? "" : "es") + "?";

        boolean delete = prompter != null && prompter.confirm(prompt, false);

        if (delete) {
            for (Map.Entry<String, List<String>> entry : staleBranches.entrySet()) {
                File dir = new File(root, entry.getKey());
                for (String branch : entry.getValue()) {
                    try {
                        VcsOperations.deleteBranch(dir, log, branch);
                        log.info("    deleted: " + entry.getKey() + "/" + branch);
                    } catch (MojoException e) {
                        log.warn("    could not delete " + entry.getKey()
                                + "/" + branch + ": " + e.getMessage());
                    }
                }
            }
            log.info("  Stale branches cleaned up.");
        } else {
            log.info("  Skipping stale branch cleanup.");
        }
    }

    // ── Post-merge qualifier guard ────────────────────────────────

    /**
     * Verify that no branch-qualified versions remain in the subproject's
     * POM tree after merging to the target branch. If any are found, they
     * are auto-stripped and committed as a fixup.
     *
     * <p>This guards against contamination when the merge-prep strip was
     * incomplete (e.g., some POMs were missed) or when commits were
     * cherry-picked outside the {@code ws:} workflow.
     *
     * @param dir        the subproject directory (now on the target branch)
     * @param branchName the feature branch that was just merged
     * @param log        Maven logger
     * @throws MojoException if POM files cannot be scanned or committed
     */
    static void verifyAndFixQualifiers(File dir, String branchName, Log log)
            throws MojoException {
        String qualifier = qualifierFromBranch(branchName);
        if (qualifier == null) return;

        List<File> allPoms = ReleaseSupport.findPomFiles(dir);
        List<String> contaminated = new ArrayList<>();

        // Match only Maven version coordinates that still carry the
        // branch qualifier — i.e. <digits>(.<digits>)*-<qualifier>-SNAPSHOT.
        // The previous content.contains("-" + qualifier + "-") check
        // also flagged legitimate artifactIds, groupIds, and property
        // names that happened to share the qualifier substring
        // (ike-issues#292).
        Pattern qualifiedVersion = Pattern.compile(
                "\\b\\d+(?:\\.\\d+)*-" + Pattern.quote(qualifier) + "-SNAPSHOT\\b");

        for (File pom : allPoms) {
            try {
                String content = Files.readString(pom.toPath(), StandardCharsets.UTF_8);
                if (qualifiedVersion.matcher(content).find()) {
                    contaminated.add(dir.toPath().relativize(pom.toPath()).toString());
                }
            } catch (IOException e) {
                log.warn("    Could not read " + pom + ": " + e.getMessage());
            }
        }

        if (contaminated.isEmpty()) return;

        log.warn("    Post-merge guard: " + contaminated.size()
                + " POM(s) still contain branch qualifier '" + qualifier + "'");
        for (String path : contaminated) {
            log.warn("      " + path);
        }

        // Auto-strip and commit
        stripAllBranchQualifiedVersions(dir, qualifier, log);

        // Also strip the artifact version if still qualified
        String currentVersion = readCurrentVersion(dir, log);
        if (currentVersion != null
                && containsBranchQualifier(currentVersion, qualifier)) {
            String baseVersion = stripQualifier(currentVersion, qualifier);
            setAllVersions(dir, currentVersion, baseVersion, log);
            log.info("    Auto-fixed: " + currentVersion + " → " + baseVersion);
        }

        ReleaseSupport.exec(dir, log, "git", "add", "-A");
        String status = ReleaseSupport.execCapture(dir,
                "git", "status", "--porcelain");
        if (!status.isEmpty()) {
            ReleaseSupport.exec(dir, log, "git", "commit", "-m",
                    "fixup: strip residual branch qualifier '"
                            + qualifier + "' after merge");
            log.info("    Auto-fixed and committed qualifier cleanup");
        }
    }

    /**
     * Scan a subproject directory for any version strings containing a
     * branch qualifier. Returns the list of POM-relative paths that
     * are contaminated, or an empty list if clean.
     *
     * <p>This is a read-only check suitable for use in verification
     * goals or draft modes.
     *
     * @param dir        the subproject directory
     * @param qualifier  the branch qualifier to search for
     * @return list of relative POM paths containing the qualifier
     */
    static List<String> findQualifierContamination(File dir, String qualifier) {
        List<String> contaminated = new ArrayList<>();
        if (qualifier == null) return contaminated;

        List<File> allPoms;
        try {
            allPoms = ReleaseSupport.findPomFiles(dir);
        } catch (MojoException e) {
            return contaminated;
        }

        for (File pom : allPoms) {
            try {
                String content = Files.readString(pom.toPath(), StandardCharsets.UTF_8);
                if (content.contains("-" + qualifier + "-")) {
                    contaminated.add(dir.toPath().relativize(pom.toPath()).toString());
                }
            } catch (IOException ignored) {
            }
        }

        return contaminated;
    }

    /**
     * Predict, without touching the tree, whether squash-merging
     * {@code branchName} would leave nothing to commit: whether the
     * branch differs from its merge base with {@code baseRef} only by the
     * branch qualifier that merge-prep strips before the merge
     * (IKE-Network/ike-issues#990).
     *
     * <p>Every file the branch changed must be a {@code pom.xml}, and
     * each of those POMs, with {@code -<qualifier>-SNAPSHOT} turned back
     * into {@code -SNAPSHOT} as {@link #stripQualifier} does, must read
     * exactly as it did at the merge base. Any other POM change (an added
     * property or dependency, a removed version pin, a POM added or
     * deleted) is content the squash commits. An empty diff is
     * version-only too.
     *
     * <p>This is the draft's prediction only. The publish path decides by
     * whether the squash left staged changes.
     *
     * @param dir        the subproject's repository
     * @param baseRef    the ref the feature is assessed against (normally
     *                   {@code origin/<target>}, see
     *                   {@link RefreshMainSupport#assessmentRef})
     * @param branchName the feature branch
     * @return {@code true} when only the branch qualifier would change
     */
    static boolean predictVersionOnly(File dir, String baseRef,
                                      String branchName) {
        List<String> changed = VcsOperations.changedFiles(dir, baseRef, branchName);
        if (changed.isEmpty()) return true;
        boolean pomsOnly = changed.stream().allMatch(
                p -> p.equals("pom.xml") || p.endsWith("/pom.xml"));
        if (!pomsOnly) return false;

        String qualifier = qualifierFromBranch(branchName);
        try {
            String mergeBase = ReleaseSupport.execCapture(dir,
                    "git", "merge-base", baseRef, branchName);
            for (String path : changed) {
                String before = ReleaseSupport.execCapture(dir,
                        "git", "show", mergeBase + ":" + path);
                String after = ReleaseSupport.execCapture(dir,
                        "git", "show", branchName + ":" + path);
                if (!before.equals(stripQualifier(after, qualifier))) {
                    return false;
                }
            }
            return true;
        } catch (MojoException e) {
            // A POM added or deleted on the branch has no blob at one
            // end, and that is content. Any other failure to read leaves
            // the question open; say "content", the label that promises
            // nothing publish might not do.
            return false;
        }
    }

    // ── Internal helpers ─────────────────────────────────────────

    private static String readCurrentVersion(File dir, Log log) {
        try {
            return ReleaseSupport.readPomVersion(new File(dir, "pom.xml"));
        } catch (MojoException e) {
            log.warn("    Could not read version from " + dir.getName()
                    + "/pom.xml: " + e.getMessage());
            return null;
        }
    }

    /**
     * Derive the version qualifier from a feature branch name.
     * For example, {@code "feature/search-provider-diagnostics"}
     * yields {@code "search-provider-diagnostics"} via
     * {@link VersionSupport#safeBranchName(String)}.
     *
     * <p>This is intentionally derived from the branch name rather
     * than parsed from the version string, because version strings
     * may use non-semver schemes (date-based, single-segment, etc.)
     * where structural parsing of the numeric/qualifier boundary
     * is ambiguous.
     *
     * @param branchName the full branch name (e.g., "feature/my-work")
     * @return the qualifier as it appears in version strings
     */
    private static String qualifierFromBranch(String branchName) {
        return VersionSupport.safeBranchName(branchName);
    }

    /**
     * Check whether a version string contains the given branch qualifier.
     * Matches versions of any numeric depth (single-segment, semver,
     * or otherwise) — never assumes a specific version scheme.
     *
     * @param version   version string to test
     * @param qualifier the branch qualifier to look for
     * @return true if the version is a SNAPSHOT containing the qualifier
     */
    private static boolean containsBranchQualifier(String version, String qualifier) {
        return version != null
                && version.endsWith("-SNAPSHOT")
                && version.contains("-" + qualifier + "-");
    }

    /**
     * Strip the branch qualifier from a version, returning the base SNAPSHOT.
     *
     * @param version   branch-qualified version
     * @param qualifier the qualifier to strip
     * @return base SNAPSHOT version
     */
    private static String stripQualifier(String version, String qualifier) {
        return version.replace("-" + qualifier + "-SNAPSHOT", "-SNAPSHOT");
    }

    /**
     * Scan all POM files in a subproject for version strings containing
     * the given branch qualifier and strip them back to base SNAPSHOT.
     * This reverses the cascade done by feature-start (BOM properties,
     * BOM imports, version properties).
     *
     * <p>Uses {@link PomModel} (Maven 4 model API) to identify
     * qualified versions in properties, dependencies, and parent
     * blocks, then applies corrections via {@link PomRewriter}
     * (OpenRewrite LST) for lossless edits. Only versions containing
     * the specific branch qualifier are modified — other non-numeric
     * suffixes (e.g., {@code rc1}, {@code beta}) are left untouched.
     *
     * <p>No assumption is made about the numeric version scheme:
     * single-segment ({@code 92}), two-segment ({@code 1.0}), semver
     * ({@code 3.0.7}), and deeper schemes all work identically.
     *
     * @param dir       the subproject directory containing POM files
     * @param qualifier the branch qualifier to strip (e.g., "search-provider-diagnostics")
     * @param log       Maven logger
     * @throws MojoException if POM files cannot be located
     */
    private static void stripAllBranchQualifiedVersions(File dir,
                                                         String qualifier,
                                                         Log log)
            throws MojoException {
        if (qualifier == null) return;

        List<File> allPoms = ReleaseSupport.findPomFiles(dir);

        for (File pom : allPoms) {
            try {
                PomModel model = PomModel.parse(pom.toPath());
                String content = model.content();
                String updated = content;

                // Strip qualified properties
                for (Map.Entry<String, String> entry : model.properties().entrySet()) {
                    String value = entry.getValue();
                    if (containsBranchQualifier(value, qualifier)) {
                        String base = stripQualifier(value, qualifier);
                        updated = PomModel.updateProperty(
                                updated, entry.getKey(), base);
                        log.debug("    property " + entry.getKey()
                                + ": " + value + " → " + base
                                + " in " + pom.getName());
                    }
                }

                // Strip qualified dependencies (including BOM imports)
                for (Dependency dep : model.allDependencies()) {
                    String version = dep.getVersion();
                    if (containsBranchQualifier(version, qualifier)) {
                        String base = stripQualifier(version, qualifier);
                        updated = PomModel.updateDependencyVersion(
                                updated, dep.getGroupId(),
                                dep.getArtifactId(), base);
                        log.debug("    dependency " + dep.getGroupId()
                                + ":" + dep.getArtifactId()
                                + ": " + version + " → " + base
                                + " in " + pom.getName());
                    }
                }

                // Strip qualified parent version (#241: match full GA)
                Parent parent = model.parent();
                if (parent != null
                        && containsBranchQualifier(parent.getVersion(), qualifier)) {
                    String base = stripQualifier(parent.getVersion(), qualifier);
                    updated = PomModel.updateParentVersion(
                            updated, parent.getGroupId(),
                            parent.getArtifactId(), base);
                    log.debug("    parent " + parent.getGroupId() + ":"
                            + parent.getArtifactId()
                            + ": " + parent.getVersion() + " → " + base
                            + " in " + pom.getName());
                }

                if (!updated.equals(content)) {
                    Files.writeString(pom.toPath(), updated, StandardCharsets.UTF_8);
                }
            } catch (IOException e) {
                log.warn("    Could not strip versions in " + pom + ": "
                        + e.getMessage());
            }
        }
    }

    static void setAllVersions(File dir, String oldVersion, String newVersion,
                                 Log log) throws MojoException {
        File pom = new File(dir, "pom.xml");
        ReleaseSupport.setPomVersion(pom, oldVersion, newVersion);

        List<File> allPoms = ReleaseSupport.findPomFiles(dir);
        for (File subPom : allPoms) {
            if (subPom.equals(pom)) continue;
            try {
                String content = Files.readString(subPom.toPath(), StandardCharsets.UTF_8);
                if (content.contains("<version>" + oldVersion + "</version>")) {
                    String updated = content.replace(
                            "<version>" + oldVersion + "</version>",
                            "<version>" + newVersion + "</version>");
                    Files.writeString(subPom.toPath(), updated, StandardCharsets.UTF_8);
                }
            } catch (IOException e) {
                log.warn("    Could not update " + subPom + ": " + e.getMessage());
            }
        }
    }
}
