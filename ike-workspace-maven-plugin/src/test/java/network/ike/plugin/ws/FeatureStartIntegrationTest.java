package network.ike.plugin.ws;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * Integration tests for {@link FeatureStartDraftMojo} using real temp workspaces.
 *
 * <p>Each test creates a fresh workspace via {@link TestWorkspaceHelper},
 * configures the Mojo fields directly (package-private access), and
 * verifies git branch and POM version state after execution.
 */
class FeatureStartIntegrationTest {

    @TempDir
    Path tempDir;

    private TestWorkspaceHelper helper;

    @BeforeEach
    void setUp() throws Exception {
        helper = new TestWorkspaceHelper(tempDir);
        helper.buildWorkspace();
    }

    @Test
    void featureStart_dryRun_noChanges() throws Exception {
        // Record initial state
        String libABranch = execCapture(tempDir.resolve("lib-a"), "git", "rev-parse", "--abbrev-ref", "HEAD");
        String libBBranch = execCapture(tempDir.resolve("lib-b"), "git", "rev-parse", "--abbrev-ref", "HEAD");
        String appCBranch = execCapture(tempDir.resolve("app-c"), "git", "rev-parse", "--abbrev-ref", "HEAD");

        FeatureStartDraftMojo mojo = TestLog.createMojo(FeatureStartDraftMojo.class);
        mojo.manifest = helper.workspaceYaml().toFile();
        mojo.feature = "test-feature";
        mojo.publish = false;

        mojo.execute();

        // Verify no branches were created — all still on original branch
        assertThat(execCapture(tempDir.resolve("lib-a"), "git", "rev-parse", "--abbrev-ref", "HEAD"))
                .isEqualTo(libABranch);
        assertThat(execCapture(tempDir.resolve("lib-b"), "git", "rev-parse", "--abbrev-ref", "HEAD"))
                .isEqualTo(libBBranch);
        assertThat(execCapture(tempDir.resolve("app-c"), "git", "rev-parse", "--abbrev-ref", "HEAD"))
                .isEqualTo(appCBranch);

        // Verify no feature branch exists in any component
        for (String name : new String[]{"lib-a", "lib-b", "app-c"}) {
            String branches = execCapture(tempDir.resolve(name), "git", "branch");
            assertThat(branches).doesNotContain("feature/test-feature");
        }
    }

    @Test
    void featureStart_draft_reportUsesFutureTense() throws Exception {
        FeatureStartDraftMojo mojo = TestLog.createMojo(FeatureStartDraftMojo.class);
        mojo.manifest = helper.workspaceYaml().toFile();
        mojo.feature = "tense-check";
        mojo.publish = false; // draft

        WorkspaceReportSpec spec = mojo.runGoal();

        // Draft describes the action in the future tense, never as done
        // (#569): both the count paragraph and the per-row status read
        // "would …", not "branched"/"created".
        assertThat(spec.content())
                .contains("would be branched")
                .contains("would create");
    }

    @Test
    void featureStart_createsBranchesAndQualifiesVersion() throws Exception {
        FeatureStartDraftMojo mojo = TestLog.createMojo(FeatureStartDraftMojo.class);
        mojo.manifest = helper.workspaceYaml().toFile();
        mojo.feature = "my-feature";
        mojo.publish = true;

        mojo.execute();

        // Verify each component is on the feature branch
        for (String name : new String[]{"lib-a", "lib-b", "app-c"}) {
            String branch = execCapture(tempDir.resolve(name),
                    "git", "rev-parse", "--abbrev-ref", "HEAD");
            assertThat(branch).isEqualTo("feature/my-feature");
        }

        // Verify POM versions contain the feature qualifier
        for (String name : new String[]{"lib-a", "lib-b", "app-c"}) {
            String pomContent = Files.readString(
                    tempDir.resolve(name).resolve("pom.xml"), StandardCharsets.UTF_8);
            assertThat(pomContent).contains("my-feature");
            assertThat(pomContent).contains("SNAPSHOT");
        }
    }

    @Test
    void featureStart_qualifiesVersionWhenAlreadyOnBranch() throws Exception {
        // Reproduce the pre-existing-branch scenario (ike-issues#720): a subproject
        // is already on the feature branch but its POM still carries the base
        // version (the branch was created outside feature-start). feature-start
        // must self-heal — qualify the version rather than skip it.
        Path libA = tempDir.resolve("lib-a");
        String before = Files.readString(
                libA.resolve("pom.xml"), StandardCharsets.UTF_8);
        assertThat(before).doesNotContain("repair-target");
        execCapture(libA, "git", "checkout", "-b", "feature/repair-target");

        FeatureStartDraftMojo mojo = TestLog.createMojo(FeatureStartDraftMojo.class);
        mojo.manifest = helper.workspaceYaml().toFile();
        mojo.feature = "repair-target";
        mojo.publish = true;
        mojo.execute();

        // Still on the branch, and its version is now branch-qualified.
        assertThat(execCapture(libA, "git", "rev-parse", "--abbrev-ref", "HEAD"))
                .isEqualTo("feature/repair-target");
        String after = Files.readString(
                libA.resolve("pom.xml"), StandardCharsets.UTF_8);
        assertThat(after).contains("repair-target");
        assertThat(after).contains("SNAPSHOT");
    }

    @Test
    void featureStart_draftReport_includesAggregatorRow_withRootVersion()
            throws Exception {
        // The working-set report table lists one row per member — the
        // aggregator (workspace root) included (#766/#767, epic #764). The
        // sibling fixture is the one with a workspace-root pom (1-SNAPSHOT) for
        // the aggregator row to read, so the staleness a subproject-only table
        // hid (#763) is visible in the report.
        Path primary = new TestWorkspaceHelper(tempDir).buildSiblingScenario();

        FeatureStartDraftMojo mojo = TestLog.createMojo(FeatureStartDraftMojo.class);
        mojo.manifest = primary.resolve("workspace.yaml").toFile();
        mojo.feature = "agg-report";
        mojo.publish = false; // draft

        WorkspaceReportSpec spec = mojo.runGoal();
        String report = spec.content();

        // The working-set table headers are present.
        assertThat(report)
                .contains("Member").contains("Kind").contains("Effect");
        // The aggregator is a row, labeled — not just the subprojects.
        assertThat(report)
                .contains("primary").contains("aggregator");
        // Its version is read the same way as a subproject's — the #763 fix
        // surfaces the root version (here still 1-SNAPSHOT) and a planned
        // qualify effect.
        assertThat(report)
                .contains("1-SNAPSHOT")
                .contains("would qualify")
                .contains("1-agg-report-SNAPSHOT");
        // Subprojects remain rows too.
        assertThat(report)
                .contains("lib-a").contains("subproject");
    }

    @Test
    void featureStart_publishReport_showsQualifiedAggregatorRootVersion()
            throws Exception {
        // After a publish run the aggregator row reports the APPLIED effect:
        // the workspace root's pom is branch-qualified, and the report shows
        // the qualified version on the aggregator row (the #763 fix, applied).
        Path primary = new TestWorkspaceHelper(tempDir).buildSiblingScenario();

        FeatureStartDraftMojo mojo = TestLog.createMojo(FeatureStartDraftMojo.class);
        mojo.manifest = primary.resolve("workspace.yaml").toFile();
        mojo.feature = "agg-applied";
        mojo.publish = true;
        mojo.execute();

        String report = readReport(primary, "feature-start");

        assertThat(report)
                .contains("Member").contains("aggregator").contains("Effect");
        // The aggregator row carries the qualified root version, proving the
        // root was branch-qualified and reported alongside the subprojects.
        assertThat(report).contains("1-agg-applied-SNAPSHOT");
    }

    @Test
    void featureStart_qualifiesAggregatorPomVersion() throws Exception {
        // feature-start branches the workspace ROOT, so it must branch-qualify the
        // aggregator's own pom too (ike-issues#721). buildSiblingScenario is the
        // fixture with a workspace-root pom+git for branchWorkspaceRepo to act on.
        Path primary = new TestWorkspaceHelper(tempDir).buildSiblingScenario();

        FeatureStartDraftMojo mojo = TestLog.createMojo(FeatureStartDraftMojo.class);
        mojo.manifest = primary.resolve("workspace.yaml").toFile();
        mojo.feature = "agg-test";
        mojo.publish = true;
        mojo.execute();

        // The workspace root is on the branch AND its aggregator pom is qualified.
        assertThat(execCapture(primary, "git", "rev-parse", "--abbrev-ref", "HEAD"))
                .isEqualTo("feature/agg-test");
        String rootPom = Files.readString(
                primary.resolve("pom.xml"), StandardCharsets.UTF_8);
        assertThat(rootPom).contains("1-agg-test-SNAPSHOT");
    }

    @Test
    void featureStart_skipVersion_branchOnlyNoVersionChange() throws Exception {
        // Record original POM versions
        String libAPom = Files.readString(
                tempDir.resolve("lib-a").resolve("pom.xml"), StandardCharsets.UTF_8);
        String libBPom = Files.readString(
                tempDir.resolve("lib-b").resolve("pom.xml"), StandardCharsets.UTF_8);
        String appCPom = Files.readString(
                tempDir.resolve("app-c").resolve("pom.xml"), StandardCharsets.UTF_8);

        FeatureStartDraftMojo mojo = TestLog.createMojo(FeatureStartDraftMojo.class);
        mojo.manifest = helper.workspaceYaml().toFile();
        mojo.feature = "skip-test";
        mojo.skipVersion = true;
        mojo.publish = true;

        mojo.execute();

        // Verify branches created
        for (String name : new String[]{"lib-a", "lib-b", "app-c"}) {
            String branch = execCapture(tempDir.resolve(name),
                    "git", "rev-parse", "--abbrev-ref", "HEAD");
            assertThat(branch).isEqualTo("feature/skip-test");
        }

        // Verify POM versions unchanged
        assertThat(Files.readString(tempDir.resolve("lib-a").resolve("pom.xml"),
                StandardCharsets.UTF_8)).isEqualTo(libAPom);
        assertThat(Files.readString(tempDir.resolve("lib-b").resolve("pom.xml"),
                StandardCharsets.UTF_8)).isEqualTo(libBPom);
        assertThat(Files.readString(tempDir.resolve("app-c").resolve("pom.xml"),
                StandardCharsets.UTF_8)).isEqualTo(appCPom);
    }

    /**
     * Rewrites lib-a as a reactor with two subprojects — sub-core, and
     * sub-integration, which depends on sub-core by its literal groupId
     * {@code com.test} — all at {@code modelVersion}, and commits it.
     *
     * @param modelVersion    the model version of every POM, e.g. "4.1.0"
     * @param rootManagement  a {@code <dependencyManagement>} block for the
     *                        root POM, or empty
     * @param dependencyVersion the version sub-integration declares on
     *                        sub-core, e.g. "1.0.0-SNAPSHOT"
     * @return sub-integration's directory
     */
    private Path writeLibAReactor(String modelVersion, String rootManagement,
                                  String dependencyVersion) throws Exception {
        return writeLibAReactor(modelVersion, rootManagement, "com.test", null,
                dependencyVersion);
    }

    /**
     * Rewrites lib-a as a reactor with two subprojects — sub-core, and
     * sub-integration, which depends on sub-core — all at
     * {@code modelVersion}, and commits it.
     *
     * @param modelVersion      the model version of every POM, e.g. "4.1.0"
     * @param rootManagement    a {@code <dependencyManagement>} block for the
     *                          root POM, or empty
     * @param dependencyGroupId the groupId sub-integration writes on its
     *                          sub-core dependency, or null to write none
     * @param coreGroupId       sub-core's own groupId, or null to inherit
     *                          {@code com.test} from lib-a
     * @param dependencyVersion the version sub-integration declares on
     *                          sub-core, e.g. "1.0.0-SNAPSHOT"
     * @return sub-integration's directory
     */
    private Path writeLibAReactor(String modelVersion, String rootManagement,
                                  String dependencyGroupId, String coreGroupId,
                                  String dependencyVersion) throws Exception {
        Path libA = tempDir.resolve("lib-a");
        String namespace = "http://maven.apache.org/POM/" + modelVersion;
        Files.writeString(libA.resolve("pom.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="%s">
                    <modelVersion>%s</modelVersion>
                    <groupId>com.test</groupId>
                    <artifactId>lib-a</artifactId>
                    <version>1.0.0-SNAPSHOT</version>
                    <packaging>pom</packaging>
                    <subprojects>
                        <subproject>sub-core</subproject>
                        <subproject>sub-integration</subproject>
                    </subprojects>
                %s
                </project>
                """.formatted(namespace, modelVersion, rootManagement), StandardCharsets.UTF_8);

        Path subCore = libA.resolve("sub-core");
        Files.createDirectories(subCore);
        Files.writeString(subCore.resolve("pom.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="%s">
                    <modelVersion>%s</modelVersion>
                    <parent>
                        <groupId>com.test</groupId>
                        <artifactId>lib-a</artifactId>
                        <version>1.0.0-SNAPSHOT</version>
                    </parent>
                    %s<artifactId>sub-core</artifactId>
                </project>
                """.formatted(namespace, modelVersion,
                        coreGroupId == null ? "" : "<groupId>" + coreGroupId + "</groupId>"),
                StandardCharsets.UTF_8);

        Path subInteg = libA.resolve("sub-integration");
        Files.createDirectories(subInteg);
        Files.writeString(subInteg.resolve("pom.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="%s">
                    <modelVersion>%s</modelVersion>
                    <parent>
                        <groupId>com.test</groupId>
                        <artifactId>lib-a</artifactId>
                        <version>1.0.0-SNAPSHOT</version>
                    </parent>
                    <artifactId>sub-integration</artifactId>
                    <dependencies>
                        <dependency>
                            %s<artifactId>sub-core</artifactId>
                            <version>%s</version>
                            <scope>test</scope>
                        </dependency>
                    </dependencies>
                </project>
                """.formatted(namespace, modelVersion,
                        dependencyGroupId == null ? "" : "<groupId>" + dependencyGroupId + "</groupId>",
                        dependencyVersion), StandardCharsets.UTF_8);

        exec(libA, "git", "add", ".");
        exec(libA, "git", "commit", "-m", "Add submodules with an intra-reactor dependency");
        return subInteg;
    }

    private void startFeature(String feature) throws Exception {
        FeatureStartDraftMojo mojo = TestLog.createMojo(FeatureStartDraftMojo.class);
        mojo.manifest = helper.workspaceYaml().toFile();
        mojo.feature = feature;
        mojo.publish = true;
        mojo.execute();
    }

    @Test
    void featureStart_removesIntraReactorPins() throws Exception {
        // 4.1.0: Maven 4 infers the reactor version, so the literal pin is redundant.
        Path subInteg = writeLibAReactor("4.1.0", "", "1.0.0-SNAPSHOT");

        startFeature("pin-test");

        String integPom = Files.readString(subInteg.resolve("pom.xml"), StandardCharsets.UTF_8);
        assertThat(integPom).contains("<artifactId>sub-core</artifactId>");
        // No <version> left on the sub-core dependency (the parent's <version> comes before it)
        assertThat(integPom.substring(integPom.indexOf("<artifactId>sub-core</artifactId>")))
                .doesNotContain("<version>");
        // The dependency should still exist, just without explicit version
        assertThat(integPom).contains("<scope>test</scope>");
    }

    @Test
    void featureStart_removesPropertyBasedIntraReactorPins() throws Exception {
        // Same scenario but pin uses ${project.version} instead of literal
        Path subInteg = writeLibAReactor("4.1.0", "", "${project.version}");

        startFeature("prop-pin-test");

        // ${project.version} pin should also be removed from the dependency,
        // but the parent block's <version> is unrelated and stays.
        String integPom = Files.readString(subInteg.resolve("pom.xml"), StandardCharsets.UTF_8);
        assertThat(integPom).contains("<artifactId>sub-core</artifactId>");
        assertThat(integPom).doesNotContain("${project.version}");
        // dependency itself preserved
        assertThat(integPom).contains("<scope>test</scope>");
    }

    @Test
    void featureStart_keepsIntraReactorVersionsInModel400Poms() throws Exception {
        // 4.0.0: Maven 4 does not infer reactor versions, so the version is the
        // only declaration; removing it breaks plain Maven (IKE-Network/ike-issues#1137).
        Path subInteg = writeLibAReactor("4.0.0", "", "${project.version}");

        startFeature("model-400-test");

        // The parent version is qualified as usual; the dependency keeps its version.
        String integPom = Files.readString(subInteg.resolve("pom.xml"), StandardCharsets.UTF_8);
        assertThat(integPom.substring(integPom.indexOf("<artifactId>sub-core</artifactId>")))
                .contains("<version>${project.version}</version>");
    }

    @Test
    void featureStart_keepsDependencyManagementVersions() throws Exception {
        // A managed version is a declaration, read by whatever imports or
        // inherits the POM — never a pin, even at 4.1.0 (IKE-Network/ike-issues#1137).
        String management = """
                    <dependencyManagement>
                        <dependencies>
                            <dependency>
                                <groupId>com.test</groupId>
                                <artifactId>sub-core</artifactId>
                                <version>${project.version}</version>
                            </dependency>
                        </dependencies>
                    </dependencyManagement>""";
        writeLibAReactor("4.1.0", management, "${project.version}");

        startFeature("managed-test");

        String rootPom = Files.readString(tempDir.resolve("lib-a").resolve("pom.xml"), StandardCharsets.UTF_8);
        String managed = rootPom.substring(rootPom.indexOf("<dependencyManagement>"),
                rootPom.indexOf("</dependencyManagement>"));
        assertThat(managed).contains("<artifactId>sub-core</artifactId>")
                .contains("<version>${project.version}</version>");
    }

    // Maven 4 infers a reactor module's version only from the groupId as
    // written, before interpolation. Checked with Maven 4.0.0-rc-7 on a
    // two-module 4.1.0 reactor: a literal groupId (the module's own, also
    // when it differs from the root's) builds without a version;
    // ${project.groupId}, ${project.parent.groupId} and a literal of another
    // group stop with 'dependencies.dependency.version' ... is missing
    // (IKE-Network/ike-issues#1137: tinkar-core's importer-loinc, twice).

    @Test
    void classifyDependency_removesOnlyWhatMaven4Infers() {
        Map<String, Set<String>> modules = Map.of(
                "lib-a", Set.of("com.test"),
                "sub-core", Set.of("com.test"));

        assertThat(FeatureStartSupport.classifyDependency("com.test", "sub-core", modules))
                .as("literal groupId of the module")
                .isEqualTo(FeatureStartSupport.ReactorDependency.PIN);
        assertThat(FeatureStartSupport.classifyDependency("${project.groupId}", "sub-core", modules))
                .as("groupId written as a property")
                .isEqualTo(FeatureStartSupport.ReactorDependency.PROPERTY_GROUP);
        assertThat(FeatureStartSupport.classifyDependency("${project.parent.groupId}", "sub-core", modules))
                .as("parent groupId written as a property")
                .isEqualTo(FeatureStartSupport.ReactorDependency.PROPERTY_GROUP);
        assertThat(FeatureStartSupport.classifyDependency("org.other", "sub-core", modules))
                .as("the same artifactId in another group")
                .isEqualTo(FeatureStartSupport.ReactorDependency.EXTERNAL);
        assertThat(FeatureStartSupport.classifyDependency(null, "sub-core", modules))
                .as("no groupId written")
                .isEqualTo(FeatureStartSupport.ReactorDependency.NO_GROUP);
        assertThat(FeatureStartSupport.classifyDependency("com.test", "junit", modules))
                .as("not a reactor artifactId")
                .isEqualTo(FeatureStartSupport.ReactorDependency.EXTERNAL);
    }

    @Test
    void featureStart_keepsVersionWhenGroupIdIsAProperty() throws Exception {
        Path subInteg = writeLibAReactor("4.1.0", "", "${project.groupId}", null,
                "${project.version}");

        startFeature("property-group-test");

        assertThat(subCoreDependency(subInteg))
                .contains("<groupId>${project.groupId}</groupId>")
                .contains("<version>${project.version}</version>");
    }

    @Test
    void featureStart_keepsVersionOfSameArtifactIdInAnotherGroup() throws Exception {
        // org.other:sub-core is another artifact, not the reactor's com.test:sub-core.
        Path subInteg = writeLibAReactor("4.1.0", "", "org.other", null, "2.0");

        startFeature("other-group-test");

        assertThat(subCoreDependency(subInteg)).contains("<version>2.0</version>");
    }

    @Test
    void featureStart_removesPinNamingModuleByItsOwnLiteralGroupId() throws Exception {
        // sub-core declares a groupId of its own; Maven 4 infers the version
        // under that groupId, not the root's.
        Path subInteg = writeLibAReactor("4.1.0", "", "com.test.core", "com.test.core",
                "1.0.0-SNAPSHOT");

        startFeature("own-group-test");

        assertThat(subCoreDependency(subInteg)).doesNotContain("<version>");
    }

    @Test
    void featureStart_keepsVersionWhenNoGroupIdIsWritten() throws Exception {
        Path subInteg = writeLibAReactor("4.1.0", "", null, null, "${project.version}");

        startFeature("no-group-test");

        assertThat(subCoreDependency(subInteg)).contains("<version>${project.version}</version>");
    }

    @Test
    void intraReactorPins_draftAndPublishSayWhyAPropertyGroupVersionIsKept() throws Exception {
        writeLibAReactor("4.1.0", "", "${project.groupId}", null, "${project.version}");
        Path libA = tempDir.resolve("lib-a");
        String headBefore = execCapture(libA, "git", "rev-parse", "HEAD");
        List<String> lines = new ArrayList<>();
        FeatureStartSupport support = new FeatureStartSupport(new TestLog() {
            @Override
            public void info(CharSequence message) {
                lines.add(message.toString());
            }
        });

        support.removeIntraReactorPins(tempDir.toFile(), List.of("lib-a"), false);
        support.removeIntraReactorPins(tempDir.toFile(), List.of("lib-a"), true);

        assertThat(lines)
                .filteredOn(line -> line.contains("sub-core ${project.version} is kept"))
                .as("one line from the draft, one from the publish")
                .hasSize(2)
                .allSatisfy(line -> assertThat(line)
                        .contains("lib-a/sub-integration/pom.xml")
                        .contains("its groupId ${project.groupId} is not literal"));
        assertThat(lines).noneMatch(line -> line.contains("removed intra-reactor pin")
                || line.contains("would be removed"));
        assertThat(execCapture(libA, "git", "rev-parse", "HEAD"))
                .as("nothing to commit")
                .isEqualTo(headBefore);
    }

    /** The sub-core dependency entry in sub-integration's POM, from its artifactId on. */
    private static String subCoreDependency(Path subInteg) throws Exception {
        String integPom = Files.readString(subInteg.resolve("pom.xml"), StandardCharsets.UTF_8);
        int start = integPom.lastIndexOf("<dependency>", integPom.indexOf("<artifactId>sub-core</artifactId>"));
        return integPom.substring(start, integPom.indexOf("</dependency>", start));
    }

    // ── --affected subset (IKE-Network/ike-issues#499) ───────────────

    @Test
    void affected_subset_branches_only_the_listed_components()
            throws Exception {
        FeatureStartDraftMojo mojo = TestLog.createMojo(
                FeatureStartDraftMojo.class);
        mojo.manifest = helper.workspaceYaml().toFile();
        mojo.feature = "scoped-feature";
        mojo.publish = true;
        mojo.affected = "lib-a,lib-b";

        mojo.execute();

        // lib-a and lib-b on the feature branch.
        assertThat(execCapture(tempDir.resolve("lib-a"),
                "git", "rev-parse", "--abbrev-ref", "HEAD"))
                .isEqualTo("feature/scoped-feature");
        assertThat(execCapture(tempDir.resolve("lib-b"),
                "git", "rev-parse", "--abbrev-ref", "HEAD"))
                .isEqualTo("feature/scoped-feature");

        // app-c stays on its original branch — not in the affected set.
        assertThat(execCapture(tempDir.resolve("app-c"),
                "git", "rev-parse", "--abbrev-ref", "HEAD"))
                .isNotEqualTo("feature/scoped-feature");

        // app-c's POM is also untouched: no branch-qualified version.
        String appCPom = Files.readString(
                tempDir.resolve("app-c").resolve("pom.xml"),
                StandardCharsets.UTF_8);
        assertThat(appCPom).doesNotContain("scoped-feature");
    }

    @Test
    void affected_subset_with_single_component_branches_only_that_one()
            throws Exception {
        FeatureStartDraftMojo mojo = TestLog.createMojo(
                FeatureStartDraftMojo.class);
        mojo.manifest = helper.workspaceYaml().toFile();
        mojo.feature = "single";
        mojo.publish = true;
        mojo.affected = "lib-a";

        mojo.execute();

        assertThat(execCapture(tempDir.resolve("lib-a"),
                "git", "rev-parse", "--abbrev-ref", "HEAD"))
                .isEqualTo("feature/single");
        assertThat(execCapture(tempDir.resolve("lib-b"),
                "git", "rev-parse", "--abbrev-ref", "HEAD"))
                .isNotEqualTo("feature/single");
        assertThat(execCapture(tempDir.resolve("app-c"),
                "git", "rev-parse", "--abbrev-ref", "HEAD"))
                .isNotEqualTo("feature/single");
    }

    @Test
    void affected_subset_handles_whitespace_and_trailing_commas()
            throws Exception {
        // Operators may pass the parameter via a comma-separated build
        // arg that has stray whitespace or an accidental trailing
        // separator; tolerating those keeps shell-style invocations
        // ergonomic.
        FeatureStartDraftMojo mojo = TestLog.createMojo(
                FeatureStartDraftMojo.class);
        mojo.manifest = helper.workspaceYaml().toFile();
        mojo.feature = "punctuation";
        mojo.publish = true;
        mojo.affected = " lib-a , lib-b ,";

        mojo.execute();

        assertThat(execCapture(tempDir.resolve("lib-a"),
                "git", "rev-parse", "--abbrev-ref", "HEAD"))
                .isEqualTo("feature/punctuation");
        assertThat(execCapture(tempDir.resolve("lib-b"),
                "git", "rev-parse", "--abbrev-ref", "HEAD"))
                .isEqualTo("feature/punctuation");
    }

    @Test
    void affected_subset_rejects_unknown_subproject_names()
            throws Exception {
        FeatureStartDraftMojo mojo = TestLog.createMojo(
                FeatureStartDraftMojo.class);
        mojo.manifest = helper.workspaceYaml().toFile();
        mojo.feature = "should-fail";
        mojo.publish = true;
        mojo.affected = "lib-a,no-such-thing";

        assertThatCode(mojo::execute)
                .hasMessageContaining("no-such-thing")
                .hasMessageContaining("Unknown subproject");

        // And nothing got branched — the goal failed before touching
        // any working tree.
        for (String name : new String[]{"lib-a", "lib-b", "app-c"}) {
            assertThat(execCapture(tempDir.resolve(name),
                    "git", "rev-parse", "--abbrev-ref", "HEAD"))
                    .isNotEqualTo("feature/should-fail");
        }
    }

    @Test
    void affected_subset_blank_falls_back_to_full_workspace()
            throws Exception {
        // Empty / blank --affected is treated the same as omitting it
        // — full-workspace branching, matching the historical behaviour.
        FeatureStartDraftMojo mojo = TestLog.createMojo(
                FeatureStartDraftMojo.class);
        mojo.manifest = helper.workspaceYaml().toFile();
        mojo.feature = "full";
        mojo.publish = true;
        mojo.affected = "   ";

        mojo.execute();

        for (String name : new String[]{"lib-a", "lib-b", "app-c"}) {
            assertThat(execCapture(tempDir.resolve(name),
                    "git", "rev-parse", "--abbrev-ref", "HEAD"))
                    .isEqualTo("feature/full");
        }
    }

    // ── Helpers ──────────────────────────────────────────────────────

    /**
     * Read the goal's markdown report from a workspace root. The report file
     * is named {@code ws꞉<goal>.md}; matching by substring tolerates the
     * colon-substitution character without hard-coding it.
     */
    private String readReport(Path workspaceRoot, String goalStem)
            throws Exception {
        try (Stream<Path> stream = Files.list(workspaceRoot)) {
            Path reportFile = stream
                    .filter(p -> p.getFileName().toString().endsWith(".md"))
                    .filter(p -> p.getFileName().toString().contains(goalStem))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError(
                            "No report file matching '" + goalStem
                                    + "' in " + workspaceRoot));
            return Files.readString(reportFile, StandardCharsets.UTF_8);
        }
    }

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
