package com.proofix.agent.security;

import com.proofix.agent.approval.Approver;
import com.proofix.agent.proof.Git;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * {@code devbuddy security <path-to-app> [--all]}: after a yes, looks for secrets (Gitleaks), libraries with known problems and
 * risky configuration (Trivy). Read-only: the app is not started and nothing in its folder changes. No model is called and
 * nothing about the app is sent anywhere. A scanner that is missing or fails does not stop the other one. Exit codes:
 * 0 everything was checked and nothing found; 1 something found; 2 nothing found but not everything was checked, or no scan.
 */
public final class SecurityCommand {
    private SecurityCommand() {}

    public static final String USAGE = "usage: devbuddy security <path-to-app> [--all]";

    /** Finds a scanner; tests give a stand-in. */
    public interface Source<T> {
        T get() throws ScanException;
    }

    /** {@code noHooks}: an empty folder of DevBuddy's for {@link Git}. */
    public record Env(Path cwd, Path noHooks, Map<String, String> environment, Source<Gitleaks> gitleaks, Source<Trivy> trivy,
                      Approver approver) {}

    /** The question before a scan. {@code download}: the vulnerability database is fetched first. */
    record Proposal(Path app, boolean secrets, boolean history, boolean libraries, boolean download) implements Approver.Ask {
        @Override
        public String question() {
            StringBuilder s = new StringBuilder("Scan ").append(app).append(" for ");
            if (secrets) s.append("secrets (its files").append(history ? " and its git history, all branches)" : "; no git history here)");
            if (secrets && libraries) s.append(", ");
            if (libraries) s.append("vulnerable libraries and risky configuration");
            s.append("? Read-only; nothing about your app is sent anywhere.");
            if (download) s.append(" DevBuddy first downloads a public vulnerability database (about 2 GB on disk).");
            return s.append(" [y/n] ").toString();
        }
    }

    public static int run(String[] args, Env env, PrintStream out, PrintStream err) {
        boolean all = args.length == 3 && args[2].equals("--all");
        if ((args.length != 2 && !all) || args[1].startsWith("-")) {
            err.println(USAGE);
            return 2;
        }
        Path app;
        String prefix;
        try {
            app = folder(args[1], env);
            prefix = prefix(app, env);
        } catch (ScanException e) {
            err.println("security: " + e.getMessage());
            return 2;
        }
        Gitleaks gitleaks = find(env.gitleaks(), "secrets", err);
        Trivy trivy = find(env.trivy(), "libraries", err);
        if (gitleaks == null && trivy == null) return 2;
        if (!env.approver().approve(new Proposal(app, gitleaks != null, prefix != null, trivy != null, trivy != null && trivy.databaseDue()))) {
            out.println("Nothing was scanned.");
            return 2;
        }

        boolean complete = gitleaks != null && trivy != null;
        boolean found = false;
        if (gitleaks != null) {
            out.println("Looking for secrets...");
            try {
                List<SecretFinding> secrets = gitleaks.scan(app, prefix);
                SecurityReport.secrets(secrets, prefix != null, out);
                found = !secrets.isEmpty();
            } catch (ScanException e) {
                err.println("security: " + e.getMessage());
                complete = false;
            }
        }
        if (trivy != null) {
            out.println();
            try {
                trivy.updateDatabase(out::println);
                out.println("Checking libraries and configuration...");
                Trivy.Result r = trivy.scan(app);
                SecurityReport.trivy(r, all, out);
                found |= !r.findings().isEmpty() || !r.configs().isEmpty();
                complete &= r.gaps().isEmpty();
            } catch (ScanException e) {
                err.println("security: " + e.getMessage());
                complete = false;
            }
        }
        if (!complete) {
            out.println();
            out.println("Not everything was checked (see above), so this is not an all-clear.");
        }
        return found ? 1 : complete ? 0 : 2;
    }

    private static <T> T find(Source<T> source, String what, PrintStream err) {
        try {
            return source.get();
        } catch (ScanException e) {
            err.println("security: no check for " + what + ": " + e.getMessage());
            return null;
        }
    }

    private static Path folder(String arg, Env env) throws ScanException {
        Path app;
        try {
            app = env.cwd().resolve(arg).toRealPath();
        } catch (IOException | RuntimeException e) {
            throw new ScanException("no such folder: " + arg);
        }
        if (!Files.isDirectory(app)) throw new ScanException("not a folder: " + arg);
        return app;
    }

    /** The app's path inside its repository ("" at the top, else ending in "/"), or null outside a repository. */
    private static String prefix(Path app, Env env) throws ScanException {
        try {
            Path top = new Git(app, env.noHooks(), env.environment()).toplevel();
            if (top == null) return null;
            String rel = top.toRealPath().relativize(app).toString().replace('\\', '/');
            return rel.isEmpty() ? "" : rel + "/";
        } catch (Git.GitException e) {
            throw new ScanException(e.getMessage());
        } catch (IOException | IllegalArgumentException e) {
            throw new ScanException("the app's git repository could not be read");
        }
    }
}
