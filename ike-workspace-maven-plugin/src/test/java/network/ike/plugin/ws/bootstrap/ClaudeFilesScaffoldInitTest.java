package network.ike.plugin.ws.bootstrap;

import network.ike.plugin.ws.TestLog;
import network.ike.workspace.Manifest;
import network.ike.workspace.ManifestReader;
import network.ike.workspace.WorkspaceGraph;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The CLAUDE files {@code ws:scaffold-init} writes in a member are left as they are by the
 * next fresh scaffold-init, whatever order the member met {@code ike:scaffold-publish}'s
 * standards step in (TeamCity build 6171, IKE-Network/ike-issues#1474), and a member's first
 * {@code CLAUDE-<name>.md} carries no copy of the {@code ike-managed} blocks.
 */
class ClaudeFilesScaffoldInitTest {

    private static final String MEMBER = "local-kb";

    /** The block as {@code ike:scaffold-publish} renders it: marker lines, body, final newline. */
    private static final String STANDARDS_POINTER = """
            <!-- BEGIN ike-managed: standards-pointer -->
            This project follows the IKE build standards. Run `mvn validate`.
            <!-- END ike-managed: standards-pointer -->
            """;

    private static final String HAND_AUTHORED = """
            # local-kb

            ## Loading

            Load the knowledge base with `mvn -Pload`.
            """;

    @TempDir
    Path tempDir;

    @Test
    void migrateClaudeNotes_keepsHandAuthored_dropsManagedBlocks() {
        Optional<String> notes = SubprojectInitializer.migrateClaudeNotes(MEMBER,
                HAND_AUTHORED + "\n" + STANDARDS_POINTER);

        assertThat(notes).isPresent();
        assertThat(notes.get())
                .startsWith("# local-kb — Project Notes\n")
                .contains("Migrated from CLAUDE.md by ws:scaffold-init")
                .contains("Load the knowledge base with `mvn -Pload`.")
                .doesNotContain("ike-managed")
                .doesNotContain("IKE build standards")
                .endsWith("`mvn -Pload`.\n");
    }

    @Test
    void migrateClaudeNotes_ofOnlyManagedBlocks_isEmpty() {
        assertThat(SubprojectInitializer.migrateClaudeNotes(MEMBER, STANDARDS_POINTER)).isEmpty();
        assertThat(SubprojectInitializer.migrateClaudeNotes(MEMBER, "\n" + STANDARDS_POINTER + "\n"))
                .isEmpty();
    }

    /**
     * The usual way a member joins: scaffold-init writes its CLAUDE files, the standards step
     * appends the block after the last line, and both are committed. The next scaffold-init
     * changes neither file.
     */
    @Test
    void newMember_isCleanAfterTheStandardsStep() throws Exception {
        Path member = localMember();

        walk();
        Path claudeMd = member.resolve("CLAUDE.md");
        Path notes = member.resolve("CLAUDE-" + MEMBER + ".md");
        assertThat(notes).hasContent(SubprojectInitializer.generateClaudeNotes(MEMBER));
        // ike:scaffold-publish, case "block absent in an existing file": straight after the last line.
        String standardsApplied = Files.readString(claudeMd, StandardCharsets.UTF_8) + STANDARDS_POINTER;
        Files.writeString(claudeMd, standardsApplied, StandardCharsets.UTF_8);
        String notesBefore = Files.readString(notes, StandardCharsets.UTF_8);

        walk();

        assertThat(Files.readString(claudeMd, StandardCharsets.UTF_8)).isEqualTo(standardsApplied);
        assertThat(Files.readString(notes, StandardCharsets.UTF_8)).isEqualTo(notesBefore);
    }

    /**
     * A member the standards step reached first holds a {@code CLAUDE.md} of only the block.
     * Its first scaffold-init writes the notes template (not a copy of the block) and puts the
     * template above the block; the walk after that changes nothing.
     */
    @Test
    void memberWithOnlyTheBlock_getsTemplateNotes_andIsCleanAfter() throws Exception {
        Path member = localMember();
        Path claudeMd = member.resolve("CLAUDE.md");
        Path notes = member.resolve("CLAUDE-" + MEMBER + ".md");
        Files.writeString(claudeMd, STANDARDS_POINTER, StandardCharsets.UTF_8);

        walk();

        assertThat(notes).hasContent(SubprojectInitializer.generateClaudeNotes(MEMBER));
        String generated = SubprojectInitializer.generateComponentClaudeMd(
                manifest().subprojects().get(MEMBER), Optional.empty());
        String written = Files.readString(claudeMd, StandardCharsets.UTF_8);
        assertThat(written).isEqualTo(generated + "\n" + STANDARDS_POINTER);

        walk();

        assertThat(Files.readString(claudeMd, StandardCharsets.UTF_8)).isEqualTo(written);
        assertThat(notes).hasContent(SubprojectInitializer.generateClaudeNotes(MEMBER));
    }

    /** A member whose hand-written {@code CLAUDE.md} also carries the block keeps only its own words in the notes. */
    @Test
    void memberWithHandAuthoredClaudeMd_notesLeaveTheBlockOut() throws Exception {
        Path member = localMember();
        Files.writeString(member.resolve("CLAUDE.md"), HAND_AUTHORED + "\n" + STANDARDS_POINTER,
                StandardCharsets.UTF_8);

        walk();

        String notes = Files.readString(member.resolve("CLAUDE-" + MEMBER + ".md"),
                StandardCharsets.UTF_8);
        assertThat(notes)
                .isEqualTo(SubprojectInitializer.migrateClaudeNotes(MEMBER,
                        HAND_AUTHORED + "\n" + STANDARDS_POINTER).orElseThrow())
                .doesNotContain("ike-managed");
        // The hand-authored section is already in the notes, so it is not rescued a second time.
        assertThat(notes.split("## Loading", -1)).hasSize(2);
    }

    /** A member created in place: a git repository with no remote, so the walk fetches nothing. */
    private Path localMember() throws IOException, InterruptedException {
        Path member = Files.createDirectories(tempDir.resolve(MEMBER));
        Files.writeString(member.resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.1.0">
                    <modelVersion>4.1.0</modelVersion>
                    <groupId>network.ike.data</groupId>
                    <artifactId>local-kb</artifactId>
                    <version>1-SNAPSHOT</version>
                    <packaging>pom</packaging>
                </project>
                """, StandardCharsets.UTF_8);
        git(member, "init", "-q", "-b", "main");
        git(member, "add", "pom.xml");
        git(member, "-c", "user.name=Test", "-c", "user.email=test@example.org",
                "commit", "-q", "-m", "Genesis of local-kb");
        Files.writeString(tempDir.resolve("workspace.yaml"), """
                schema-version: "1.1"
                generated: 2026-12-14

                workspace-root:
                  groupId: network.ike.data
                  artifactId: test-ws
                  version: 1-SNAPSHOT

                defaults:
                  branch: main
                  maven-version: "4.0.0-rc-7"

                subprojects:
                  local-kb:
                    description: >
                      A member with no remote yet.
                    repo: %s
                    branch: main
                    version: "1-SNAPSHOT"
                    groupId: network.ike.data
                    depends-on: []
                """.formatted(member.toUri().toString()), StandardCharsets.UTF_8);
        return member;
    }

    private Manifest manifest() {
        return ManifestReader.read(tempDir.resolve("workspace.yaml"));
    }

    private void walk() {
        new SubprojectInitializer(new WorkspaceGraph(manifest()), tempDir.toFile(), "test-ws",
                new TestLog(), false).run();
    }

    private static void git(Path dir, String... args) throws IOException, InterruptedException {
        String[] command = new String[args.length + 1];
        command[0] = "git";
        System.arraycopy(args, 0, command, 1, args.length);
        Process process = new ProcessBuilder(command).directory(dir.toFile())
                .redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (process.waitFor() != 0) {
            throw new IOException(String.join(" ", command) + " failed: " + output);
        }
    }
}
