---
date_published: 2026-12-23
date_modified: 2026-12-23
canonical_url: https://ike.network/ike-platform/ike-workspace-maven-plugin/ws-goals.html
---

# ws:* Goal Reference

The `ws:*` plugin goals are a typed console over a **working set of one or more** git repositories — the declared subproject members plus the workspace root (the aggregator), all co-located working trees. With a `workspace.yaml` manifest they coordinate cross-repository operations — fanning out across every member of the working set in topological order so feature branches stay aligned, parent versions cascade in lockstep, and releases hold their own tag history even when seven repositories ship together.

Run from a single repository with no `workspace.yaml`, the working-tree and lifecycle goals — `ws:commit`, `ws:push`, `ws:pull`, `ws:sync`, `ws:scaffold`, `ws:release`, `ws:feature-`** — operate on that one repo: a *working set of one** (ike-issues#601 / #611 / #703). Goals that act on the cross-repository graph (`ws:align`, `ws:graph`, `ws:overview`, `ws:verify-convergence`, …) still require a workspace. Run `ws:help` to see, per goal, which run on a single repo and which need a workspace.

This page is the comprehensive reference. For a narrative tour of how the goals fit together day-to-day, see the [Workspace Lifecycle](workspace-lifecycle.html) page. For a quick intro to running goals from IntelliJ vs. the command line, see the [Quick Start sections](index.html#_quick_start_intellij_idea) on the workspace plugin home.

## [#conventions](#conventions)Conventions

Draft / publish split Most state-mutating goals come in two forms — `**-draft**`** (preview only, writes a markdown report, makes no on-disk changes) and ``**`-publish` (executes the action). The bare goal name (e.g. `ws:align`) is wired to the draft variant. This is a deliberate convention from ike-issues#200: every workspace mutation is two-phase, with a real chance to audit before committing. When you see `ws:align-publish`, treat the missing `-draft` suffix as the verb. Aggregator goals Most `ws:*` goals are declared as Maven aggregators (`@Mojo(aggregator = true)`). They run once at the workspace root, not once per Maven module. Invoking from any subdirectory works — the goal walks up the filesystem looking for `workspace.yaml`. When none is found, the working-tree and lifecycle goals fall back to the current repository — a working set of one — while graph goals report that a workspace is required. Topological order Working-set members are processed in dependency order. A change to an upstream component is visible to its downstream consumers in the same operation. Reverse-topological order is used for destructive operations (`feature-abandon`, `cleanup`) so downstream is removed first. Per-goal markdown reports Every `ws:*` goal writes its output to a markdown file alongside `workspace.yaml` (e.g., `ws꞉overview.md`, `ws꞉release-draft.md`). The colon in filenames uses the modifier-letter form (`U+A789`) so unix tooling treats the names as plain identifiers. Use `ws:report` to list and open them. A Maven a goal starts runs on your settings Some goals start a Maven of their own: the release’s reactor verify and deploy, the scaffold in each subproject, the reactor verify of `ws:checkpoint` and `ws:feature-start-sibling`, the `ws:align-publish` that `ws:feature-start` and `ws:checkpoint` run first, and the dependency trees of `ws:verify-convergence`. That Maven reads the settings file (`-s` or `-Dmaven.user.settings`), the installation settings (`-is`), the project settings (`-ps`) and the local repository (`-Dmaven.repo.local`) you gave the goal, each only when you gave it; with none given, it reads its user’s settings as before. Other `-D` values and `-P` profiles are not passed on (IKE-Network/ike-issues#1469). 

## [#quick-reference](#quick-reference)Quick Reference

| Goal | Phase | Purpose |
| --- | --- | --- |
| [ws:add — add a subproject](#add) | setup | Add a subproject to the workspace from a git URL |
| [align](#align-draft) | alignment | Sync inter-subproject dependency versions (preview) |
| [ws:align — sync inter-subproject dependency versions](#align-publish) | alignment | Apply the alignment changes |
| [ws:check-branch — defensive git hook](#check-branch) | hooks | Defensive post-checkout hook — warn on out-of-band branch ops |
| [checkpoint](#checkpoint-draft) | release | Tag every member at HEAD without releasing (preview) |
| [ws:checkpoint — tag without releasing](#checkpoint-publish) | release | Apply the checkpoint tags |
| [cleanup](#cleanup-draft) | cleanup | List finished feature branches (merged + squash-merged) across the workspace |
| [ws:cleanup-publish — delete finished branches](#cleanup-publish) | cleanup | Delete finished feature branches, local and remote |
| [commit](#commit-draft) | sync | Preview what would be committed across the working set (read-only) |
| [ws:commit-publish — stage + commit workspace-wide](#commit-publish) | sync | Stage + commit across the working set with VCS-bridge preamble |
| [feature-abandon](#feature-abandon-draft) | feature | Preview deletion of a feature branch workspace-wide |
| [ws:feature-abandon — discard a feature branch](#feature-abandon-publish) | feature | Delete a feature branch workspace-wide |
| [feature-finish-merge](#feature-finish-merge-draft) | feature | Preview a no-fast-forward merge back to main |
| [ws:feature-finish-merge — no-fast-forward merge](#feature-finish-merge-publish) | feature | Execute the no-ff merge |
| [feature-finish-squash](#feature-finish-squash-draft) | feature | Preview a squash-merge back to main (recommended) |
| [ws:feature-finish-squash — squash-merge back to main](#feature-finish-squash-publish) | feature | Execute the squash-merge |
| [feature-pr](#feature-pr-draft) | feature | Preview one review PR per subproject, cross-linked as a set |
| [ws:feature-pr — one review PR per subproject, as a set](#feature-pr-publish) | feature | Open the pull-request set |
| [feature-start](#feature-start-draft) | feature | Preview a coordinated feature branch |
| [ws:feature-start — coordinated feature branch](#feature-start-publish) | feature | Create the feature branch with auto-alignment |
| [feature-start-sibling](#feature-start-sibling-draft) | sibling | Preview a sibling working set beside the parent |
| [ws:feature-start-sibling — an isolated working set for one feature](#feature-start-sibling-publish) | sibling | Create the sibling: `꞉` directory, feature branch, local origins |
| [feature-track](#feature-track-draft) | feature | Preview adopting an existing feature branch in selected subprojects |
| [ws:feature-track — adopt an existing feature branch](#feature-track-publish) | feature | Check out the existing branch and align `workspace.yaml` |
| [ws:graph — dependency graph](#graph) | inspection | Print or DOT-render the workspace dependency graph |
| [ws:lint — preflight hygiene gate](#lint) | inspection | Surface preflight hygiene conditions (report-only) |
| [ws:overview — consolidated dashboard](#overview) | inspection | Consolidated manifest + graph + status + cascade |
| [ws:post-release — bump to next development version](#post-release) | release | Bump every member to the next development version |
| [ws:pull — git pull across the workspace](#pull) | sync | Take each member’s upstream commits in (fast-forward or rebase, merges kept) |
| [ws:push — git push across the workspace](#push) | sync | `git push` across the workspace |
| [reconcile-branches](#reconcile-branches-draft) | recovery | Reconcile `workspace.yaml` branch fields with on-disk git |
| [ws:reconcile-branches — recover yaml/git mismatch](#reconcile-branches-publish) | recovery | Apply branch reconciliation |
| [record-release](#record-release-draft) | release | Preview recording a member’s release (tag-aligned pin + `releases/` row) |
| [ws:record-release — pin a released member](#record-release-publish) | release | Record a member’s release in one root commit |
| [ws:refresh-main — refresh local main from origin](#refresh-main) | sync | Refresh local main from origin/main across the workspace |
| [ws:release-draft — preview a coordinated release](#release-draft) | release | Preview a coordinated multi-repo release |
| [ws:release-notes — milestone-derived release notes](#release-notes) | release | Generate notes from a GitHub milestone |
| [ws:release-publish — execute the reactor-pass release cycle](#release-publish) | release | Execute the coordinated release |
| [release-rollback](#release-rollback-draft) | recovery | Preview rolling back a failed release mission (unpushed commits/tags) |
| [ws:release-rollback — roll back a failed release mission](#release-rollback-publish) | recovery | Execute the rollback, all-or-nothing |
| [ws:release-status — diagnose in-flight releases](#release-status) | inspection | Diagnose any in-flight or partial release |
| [ws:remove — remove a subproject](#remove) | setup | Remove a subproject from `workspace.yaml` |
| [ws:report — open per-goal reports](#report) | inspection | List and open per-goal markdown reports |
| [scaffold](#scaffold-draft) | convergence | Drift report — manifest consistency, git state, denormalized field sync, parent cascade, scaffold conventions, inter-subproject alignment (preview) |
| [ws:scaffold-init — bootstrap a workspace](#scaffold-init) | setup | Bootstrap a workspace — create `workspace.yaml` if absent and clone declared-but-missing subprojects |
| [ws:scaffold-publish — apply convergence drift](#scaffold-publish) | convergence | Apply the convergence drift — single reconciler-driven goal for routine workspace upkeep |
| [ws:sibling-list — inventory the siblings](#sibling-list) | sibling | Inventory every sibling: git state, origin wiring, landed-ness |
| [sibling-remove](#sibling-remove-draft) | sibling | Preview an assessed sibling removal |
| [ws:sibling-remove — assessed removal](#sibling-remove-publish) | sibling | Remove the sibling working set and GC its lease and bundles |
| [ws:stignore — generate Syncthing ignore files](#stignore) | setup | Generate Syncthing `.stignore` files |
| [switch](#switch-draft) | feature | Preview a coordinated branch checkout |
| [ws:switch — coordinated branch checkout](#switch-publish) | feature | Execute the coordinated checkout |
| [ws:sync — pull + refresh-main + push](#sync) | sync | Pull, refresh-main, then push — the everyday daily-driver |
| [update-feature](#update-feature-draft) | feature | Preview merging main into the current feature |
| [ws:update-feature — incorporate main into feature](#update-feature-publish) | feature | Execute the main-into-feature merge |
| [ws:verify-convergence — transitive dependency convergence](#verify-convergence) | inspection | Check transitive dependency convergence across the working set |

## [#setup-goals](#setup-goals)Setup Goals

Goals for adding repositories to a workspace, removing them, and keeping the manifest in sync with the on-disk reality.

### [#wsscaffold-init--bootstrap-a-workspace](#wsscaffold-init--bootstrap-a-workspace)ws:scaffold-init — bootstrap a workspace

Bootstrap a workspace. Idempotent — safe to re-run any time a new subproject is declared in `workspace.yaml`. Two responsibilities:

1. **Manifest bootstrap** — if no `workspace.yaml` exists, generate a minimal manifest in the current directory (one entry per subdirectory with a `.git`/`pom.xml` shape, plus the workspace root POM scaffolding).
2. **Subproject hydration** — for every subproject in `workspace.yaml`, ensure the on-disk directory exists with git initialized. Three modes per subproject: 
  
    1. **Already cloned** — directory has `.git/`; skip.
    2. **Syncthing working tree** — directory exists but has no `.git/`. Initializes git in-place: `git init`, adds the remote, fetches, and resets to match the remote branch. This preserves file content synced from another machine, avoiding a re-clone overwrite.
    3. **Fresh clone** — no directory; runs `git clone`.

Subprojects are processed in topological order so dependencies are present before dependents.

Folds the retired `ws:create` and `ws:init` goals (ike-issues#393): the same goal handles first-run bootstrap and ongoing hydration of declared-but-missing subprojects.

```
mvn ws:scaffold-init
```

### [#wsadd--add-a-subproject](#wsadd--add-a-subproject)ws:add — add a subproject

Add a single repository to an existing workspace. Given a git URL, the goal:

1. Clones the repository into the workspace.
2. Derives the subproject name from the URL (or accepts `-Dsubproject=<name>`).
3. Scans the POM to derive groupId and inter-subproject dependencies.
4. Appends an entry to `workspace.yaml`.

```
mvn ws:add -Drepo=git@github.com:IKE-Network/new-component.git
mvn ws:add -Drepo=... -Dsubproject=custom-name
```

### [#wsremove--remove-a-subproject](#wsremove--remove-a-subproject)ws:remove — remove a subproject

Remove a subproject from `workspace.yaml`. Fails with a clear error if any other workspace subproject still depends on the target, unless `-Dforce=true` is passed. The on-disk directory is left in place — the developer chooses whether to delete it.

```
mvn ws:remove -Dsubproject=old-component
mvn ws:remove -Dsubproject=old-component -Dforce=true
```

### [#wsstignore--generate-syncthing-ignore-files](#wsstignore--generate-syncthing-ignore-files)ws:stignore — generate Syncthing ignore files

Generate Syncthing `.stignore` files for the workspace. Syncthing should sync source files across a developer’s own machines but must **not** sync build artifacts or git metadata (those are machine-specific and trying to sync them produces packfile corruption).

The goal generates two files: a workspace-level `.stignore` and a template that includes a shared `stignore-shared` block. Re-run any time the workspace shape changes.

```
mvn ws:stignore
```

## [#inspection-goals](#inspection-goals)Inspection Goals

Read-only goals that report on workspace state without changing anything. Safe to run any time. Most write a markdown report alongside `workspace.yaml`; use `ws:report` to list them.

### [#wsoverview--consolidated-dashboard](#wsoverview--consolidated-dashboard)ws:overview — consolidated dashboard

Consolidated workspace overview, replacing the former `ws:dashboard`, `ws:status`, and `ws:graph`. Loads the manifest once and presents four sections:

1. **Manifest** — subproject count, consistency check.
2. **Graph** — dependency order with direct dependencies.
3. **Status** — branch, SHA, clean/uncommitted per member.
4. **Cascade** — downstream rebuild impact of components with uncommitted changes.

Use `-Dformat=dot` to output Graphviz DOT format instead of the text overview (delegates to `graph` rendering).

```
mvn ws:overview
mvn ws:overview -Dformat=dot
```

This is the right starting point for almost any workspace operation — run it first to see what’s there before mutating anything.

### [#wsgraph--dependency-graph](#wsgraph--dependency-graph)ws:graph — dependency graph

Print the workspace dependency graph. Displays the members in topological order with their direct dependencies. Optional DOT output for Graphviz rendering.

```
mvn ws:graph
mvn ws:graph -Dformat=dot | dot -Tsvg > workspace-graph.svg
```

### [#wsverify-convergence--transitive-dependency-convergence](#wsverify-convergence--transitive-dependency-convergence)ws:verify-convergence — transitive dependency convergence

Check transitive dependency convergence across the working set. Runs `mvn dependency:tree` for each member in topological order, then compares resolved versions of shared dependencies. Divergences (the same artifact resolving to different versions in different components) are reported in the terminal and written to a markdown report. Useful before a release to confirm the workspace is internally consistent.

```
mvn ws:verify-convergence
```

### [#wslint--preflight-hygiene-gate](#wslint--preflight-hygiene-gate)ws:lint — preflight hygiene gate

Surface workspace-hygiene preflight conditions as a standalone gate (ike-issues#217). Runs every preflight condition in **report-only** mode against the current workspace and emits a markdown summary. Always exits 0 — the goal is visibility, not gating.

Catches problems like typo’d `.mvn/jvm.config` comments, uncommitted state, and leaking SNAPSHOT properties before they propagate to git or Syncthing.

```
mvn ws:lint
```

### [#wsreport--open-per-goal-reports](#wsreport--open-per-goal-reports)ws:report — open per-goal reports

List and open the `ws꞉**.md**`** goal reports at the workspace root. Each `ws:`** goal writes its latest output to a per-goal file (e.g., `ws꞉overview.md`, `ws꞉release-draft.md`). This goal lists those reports newest-first and opens the workspace root in the default file manager so you can browse them.

```
mvn ws:report
```

### [#wsrelease-status--diagnose-in-flight-releases](#wsrelease-status--diagnose-in-flight-releases)ws:release-status — diagnose in-flight releases

Read-only diagnostic for any in-flight or partial workspace release. Walks every checked-out member of the working set, collects git artifacts that indicate an interrupted release (`release/`** branches and unpushed `v`** tags), and prints a punch list with one line per member. The footer recommends a next action — typically pointing at `IKE-RELEASE-RECOVERY.md` for the matching state.

Performs no mutations. Run this any time you suspect a release went sideways.

```
mvn ws:release-status
```

### [#wsrelease-rollback--roll-back-a-failed-release-mission](#wsrelease-rollback--roll-back-a-failed-release-mission)ws:release-rollback — roll back a failed release mission

Roll the working set back from a failed release mission (ike-issues#1010). For the root and every cloned member, the draft reports the release-cadence commits sitting unpushed on top of the branch, the local tags on them, and the commit a rollback would reset to. Pushed history is never touched; repositories with uncommitted changes, no upstream, or mission commits buried beneath later work are reported as refusals — and the publish is all-or-nothing over the refusal-free set.

```
mvn ws:release-rollback-draft
mvn ws:release-rollback-publish
```

### [#wscheck-branch--defensive-git-hook](#wscheck-branch--defensive-git-hook)ws:check-branch — defensive git hook

Defensive git hook — warns when a branch is created or switched outside the workspace tooling. Intended to be called from a `post-checkout` git hook:

```
#!/bin/sh
mvn -q ws:check-branch -- "$@"
```

In workspace mode, compares the current branch to the expected branch in `workspace.yaml` and warns on mismatch. Provides copy-pasteable undo commands. In bare mode (no `workspace.yaml`), silently exits — nothing to check. Never blocks; always exits 0.

## [#sync-goals](#sync-goals)Sync Goals

Daily git fan-out — pull, push, commit, and the combined `sync`. All operate in topological order across every member of the working set.

### [#wssync--pull--refresh-main--push](#wssync--pull--refresh-main--push)ws:sync — pull + refresh-main + push

Pull then push across the workspace — the everyday "sync" operation: bring down what teammates have committed, then push up what I have committed. Replaces the daily two-step of `ws:pull` followed by `ws:push`.

Between the pull and the push, this goal also refreshes local `main` from `origin/main` across the workspace via the same mechanism `ws:refresh-main` uses. This keeps local main coherent with the remote even on machines where Syncthing carries an out-of-band checkout.

A failed pull in any repository stops the sync after the pull half: main is not refreshed, and nothing is pushed. The push half stops at the first failed push (`-DfailFast`). Either way the goal fails, naming the repository, and `ws꞉sync.md` records what each half did.

```
mvn ws:sync
```

### [#wspull--git-pull-across-the-workspace](#wspull--git-pull-across-the-workspace)ws:pull — git pull across the workspace

Pull latest changes across the workspace. When the workspace root is itself a git repository (i.e. has a `.git` directory), it is pulled first so any changes to the root POM or `workspace.yaml` land before subproject operations run. Then each cloned subproject is pulled in topological order. Uninitialized components are skipped with a warning.

Each repository is pulled the least invasive way that takes its upstream’s commits in:

- **Up to date** — the upstream is already an ancestor of `HEAD`, however many local commits (merges included) are ahead: reported, not touched.
- **Behind only** — fast-forward.
- **Diverged** — rebase the local commits onto the upstream, with `--rebase-merges` when they include merge commits (a working-set root’s sibling landings), so merges are kept, never flattened.

A pull that stops on a conflict is aborted, so no repository is left mid-rebase; the report names it and the conflicting files, with the pull to run by hand.

Every repository is tried. When any pull failed (stopped and aborted, refused because the repository is mid-rebase or mid-merge, or a failed fetch) the goal then fails, naming each repository and why, after writing its report; a failed pull never ends `BUILD SUCCESS`. A repository with no upstream is reported, with the command that sets one, and does not fail the goal.

```
mvn ws:pull
```

### [#wspush--git-push-across-the-workspace](#wspush--git-push-across-the-workspace)ws:push — git push across the workspace

Push with a VCS-bridge catch-up preamble. When run from a workspace root, iterates every member of the working set in topological order and pushes each. When run from a single repository, operates on the current directory only.

Every repository is tried, so one refused push does not hold the others back. When any push failed (refused by the remote, a remote with no repository behind it, or a non-fast-forward) the goal then fails, naming each repository with git’s reason and the push to retry by hand, after writing its report. A failed push never ends `BUILD SUCCESS`, so a script that checks the exit code never takes it as pushed. With `-DfailFast` the goal stops at the first failure, and the report names the repositories it did not get to. A repository with no remote of the name pushed to is reported as local only, not failed.

```
mvn ws:push
mvn ws:push -DfailFast             # stop at the first failed push
```

### [#wscommit-draft--preview-a-workspace-wide-commit](#wscommit-draft--preview-a-workspace-wide-commit)ws:commit-draft — preview a workspace-wide commit

Read-only preview of what `ws:commit-publish` would commit. Scans every repository (workspace root plus each cloned subproject) and reports, per repo, the tracked-modified and untracked-not-ignored work that would be staged and committed. No catch-up, no `git add`, no commit, no push, and no `-Dmessage` required. The `.mvn/jvm.config` preflight lint still runs as a hard gate, since a hash-comment’d `jvm.config` would block the real commit.

```
mvn ws:commit-draft
```

### [#wscommit-publish--stage--commit-workspace-wide](#wscommit-publish--stage--commit-workspace-wide)ws:commit-publish — stage + commit workspace-wide

Commit with a VCS-bridge catch-up preamble. By default stages all tracked-modified and untracked-not-ignored files before committing — workspace-wide goals routinely create new files (scaffold writes, IDE settings cleanup, generated configs) and a staged-only default silently dropped them. Pass `-DstagedOnly` to commit only what is already in the index.

Each member’s commit line includes a count of modified vs. new files, with the new file paths listed inline so the developer can see what was pulled in without running `git status` after the fact:

```
  ✓ komet-ws — 7 modified, 1 new (.idea/kotlinc.xml)
```

```
mvn ws:commit-publish -Dmessage="fix: deploy-path bug"
mvn ws:commit-publish -Dmessage="..." -DstagedOnly
```

### [#wsrefresh-main--refresh-local-main-from-origin](#wsrefresh-main--refresh-local-main-from-origin)ws:refresh-main — refresh local main from origin

Refresh local `main` from `origin/main` across the workspace. For each member, fetches origin and reconciles local main with `origin/main`:

- Fast-forward when behind.
- Leave alone when purely ahead (unpushed work).
- Auto-resolve via merge when diverged. The merge stays local until pushed via `ws:push` or `ws:sync`.

Used internally by `ws:sync`, `ws:feature-start`, and `ws:feature-finish-*`. Available standalone for the case where you want to refresh main without pulling the members' branches.

```
mvn ws:refresh-main
```

## [#feature-flow-goals](#feature-flow-goals)Feature Flow Goals

Coordinated feature branches across the working set. The flow: `feature-start` → `update-feature` (as needed) → `feature-finish-{merge,squash}` or `feature-abandon`.

### [#wsfeature-start--coordinated-feature-branch](#wsfeature-start--coordinated-feature-branch)ws:feature-start — coordinated feature branch

Create a feature branch with a consistent name across the whole working set, optionally setting branch-qualified SNAPSHOT versions in each POM.

Before branching, the goal refreshes local `main` from `origin/main` so the new feature branch starts from current main rather than whatever stale state happens to be on the local machine. If the refresh would produce file conflicts, the goal hard-errors before any branch is created (ike-issues#284).

In workspace mode (workspace.yaml found):

1. Refreshes local main from origin/main.
2. Validates the working tree is clean.
3. Creates branch `feature/<name>` from the current HEAD.
4. If the member has a Maven version, sets a branch-qualified version (e.g., `1.2.0-my-feature-SNAPSHOT`).

The publish variant additionally runs `ws:align-publish` so the new feature branch starts from a consistent inter-subproject state.

```
mvn ws:feature-start-draft -Dfeature=my-feature       # preview
mvn ws:feature-start-publish -Dfeature=my-feature     # execute
```

### [#wsfeature-start-sibling--an-isolated-working-set-for-one-feature](#wsfeature-start-sibling--an-isolated-working-set-for-one-feature)ws:feature-start-sibling — an isolated working set for one feature

Create a **sibling working set**: a whole second copy of the workspace, `<parent>꞉<feature>` beside its parent (the separator is `꞉`, U+A789 — filesystem-legal where a plain colon is not), every member on branch `feature/<feature>`. The parent stays on its mainline; isolation comes from the directory boundary, so both can build, run, and be open in IDEs at the same time — or on different machines.

The wiring is the sibling model’s contract (ike-issues#992): each member’s `origin` is the **local parent member path, never GitHub**. The synced tree carries the files, and the sibling’s committed history travels between machines as git bundles beside its lease record (ike-issues#1216); the finish squashes into the sibling and fast-forwards the parent. A pre-push guard — in the IDE plugin and the Claude fence alike — refuses any push from a sibling to a non-local remote. The `.ike/parent-workspace` record ties the sibling to its parent and syncs with the tree, so a sibling started on one machine is finishable on another (git state materializes, and the history aligns, at the open gesture).

`-publish-verify` extends the creation with a reactor build of the new sibling before declaring it ready.

```
mvn ws:feature-start-sibling-draft -Dfeature=issue-42     # preview
mvn ws:feature-start-sibling-publish -Dfeature=issue-42   # create ike-komet-wsr꞉issue-42
```

### [#wssibling-list--inventory-the-siblings](#wssibling-list--inventory-the-siblings)ws:sibling-list — inventory the siblings

List every sibling of this workspace with the facts that matter for lifecycle decisions: real git state (husk-aware), origin wiring (local parent vs the legacy remote-remote shape awaiting repair), and **landed-ness** — whether the sibling’s work is contained in the parent, its tree matches the parent tip, or its only commits are goal-authored `ws:` bookkeeping.

```
mvn ws:sibling-list
```

### [#wssibling-remove--assessed-removal](#wssibling-remove--assessed-removal)ws:sibling-remove — assessed removal

Remove a sibling working set safely. The draft enumerates any unlanded work with remediation (finish it, or force-discard deliberately); the publish deletes the sibling directory sync-safely and garbage-collects its lease record and history bundles (`leases/<name>.bundles/`). This is the supported way to delete a sibling — never remove `.git` entries by hand inside the synced folder.

```
mvn ws:sibling-remove-draft -Dsibling=issue-42     # assess
mvn ws:sibling-remove-publish -Dsibling=issue-42   # remove + lease and bundle GC
```

### [#wsfeature-pr--one-review-pr-per-subproject-as-a-set](#wsfeature-pr--one-review-pr-per-subproject-as-a-set)ws:feature-pr — one review PR per subproject, as a set

A workspace feature routinely spans several repositories, and GitHub has no pull request that covers more than one. This goal opens one review PR per subproject carrying the feature branch and cross-links them, so a reviewer sees the whole change set rather than approving an incomplete picture. The draft previews the set; the publish opens it.

```
mvn ws:feature-pr-draft -Dfeature=my-feature
mvn ws:feature-pr-publish -Dfeature=my-feature
```

### [#wsfeature-track--adopt-an-existing-feature-branch](#wsfeature-track--adopt-an-existing-feature-branch)ws:feature-track — adopt an existing feature branch

Where `ws:feature-start` **creates** `feature/<name>` from the current tip, this goal checks out a branch that already exists — typically pushed from another clone or by another developer — in exactly the subprojects named by `-Daffected`, and aligns `workspace.yaml's `branch:` fields with the result.

```
mvn ws:feature-track-draft -Dfeature=my-feature -Daffected=komet,tinkar-core
mvn ws:feature-track-publish -Dfeature=my-feature -Daffected=komet,tinkar-core
```

### [#wsupdate-feature--incorporate-main-into-feature](#wsupdate-feature--incorporate-main-into-feature)ws:update-feature — incorporate main into feature

Update the current feature branch by incorporating changes from main. For long-lived feature branches, main may advance significantly. This goal brings the feature branch up to date, surfacing merge conflicts incrementally rather than at feature-finish time.

Uses merge (not rebase) to incorporate main — this preserves all commit hashes and is safe for branches shared via Syncthing or pushed to origin. Rebase is deliberately not supported.

Both variants refresh local main from `origin/main` first (workspace root included). The draft assesses behind/ahead counts and predicted conflicts against `origin/main` itself, so a stale local main can never report a feature as "up to date" while the real mainline has moved on (ike-issues#857).

```
mvn ws:update-feature-draft                       # preview vs origin/main
mvn ws:update-feature-publish                     # merge main into the feature
```

### [#wsfeature-finish-squash--squash-merge-back-to-main](#wsfeature-finish-squash--squash-merge-back-to-main)ws:feature-finish-squash — squash-merge back to main

Squash-merge a feature branch back to the target branch. **The default and recommended strategy for finishing features.** The feature branch’s full commit history is compressed into a single commit on the target branch. The feature branch is deleted after the finish because squash creates divergent history — continuing on the branch would cause conflicts — but only once the push phase below has confirmed the squashes are on origin.

Pass `-DkeepBranch=true` only if you understand that the branch can no longer be cleanly merged again.

Before squash-merging, refreshes local `main` from `origin/main` — subprojects **and the workspace root repo** — so the feature is not landed on top of stale main (ike-issues#284, #857). Draft assessments compare against `origin/main` itself, never a possibly-stale local ref. If the refresh would conflict, the goal hard-errors before touching any feature branch.

Landing is **two-phase** (ike-issues#858): after every member’s squash — and the workspace root’s merge plus its `workspace.yaml` reconciliation commit (#791) — a verified push phase pushes the target branch for every member and confirms each against origin. Feature branches (local **and** remote) are deleted only after every push is confirmed. `-Dpush` defaults to `true`; with `-Dpush=false` the squashes stay local and every feature branch is kept, because deletion is only permitted after a confirmed push — land them later with `ws:push`, then collect the branches with `ws:cleanup-publish`. A push failure likewise keeps all branches and names the stranded members with that same recovery.

In a sibling workspace (`<parent>꞉<feature>`), a fully confirmed finish also fast-forwards the parent workspace it was cut from — FF-only, best-effort, never touching parent WIP or diverged members; `-DsyncParent=false` opts out (ike-issues#934).

When to use Most features. Feature branch history is disposable. Target branch gets one clean commit.

```
mvn ws:feature-finish-squash-draft -Dfeature=done
mvn ws:feature-finish-squash-publish -Dfeature=done -Dmessage="Ship it"
mvn ws:feature-finish-squash-publish -Dfeature=done -Dpush=false        # stay local; branches kept
mvn ws:feature-finish-squash-publish -Dfeature=done -DsyncParent=false  # skip parent-workspace sync
mvn ws:feature-finish-squash-publish -Dfeature=done -DdeleteSibling     # sibling only: remove the working set after the finish
```

In a sibling, `-DdeleteSibling` removes the whole sibling working set after the finish lands — a receipt is written into the parent first, and the removal runs the same assessment as `ws:sibling-remove`.

Finish and release goals **confirm the working-set lease** before mutating (single writer per working set, ike-issues#1005), and a sibling finish takes a confirmed short-hold on the **parent’s** lease while it fast-forwards. A goal that reports the working set as leased to another machine is telling you to finish there — or to recall the lease deliberately from the IDE — not to retry.

### [#wsfeature-finish-merge--no-fast-forward-merge](#wsfeature-finish-merge--no-fast-forward-merge)ws:feature-finish-merge — no-fast-forward merge

No-fast-forward merge of a feature branch, preserving full history. Creates a merge commit on the target branch containing the complete feature branch history. The feature branch is **kept alive** by default because histories stay connected — the branch can continue to receive work and be merged again later.

Same `origin/main` refresh preamble (workspace root included) and the same two-phase contract as `feature-finish-squash`: a verified push phase with `-Dpush` defaulting to `true`, branch deletion gated on every confirmed push, and the FF-only sibling parent-workspace sync (ike-issues#284, #857, #858, #934).

When to use Long-lived feature branches that periodically merge intermediate work to the target branch. Use when you need traceability of individual feature commits on the target branch.

```
mvn ws:feature-finish-merge-draft -Dfeature=long-running
mvn ws:feature-finish-merge-publish -Dfeature=long-running
```

### [#wsfeature-abandon--discard-a-feature-branch](#wsfeature-abandon--discard-a-feature-branch)ws:feature-abandon — discard a feature branch

Abandon a feature branch across the whole working set. The draft variant previews what would be abandoned — which components, how many unmerged commits, what would be lost. The publish variant prompts for confirmation then executes the deletion.

Components are processed in **reverse** topological order (downstream first) to avoid transient dependency issues.

```
mvn ws:feature-abandon-draft                       # preview
mvn ws:feature-abandon-publish                     # with confirmation
mvn ws:feature-abandon-publish -Dforce=true        # skip confirmation
mvn ws:feature-abandon-publish -DdeleteRemote=true # also delete remote branches
```

### [#wsswitch--coordinated-branch-checkout](#wsswitch--coordinated-branch-checkout)ws:switch — coordinated branch checkout

Switch the whole working set to a different branch with optional auto-stash. Discovers all local feature branches across the working set and presents an interactive menu. The selected branch is checked out in every member that has it locally; members without the branch are skipped with a warning.

Pass `-Dbranch=<name>` to skip the interactive menu.

```
mvn ws:switch-draft                              # preview
mvn ws:switch-publish                            # interactive
mvn ws:switch-publish -Dbranch=feature/foo       # non-interactive
```

## [#alignment-goals](#alignment-goals)Alignment Goals

Goals that keep inter-subproject dependency declarations in step. The two-axis split (POM versions vs. git branches; ike-issues#200) puts daily-driver behavior in `align` and recovery behavior in `reconcile-branches`.

### [#wsalign--sync-inter-subproject-dependency-versions](#wsalign--sync-inter-subproject-dependency-versions)ws:align — sync inter-subproject dependency versions

Align inter-subproject dependency versions in POM files. For each member on disk, scans POM dependency declarations. When a dependency’s `groupId:artifactId` matches another workspace subproject, updates the version to match that subproject’s current POM version.

Daily-use, safe, idempotent. The draft variant writes the would-be changes to a report; the publish variant applies them.

The alignment logic lives in `AlignmentReconciler` and is shared with `ws:scaffold-publish` (when `-DupdateAlignment` is left at its default `true`), `ws:feature-start-publish`, `ws:checkpoint-publish`, and the per-member catch-up step inside `ws:release-publish`. `ws:align` stays as the standalone shortcut for the alignment-only case.

```
mvn ws:align-draft                              # preview
mvn ws:align-publish                            # apply
```

### [#wsreconcile-branches--recover-yamlgit-mismatch](#wsreconcile-branches--recover-yamlgit-mismatch)ws:reconcile-branches — recover yaml/git mismatch

Reconcile `workspace.yaml` branch fields against on-disk git state. Recovery / rare-use, separated from `ws:align` per ike-issues#200’s two-axis split. Each goal name describes its audience: `ws:align` is the safe daily POM convergence; `ws:reconcile-branches` is the recovery operation when the YAML’s recorded branch and the actual git checkout have drifted apart.

```
mvn ws:reconcile-branches-draft                # preview
mvn ws:reconcile-branches-publish              # apply
```

## [#release-goals](#release-goals)Release Goals

Coordinated multi-repo releases. The flow: `release-draft` → `release-publish` → `post-release`. `checkpoint-{draft,publish}` is the no-deploy variant: tag everything at HEAD without changing POM versions or pushing artifacts.

### [#wsrelease-draft--preview-a-coordinated-release](#wsrelease-draft--preview-a-coordinated-release)ws:release-draft — preview a coordinated release

Workspace-level release — releases all release-pending checked-out components (those with unreleased commits since their last tag, or cascaded as transitive downstream of one) in topological order. Scans for commits since each member’s last release tag. The release set is the union of:

- **source-changed** — members with unreleased commits.
- **cascade-pulled** — members whose upstream got released, even if they themselves had no commits.

The draft variant writes the planned actions to `ws꞉release-draft.md` and exits without changes.

```
mvn ws:release-draft
```

### [#wsrelease-publish--execute-the-reactor-pass-release-cycle](#wsrelease-publish--execute-the-reactor-pass-release-cycle)ws:release-publish — execute the reactor-pass release cycle

Execute one checkpoint-shaped release cycle of the working set (ike-issues#997): a **single version pass** de-qualifies every releasing member together (each on its own version line, every tracked reference moving to the referenced artifact’s release value), **one reactor build** verifies everything at release versions, `deploy` runs scoped to exactly the releasing set, an annotated release tag lands per releasing repository and the workspace root, the cycle’s `releases/release-<cycle>.yaml` record rides in the root’s tagged tree, the set post-bumps to its next development versions, and everything pushes. Members outside the release set are untouched — no increment, no tag, no deploy.

The release set is the changed members plus every member whose dependency pins change because of them; the workspace root releases once per cycle as the record’s anchor. Publication is working-set level: member repositories receive tags and Nexus artifacts; the release itself lives on the working-set repository.

A standalone repository (no `workspace.yaml`) still delegates to the single-repo `ike:release-publish` engine, which fits it.

#### [#release-tag-style](#release-tag-style)Release tag style

A working set tags its members the way those members already tag themselves, in both directions — the tags a cycle writes and the tags detection reads back as "the last release". IKE’s own repositories use `v`-prefixed tags (`v160`); the komet working set’s ikmdev members use bare version tags (`1.127.2`), so its root declares:

```
<properties>
    <ike.release.tagStyle>BARE</ike.release.tagStyle>
</properties>
```

Detection reads a repository’s real release history through this style, so a member whose upstream already released at `1.127.1` enters the cycle as "one release behind", not "never released". Tags that merely resemble releases — dated tags, hand-cut development tags, checkpoint tags — are excluded by pattern, not by glob alone.

`ws:release-status`, `ws:record-release-publish`, the checkpoint report and the GitHub Releases that `ws:release-publish` creates follow the same setting.

A member released alone, with `ike:release-publish` in its own repository, cannot see the working set’s setting. A member that is released that way declares the same property in its own root POM.

#### [#snapshot-test-data](#snapshot-test-data)SNAPSHOT test data

A release refuses any SNAPSHOT version property that the cycle does not itself resolve, in every module’s POM. A knowledge base that the tests load can be the exception: it may be built with the members being released, so it cannot release before them. The workspace root POM names such properties, separated by commas:

```
<properties>
    <ike.release.testDataProperties>my-kb.version</ike.release.testDataProperties>
</properties>
```

The declaration holds only while every use of the property is the version of a `test`-scoped dependency, or a `maven-dependency-plugin` execution bound to `generate-test-resources` or `process-test-resources`. Any other use keeps the release refused, and the message names it. Remove a property from the list once its knowledge base has a release.

```
mvn ws:release-publish                       # cycle label defaults to <root>-<version>
mvn ws:release-publish -Dcycle=my-cycle-1
mvn ws:release-publish -DskipCycleTests=true # verify without tests
```

### [#wspost-release--bump-to-next-development-version](#wspost-release--bump-to-next-development-version)ws:post-release — bump to next development version

Post-release version bump across the working set. After a release, this goal bumps every checked-out member’s POM version to the specified `nextVersion`, commits the change, pushes if a remote exists, then updates `workspace.yaml` to reflect the new development versions.

Components are processed in topological order so that upstream components bump before their downstreams.

```
mvn ws:post-release -DnextVersion=22-SNAPSHOT
```

### [#wsrelease-notes--milestone-derived-release-notes](#wsrelease-notes--milestone-derived-release-notes)ws:release-notes — milestone-derived release notes

Generate release notes from a GitHub milestone’s closed issues. Queries the GitHub REST API to find the named milestone, lists its closed issues, and categorizes them by label into Fixes, Enhancements, and Internal sections. Delegates to the same support class used by `ike:release` to auto-populate GitHub Release notes.

```
mvn ws:release-notes -Dmilestone="my-component v17"
```

### [#wsrecord-release--pin-a-released-member](#wsrecord-release--pin-a-released-member)ws:record-release — pin a released member

Record a member’s release in the working set (IKE-Network/ike-issues#973). After a member’s single-repo `ike:release-publish` succeeds, the publish variant writes — in one workspace-root commit — the member’s manifest transition to `state: tag-aligned, kind: release, tag: vN` with its `version:` field pinned at the released version, plus the member’s row (version, tag, sha, date) in `releases/release-<cycle>.yaml`.

The pin changes how the rest of the console treats the member: `ws:align` targets the pinned released version instead of the member’s post-bumped SNAPSHOT (#972), the scaffold field sync leaves the pinned `version:` alone, and the release cascade excludes the member entirely. The way back (tag-aligned → snapshot) is the #233 lattice’s `ws:promote`, deliberately deferred — a recorded working set stays pinned until that lands.

Without `-Dmember`, the draft lists un-recorded candidates (members whose tip `v*` tag is not yet reflected by a pin).

```
mvn ws:record-release-draft                              # list candidates
mvn ws:record-release-draft -Dmember=komet-bom           # preview
mvn ws:record-release-publish -Dmember=komet-bom -Dcycle=komet-wsr-1
```

### [#wscheckpoint--tag-without-releasing](#wscheckpoint--tag-without-releasing)ws:checkpoint — tag without releasing

Create a workspace checkpoint — tag every member at its current HEAD and record the snapshot in a YAML manifest. A checkpoint records the current state of the workspace for reproduction. **It is not a build or a release** — no POM version changes, no compilation, no deployment. TeamCity watches for checkpoint tags on the workspace repo and handles CI verification.

The publish variant runs `ws:align-publish` first so the checkpoint captures a consistent inter-subproject state, then builds the reactor and refuses to tag when the build fails.

```
mvn ws:checkpoint-draft -Dlabel=before-major-refactor
mvn ws:checkpoint-publish -Dlabel=before-major-refactor
```

In a single repository (a working set of one, no `workspace.yaml`) the same goals cut the same kind of checkpoint (ike-issues#1281): the checkpoint file under `checkpoints/` is committed, the tag `checkpoint/<branch>-<stamp>` lands on that commit, and branch and tag are pushed. The state recorded is the head before that commit. There is nothing to align and no manifest to re-pin; the build gate and the refusals — uncommitted modifications, a detached head — are the same.

## [#convergence-goals](#convergence-goals)Convergence Goals

The convergence pattern (ike-issues#393) collapses what used to be a half-dozen overlapping reconcilers (`ws:fix`, `ws:verify`, `ws:set-parent`, `ws:scaffold-upgrade`, the eager bits of `ws:align`) into a single routine workspace-state reconciler driven by the `ReconcilerRegistry`. The draft variant reports drift; the publish variant applies it. Both walk the same ordered registry of reconcilers — they read identical state and produce identical findings.

### [#wsscaffold-draft--drift-report](#wsscaffold-draft--drift-report)ws:scaffold-draft — drift report

Read-only convergence drift report. Walks the `ReconcilerRegistry` in declared order and asks each reconciler to surface drift between the workspace’s current state and its declared convention:

- **FieldNormalizationReconciler** — `workspace.yaml` denormalized fields (groupIds, version, parent name) match each subproject POM’s authoritative truth (folds the retired `ws:fix`). Also collapses pre-existing duplicate subproject field keys to last-wins — the `#387` safety net (`#399`).
- **WorkspaceVerifier** — manifest consistency, dependency reference resolution, cycle detection, valid subproject types, subproject git state, Syncthing health, environment presence (folds the retired `ws:verify`).
- **ParentCascadeReconciler** — aggregator parent version matches the scaffold manifest’s `foundation:` pin across the root POM and every cloned subproject (folds the retired `ws:set-parent`).
- **ScaffoldConventionReconciler** — gitignore blocks, git hooks, `.mvn/maven.config`, IDE settings against the scaffold manifest’s template files (folds the retired `ws:scaffold-upgrade`).
- **AlignmentReconciler** — inter-subproject dependency versions point at the workspace’s actual subproject versions (shares logic with `ws:align`, which stays as a standalone shortcut for the alignment-only case).

Writes the drift to `ws꞉scaffold-draft.md`; makes no on-disk changes. Pair with `ws:scaffold-publish` to apply.

```
mvn ws:scaffold-draft
```

### [#wsscaffold-publish--apply-convergence-drift](#wsscaffold-publish--apply-convergence-drift)ws:scaffold-publish — apply convergence drift

Apply the drift reported by `ws:scaffold-draft`. Drives the same `ReconcilerRegistry`, but each reconciler is asked to **apply** rather than report. This is the routine workspace-state reconciler — the one to run after any state-changing operation to converge the workspace back to its declared convention.

By default `ws:scaffold-publish` engages every reconciler. Each can be individually opted out via `-D…​=false` flags when you need to narrow the scope (e.g., apply field normalization without bumping the parent version):

| Property | Default | Effect |
| --- | --- | --- |
| `-DupdateFields=false` | `true` | Skip FieldNormalizationReconciler — do not sync denormalized `workspace.yaml` fields against POM truth. |
| `-DupdateParent=false` | `true` | Skip ParentCascadeReconciler — do not cascade the aggregator parent version. |
| `-DparentVersion=<v>` | *(scaffold manifest pin)* | Pin the parent cascade to a specific non-current version (reproducibility testing against an older `ike-parent`, partial-cycle rollback, etc.). Replaces the retired `ws:set-parent` workflow. |
| `-DupdateScaffold=false` | `true` | Skip ScaffoldConventionReconciler — leave gitignore, hooks, `.mvn/maven.config`, IDE settings alone. |
| `-DupdateAlignment=false` | `true` | Skip AlignmentReconciler — do not sync inter-subproject dependency versions. |

The AlignmentReconciler is also invoked from `ws:align-publish` (standalone alignment-only shortcut), `ws:feature-start-publish`, `ws:checkpoint-publish`, and the per-member catch-up step inside `ws:release-publish`. Logic is shared; entry points differ.

```
mvn ws:scaffold-publish
mvn ws:scaffold-publish -DparentVersion=21
mvn ws:scaffold-publish -DupdateScaffold=false
mvn ws:scaffold-publish -DupdateFields=false -DupdateParent=false  # alignment-only
```

## [#cleanup-goals](#cleanup-goals)Cleanup Goals

### [#wscleanup-draft--list-finished-feature-branches](#wscleanup-draft--list-finished-feature-branches)ws:cleanup-draft — list finished feature branches

Scan the whole working set — every subproject **and the workspace root repo** — for finished feature branches and report them. Each `feature/*` branch is classified three ways (ike-issues#946):

- **merged** — an ancestor of the target (no-ff merges);
- **squash-merged** — not an ancestor, but its tip’s tree equals a recent target commit’s tree: the content landed via the recommended `feature-finish-squash` strategy, which ancestry classification can never see;
- **active** — genuinely unmerged work.

Classification runs against `origin/<targetBranch>` after a fetch — the same source-of-truth doctrine as the feature-lifecycle goals (#857) — so a finish landed from another machine is recognized, and deleting the matching remote branches is provably safe. Read-only; the publish variant does the deletion.

```
mvn ws:cleanup-draft                           # list (default target=main)
mvn ws:cleanup-draft -DtargetBranch=develop    # check against develop
```

### [#wscleanup-publish--delete-finished-branches](#wscleanup-publish--delete-finished-branches)ws:cleanup-publish — delete finished branches

Execute workspace cleanup — delete the merged **and** squash-merged feature branches, local and remote (remote deletion soft-fails when branch protection forbids it). This is the sanctioned collection path after a `-Dpush=false` or push-interrupted feature-finish left branches in place.

```
mvn ws:cleanup-publish
```

## [#see-also](#see-also)See also

- [Workspace Lifecycle](workspace-lifecycle.html) — narrative tour showing how the goals connect across a typical day, week, and release.
- [Workspace Getting Started](../workspace-getting-started.html) — hands-on first-time setup walkthrough.
- [Workspace Plugin Home](index.html) — module overview.
- `ws:help` — runtime help generated from the `WsGoal` enum (single source of truth; never drifts from the actual plugin).
