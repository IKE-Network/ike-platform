package network.ike.plugin.ws;

import network.ike.plugin.ReleaseSupport;
import org.apache.maven.api.plugin.Log;
import org.apache.maven.api.plugin.MojoException;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Commands that workspace goals run on the IKE site host — today, removing
 * a finished feature's snapshot sites (IKE-Network/ike-issues#982, #1101).
 *
 * <p>Two rules keep these commands from reaching the host when they should
 * not, and from waiting on it when it does not answer:
 * <ul>
 *   <li><b>A goal runs them through a {@link Runner}.</b> Goals use
 *       {@link #SUBPROCESS}; the plugin's tests give every goal a runner that
 *       records each command and runs nothing, so the test suite never
 *       reaches the site host.</li>
 *   <li><b>ssh never waits for a person.</b> The command runs ssh in batch
 *       mode with a connect timeout, so a host that does not answer, a
 *       missing key or an unknown host key fails within
 *       {@value #CONNECT_TIMEOUT_SECONDS} seconds. The runner also stops any
 *       command still running after {@link #TIME_LIMIT} — the backstop for
 *       an SSH agent waiting for an approval on screen, which batch mode does
 *       not cover.</li>
 * </ul>
 */
final class SiteHost {

    /** Seconds ssh may take to connect and finish its handshake. */
    static final int CONNECT_TIMEOUT_SECONDS = 10;

    /** How long a site host command may run before it is stopped. */
    static final Duration TIME_LIMIT = Duration.ofMinutes(2);

    /**
     * Runs a site host command. A runner throws {@link MojoException} when
     * the command fails, so the caller can report what was not done.
     */
    @FunctionalInterface
    interface Runner {

        /**
         * Run one command.
         *
         * @param workDir directory to run it from
         * @param command the command and its arguments
         * @param log     Maven logger
         * @throws MojoException if the command fails, cannot start, or is
         *                       stopped at the time limit
         */
        void run(File workDir, List<String> command, Log log)
                throws MojoException;
    }

    /** Runs each command as a subprocess, stopped at {@link #TIME_LIMIT}. */
    static final Runner SUBPROCESS = subprocess(TIME_LIMIT);

    private SiteHost() {
    }

    /**
     * The command that removes a directory on the site host:
     * {@code ssh -o BatchMode=yes -o ConnectTimeout=10 proxy rm -rf <path>}.
     *
     * @param remotePath absolute path on the site host, under
     *                   {@link ReleaseSupport#SITE_DISK_BASE}
     * @return the command and its arguments
     * @throws MojoException if the path is outside the site base or too
     *                       shallow to remove safely
     */
    static List<String> removeDirectory(String remotePath) throws MojoException {
        ReleaseSupport.validateRemotePath(remotePath);
        return List.of("ssh",
                "-o", "BatchMode=yes",
                "-o", "ConnectTimeout=" + CONNECT_TIMEOUT_SECONDS,
                ReleaseSupport.SITE_SSH_HOST,
                "rm", "-rf", remotePath);
    }

    /**
     * A runner that runs each command as a subprocess and stops it once it
     * has run for {@code timeLimit}. Its standard input is closed, so a
     * command can never sit waiting for typed input.
     *
     * @param timeLimit how long a command may run
     * @return the runner
     */
    static Runner subprocess(Duration timeLimit) {
        return (workDir, command, log) -> runWithTimeLimit(
                workDir, command, log, timeLimit);
    }

    private static void runWithTimeLimit(File workDir, List<String> command,
                                         Log log, Duration timeLimit)
            throws MojoException {
        String shown = String.join(" ", command);
        log.debug("» " + shown);
        Process process;
        try {
            process = new ProcessBuilder(command)
                    .directory(workDir)
                    .redirectErrorStream(true)
                    .start();
            process.getOutputStream().close();
        } catch (IOException e) {
            throw new MojoException("Could not start " + shown + ": "
                    + e.getMessage(), e);
        }

        // Read the output on its own thread, so the wait below can end
        // at the time limit even while the command is still writing.
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Thread reader = Thread.ofVirtual().start(
                () -> drain(process.getInputStream(), output));
        try {
            if (!process.waitFor(timeLimit.toMillis(), TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
                throw new MojoException("Stopped " + shown + " after "
                        + describe(timeLimit) + " — it had not finished."
                        + " The site host did not answer, or ssh was waiting"
                        + " on an agent or a prompt. Check that `ssh "
                        + ReleaseSupport.SITE_SSH_HOST
                        + " true` returns at once on this machine.");
            }
            reader.join(Duration.ofSeconds(5));
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new MojoException("Interrupted while running " + shown, e);
        }

        int exit = process.exitValue();
        if (exit != 0) {
            String detail = output.toString(StandardCharsets.UTF_8).trim();
            throw new MojoException(shown + " failed (exit " + exit + ")"
                    + (detail.isEmpty() ? "" : ": " + detail));
        }
    }

    private static void drain(InputStream in, ByteArrayOutputStream out) {
        try (in) {
            in.transferTo(out);
        } catch (IOException _) {
            // The stream closes under the reader when a stopped command is
            // destroyed; what was read by then is all the output there is.
        }
    }

    private static String describe(Duration duration) {
        long seconds = duration.toSeconds();
        return seconds > 0 ? seconds + " s" : duration.toMillis() + " ms";
    }
}
