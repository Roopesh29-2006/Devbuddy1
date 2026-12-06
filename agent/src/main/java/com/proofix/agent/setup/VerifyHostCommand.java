package com.proofix.agent.setup;

import com.proofix.runner.angio.AngioException;
import com.proofix.runner.angio.RemoteHostCheck;

import java.io.PrintStream;
import java.net.URI;

/**
 * {@code devbuddy verify-host <https-url>}: shows the token to publish at
 * {@code https://<host>/.well-known/devbuddy-verify.txt}. The same token is shown again until it is replaced.
 * Nothing is sent anywhere. Exit codes: 0 shown; 2 usage or refused.
 */
public final class VerifyHostCommand {
    private VerifyHostCommand() {}

    public static int run(String[] args, RemoteHostCheck check, PrintStream out, PrintStream err) {
        if (args.length != 2) {
            err.println("usage: devbuddy verify-host <https://staging-host[:port]>");
            return 2;
        }
        try {
            URI u = RemoteHostCheck.parse(args[1]);
            String token = check.token(args[1]);
            out.println("To let DevBuddy load-test " + u.getHost() + ", publish this exact text (one line) at");
            out.println("  " + u + RemoteHostCheck.WELL_KNOWN);
            out.println();
            out.println("  " + token);
            out.println();
            out.println("Then run with target.mode: remote, target.url: " + u + " and " + RemoteHostCheck.FLAG + ".");
            out.println("Only do this for a server you own and may load-test (staging, never production without permission).");
            return 0;
        } catch (AngioException e) {
            err.println("verify-host: " + e.getMessage());
            return 2;
        }
    }
}
