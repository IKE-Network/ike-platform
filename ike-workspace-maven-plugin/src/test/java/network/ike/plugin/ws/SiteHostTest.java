package network.ike.plugin.ws;

import org.apache.maven.api.plugin.MojoException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Site host commands never wait on the host and never run in tests
 * (IKE-Network/ike-issues#982). The runner tests start local {@code sh}
 * and {@code sleep} only; nothing here reaches a network host.
 */
class SiteHostTest {

    @TempDir
    Path tempDir;

    // ── The command ─────────────────────────────────────────────────

    @Test
    void removeDirectory_runsSshInBatchModeWithConnectTimeout() throws Exception {
        assertThat(SiteHost.removeDirectory(
                "/srv/ike-site/lib-b/snapshot/feature/push-test"))
                .containsExactly("ssh",
                        "-o", "BatchMode=yes",
                        "-o", "ConnectTimeout=10",
                        "proxy", "rm", "-rf",
                        "/srv/ike-site/lib-b/snapshot/feature/push-test");
    }

    @Test
    void removeDirectory_refusesPathsOutsideTheSiteBase() {
        assertThatThrownBy(() -> SiteHost.removeDirectory("/srv/other/x/y"))
                .isInstanceOf(MojoException.class)
                .hasMessageContaining("Refusing to delete");
        assertThatThrownBy(() -> SiteHost.removeDirectory("/srv/ike-site/lib-b"))
                .isInstanceOf(MojoException.class)
                .hasMessageContaining("too shallow");
    }

    // ── The subprocess runner ───────────────────────────────────────

    @Test
    void subprocess_returnsWhenTheCommandSucceeds() {
        SiteHost.subprocess(Duration.ofSeconds(30)).run(
                tempDir.toFile(), List.of("sh", "-c", "exit 0"), new TestLog());
    }

    @Test
    void subprocess_reportsExitCodeAndOutput_whenTheCommandFails() {
        assertThatThrownBy(() -> SiteHost.subprocess(Duration.ofSeconds(30)).run(
                tempDir.toFile(),
                List.of("sh", "-c", "echo 'connect: Operation timed out' >&2; exit 255"),
                new TestLog()))
                .isInstanceOf(MojoException.class)
                .hasMessageContaining("exit 255")
                .hasMessageContaining("connect: Operation timed out");
    }

    @Test
    void subprocess_stopsACommandThatOutrunsTheTimeLimit() {
        long start = System.nanoTime();
        assertThatThrownBy(() -> SiteHost.subprocess(Duration.ofMillis(300)).run(
                tempDir.toFile(), List.of("sleep", "60"), new TestLog()))
                .isInstanceOf(MojoException.class)
                .hasMessageContaining("Stopped sleep 60 after 300 ms")
                .hasMessageContaining("ssh proxy true");
        assertThat(Duration.ofNanos(System.nanoTime() - start))
                .as("the runner stops the command instead of waiting for it")
                .isLessThan(Duration.ofSeconds(20));
    }

    @Test
    void subprocess_closesStandardInput_soACommandCannotWaitForTypedInput() {
        // `cat` with no file argument reads standard input until it ends.
        SiteHost.subprocess(Duration.ofSeconds(30)).run(
                tempDir.toFile(), List.of("cat"), new TestLog());
    }

    // ── Feature-finish cleanup ──────────────────────────────────────

    @Test
    void cleanFeatureSites_runsOneRemovalPerComponent() {
        RecordingSiteHost siteHost = new RecordingSiteHost();

        FeatureFinishSupport.cleanFeatureSites(tempDir.toFile(),
                List.of("lib-a", "lib-b"), "feature/x", siteHost, new TestLog());

        assertThat(siteHost.commands()).extracting(List::getLast)
                .containsExactly("/srv/ike-site/lib-a/snapshot/feature/x",
                        "/srv/ike-site/lib-b/snapshot/feature/x");
    }

    @Test
    void cleanFeatureSites_stopsAtTheFirstFailure_andNamesEverySiteLeft() {
        List<File> attempted = new ArrayList<>();
        SiteHost.Runner unreachable = (workDir, command, log) -> {
            attempted.add(workDir);
            throw new MojoException(String.join(" ", command)
                    + " failed (exit 255): ssh: connect to host proxy port 22:"
                    + " Operation timed out");
        };
        List<String> warnings = new ArrayList<>();
        TestLog log = new TestLog() {
            @Override
            public void warn(CharSequence message) {
                warnings.add(message.toString());
            }
        };

        FeatureFinishSupport.cleanFeatureSites(tempDir.toFile(),
                List.of("lib-a", "lib-b", "app-c"), "feature/x", unreachable, log);

        assertThat(attempted)
                .as("a host that did not answer is not tried again per component")
                .containsExactly(tempDir.resolve("lib-a").toFile());
        assertThat(String.join("\n", warnings))
                .contains("/srv/ike-site/lib-a/snapshot/feature/x")
                .contains("/srv/ike-site/app-c/snapshot/feature/x")
                .contains("Operation timed out")
                .contains("ssh proxy rm -rf /srv/ike-site/lib-a/snapshot/feature/x"
                        + " /srv/ike-site/lib-b/snapshot/feature/x"
                        + " /srv/ike-site/app-c/snapshot/feature/x");
    }
}
