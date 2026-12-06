package com.proofix.agent.app;

import com.proofix.runner.angio.AngioException;
import com.proofix.runner.angio.AngioPaths;
import com.proofix.runner.angio.OtelAgent;

import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * [SEC] Where the OpenTelemetry Java agent comes from: the {@code lib} folder of the DevBuddy package (next to
 * devbuddy-agent.jar), else DevBuddy's data folder (tools/angio/fetch-agent). Either is used only after
 * {@link OtelAgent#verify} accepts it (the pinned size and SHA-256), so a swapped jar never runs inside the app.
 */
public final class TracingAgent {
    private TracingAgent() {}

    public static final String PACKAGED = "lib/" + "opentelemetry-javaagent.jar";

    /** The verified agent, or null with nothing found or nothing that passes the check. */
    public static Path find(AngioPaths paths) {
        Path packaged = packaged();
        if (packaged != null && verified(packaged)) return packaged;
        Path data = paths == null ? null : paths.agentJar();
        return data != null && verified(data) ? data : null;
    }

    /** {@code lib/opentelemetry-javaagent.jar} next to the running DevBuddy jar (null when not run from a jar). */
    static Path packaged() {
        try {
            Path self = Path.of(TracingAgent.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            if (!Files.isRegularFile(self) || self.getParent() == null) return null;
            return self.getParent().resolve(PACKAGED);
        } catch (URISyntaxException | SecurityException | IllegalArgumentException | NullPointerException e) {
            return null;
        }
    }

    static boolean verified(Path jar) {
        if (!Files.exists(jar)) return false;
        try {
            OtelAgent.verify(jar);
            return true;
        } catch (AngioException e) {
            return false;
        }
    }
}
