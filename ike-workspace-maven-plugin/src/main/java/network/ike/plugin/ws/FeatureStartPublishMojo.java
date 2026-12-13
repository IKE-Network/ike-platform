package network.ike.plugin.ws;

import network.ike.plugin.ReleaseSupport;

import org.apache.maven.api.plugin.MojoException;
import org.apache.maven.api.plugin.annotations.Mojo;

import java.io.File;

/**
 * Start a feature branch with auto-alignment.
 *
 * <p>This is the {@code -publish} counterpart of {@code ws:feature-start}
 * (which defaults to a draft preview). Before creating feature branches,
 * this goal automatically aligns inter-subproject dependency versions so
 * that the feature branch starts from a consistent state.
 *
 * <p>Usage: {@code mvn ws:feature-start-publish -Dfeature=my-feature}
 *
 * @see FeatureStartDraftMojo
 */
@Mojo(name = "feature-start-publish", projectRequired = false, aggregator = true)
public class FeatureStartPublishMojo extends FeatureStartDraftMojo {

    /** Creates this goal instance. */
    public FeatureStartPublishMojo() {}

    @Override
    protected WorkspaceReportSpec runGoal() throws MojoException {
        publish = true;
        autoAlign();
        return super.runGoal();
    }

    private void autoAlign() throws MojoException {
        File root = workspaceRoot();
        String mvn = WsReleaseDraftMojo.resolveMvnCommand(root);
        getLog().info("Auto-aligning workspace versions...");
        try {
            // #780: unlike checkpoint, feature-start-publish does NOT pass
            // -Ddefer-commit. It has no commit step of its own, so align must
            // commit its aligned POMs IN_ISOLATION here — otherwise super
            // .runGoal()'s FeatureStartDraftMojo preflight would refuse on the
            // tree align just modified. Letting align self-commit keeps the
            // tree clean for the feature-start that follows.
            ReleaseSupport.exec(root, getLog(), childMaven().command(mvn,
                    WsGoal.ALIGN_PUBLISH.qualified(), "-B"));
        } catch (MojoException e) {
            getLog().warn("Auto-alignment completed with warnings: "
                    + e.getMessage());
        }
    }
}
