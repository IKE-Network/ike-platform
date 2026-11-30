package network.ike.plugin.ws;

import org.apache.maven.api.plugin.Log;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * A {@link SiteHost.Runner} that records each command and runs nothing, so
 * a goal under test never reaches the IKE site host
 * (IKE-Network/ike-issues#982). {@link TestLog} gives one to every
 * workspace goal a test builds; a test that checks the commands sets its
 * own and reads {@link #commands()}.
 */
final class RecordingSiteHost implements SiteHost.Runner {

    private final List<List<String>> commands = new ArrayList<>();

    @Override
    public synchronized void run(File workDir, List<String> command, Log log) {
        commands.add(List.copyOf(command));
    }

    /**
     * The commands a goal would have run, in order.
     *
     * @return the recorded commands
     */
    synchronized List<List<String>> commands() {
        return List.copyOf(commands);
    }
}
