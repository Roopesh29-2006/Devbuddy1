package com.proofix.agent.setup;

import com.proofix.agent.setup.DevBuddyConfig.Mode;
import com.proofix.runner.angio.AngioException;
import com.proofix.runner.angio.RemoteHostCheck;
import com.proofix.runner.angio.VerifiedTarget;

/**
 * What each {@link Mode} allows:
 * <ul>
 *   <li>local: DevBuddy starts and stops the app on this machine; experiments and fix proofs allowed;</li>
 *   <li>attach: the app already runs on this machine; DevBuddy never starts or restarts it; no experiments;</li>
 *   <li>remote: a staging server the person proved they own ({@link RemoteHostCheck}); no experiments.</li>
 * </ul>
 */
public final class TargetModes {
    private TargetModes() {}

    /** Where load may go for this config; remote is verified now (token file + flag). */
    public static VerifiedTarget target(DevBuddyConfig c, RemoteHostCheck check, boolean iOwnThisHost) throws AngioException {
        return switch (c.target().mode()) {
            case LOCAL, ATTACH -> VerifiedTarget.loopback(c.target().baseUrl());
            case REMOTE -> VerifiedTarget.remote(check, c.target().baseUrl(), iOwnThisHost);
        };
    }

    /** The management (health, metrics) base on the same verified host, or null when it is not on that host. */
    public static VerifiedTarget management(DevBuddyConfig c, VerifiedTarget app) throws AngioException {
        if (c.target().managementPort() == null) return app;
        if (c.target().mode() == Mode.REMOTE) return null; // a second port on a remote host is not verified
        return VerifiedTarget.loopback(c.target().managementBaseUrl());
    }

    public static boolean startsTheApp(Mode m) {
        return m == Mode.LOCAL;
    }

    /** Null when experiments (restarts with other settings) and fix proofs may run; else the plain reason. */
    public static String experimentsRefusal(Mode m) {
        return switch (m) {
            case LOCAL -> null;
            case ATTACH -> "Experiments are off in attach mode: your app is already running and DevBuddy never restarts it. "
                    + "Use target.mode: local to let DevBuddy start the app and try other settings.";
            case REMOTE -> "Experiments are off in remote mode: DevBuddy never restarts or reconfigures a server. "
                    + "Run them in local mode on your own machine.";
        };
    }
}
