package com.proofix.agent.setup;

import com.proofix.agent.ChatOptions;
import com.proofix.agent.app.AppEnv;
import com.proofix.agent.app.CommandWords;
import com.proofix.agent.app.LocalApp;
import com.proofix.agent.rate.RateTest;
import com.proofix.runner.angio.AngioException;
import com.proofix.runner.angio.AngioPaths;
import com.proofix.runner.angio.RequestAuth;
import com.proofix.runner.angio.Secrets;
import com.proofix.runner.angio.VerifiedTarget;

import java.io.IOException;
import java.io.PrintStream;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * {@code chat --config devbuddy.yml}: the config fills in the chat's options that are not given (--graph: built from
 * target.appDir into DevBuddy's data folder; --base-url; --target-p95-ms; in local mode --app-start from start.*, after
 * running start.build once) and adds {@code run_rate_test}. Local and attach mode only: remote mode runs with
 * {@code devbuddy test}, where the person types --i-own-this-host themselves.
 */
public final class ConfigChat {
    private ConfigChat() {}

    /** {@code startsJar}: the start command names the jar that start.build made in the app's folder. */
    public record Expanded(String[] args, DevBuddyConfig config, Path cfgDir, Path appDir, boolean startsJar) {}

    /** The language to trace: Java when the config starts the app's own jar and asks for tracing; else what the command says. */
    public static String traced(Expanded x, List<String> words) {
        if (x == null || !x.startsJar()) return com.proofix.agent.polyglot.Tracers.languageOf(words);
        return x.config().start().tracing() ? com.proofix.agent.polyglot.Tracers.JAVA : null;
    }

    /**
     * How a proof starts a copy of the code: built in the copy, then the copy's own jar. Without this, both copies would
     * run the jar of the person's folder, and the fix would never run. Null when the start command fits every folder.
     */
    public static com.proofix.agent.app.AppController.CopyWords copyWords(Expanded x, AngioPaths paths) {
        if (x == null || !x.startsJar()) return null;
        DevBuddyConfig c = x.config();
        return copy -> {
            if (c.start().build() == null) throw new IOException("a copy of your code must be built before it starts; put your build command in start.build");
            LocalApp.Built b = LocalApp.build(c, copy, paths.root().resolve("apps").resolve("build-" + hash(copy.toString()) + ".log"),
                    AppEnv.forApp(System.getenv(), Map.of()), Duration.ofMinutes(15));
            if (!b.ok()) throw new IOException(b.why() + " (its log is in DevBuddy's data folder)");
            try {
                return LocalApp.words(c, copy, LocalApp.flags(c, null, null, null));
            } catch (CommandWords.CommandException e) {
                throw new IOException(e.getMessage().replace("--app-start", "start.command"));
            }
        };
    }

    /** The args with --config replaced by what it fills in; null when there is no --config. */
    public static Expanded expand(String[] args, Path cwd, AngioPaths paths, UnaryOperator<String> env, PrintStream out)
            throws ChatOptions.UsageException {
        List<String> a = new ArrayList<>(List.of(args));
        int i = a.indexOf("--config");
        if (i < 0) return null;
        if (i + 1 >= a.size()) throw new ChatOptions.UsageException("--config needs a file");
        Path file = cwd.resolve(a.get(i + 1)).toAbsolutePath().normalize();
        a.remove(i + 1);
        a.remove(i);
        DevBuddyConfig c;
        try {
            c = DevBuddyConfig.read(file);
        } catch (DevBuddyConfig.ConfigException e) {
            throw new ChatOptions.UsageException("--config: " + e.getMessage());
        }
        if (c.target().mode() == DevBuddyConfig.Mode.REMOTE) {
            throw new ChatOptions.UsageException("--config: remote mode runs with `devbuddy test --config ... --i-own-this-host`, not in a chat");
        }
        Path cfgDir = file.getParent();
        Path appDir = c.target().appDir() == null ? null : cfgDir.resolve(c.target().appDir()).normalize();
        if (!a.contains("--graph")) {
            if (appDir == null) throw new ChatOptions.UsageException("--config: give --graph, or target.appDir so DevBuddy can map the code");
            Path graph = paths.root().resolve("graphs").resolve("app-" + hash(appDir.toString()) + ".rl");
            try {
                out.println("Mapping your code...");
                InitDetector.writeGraph(appDir, graph);
            } catch (IOException e) {
                throw new ChatOptions.UsageException("--config: the code in target.appDir could not be mapped (" + e.getMessage() + ")");
            }
            a.add("--graph");
            a.add(graph.toString());
        }
        if (!a.contains("--base-url")) {
            a.add("--base-url");
            a.add(c.target().baseUrl());
        }
        if (!a.contains("--target-p95-ms")) {
            a.add("--target-p95-ms");
            a.add(Integer.toString(c.load().targetP95Ms()));
        }
        boolean startsJar = false;
        if (c.target().mode() == DevBuddyConfig.Mode.LOCAL && !a.contains("--app-start")) {
            startsJar = c.start().command() == null;
            if (c.test() != null && c.test().command() != null && !c.test().command().isBlank() && !a.contains("--test-cmd")) {
                a.add("--test-cmd");
                a.add(c.test().command());
                a.add("--test-timeout-s");
                a.add(Integer.toString(c.test().timeoutSeconds()));
            }
            if (c.start().build() != null) {
                out.println("Building your app...");
                LocalApp.Built b = LocalApp.build(c, appDir, paths.root().resolve("apps").resolve("build-" + hash(appDir.toString()) + ".log"),
                        AppEnv.forApp(System.getenv(), Map.of()), Duration.ofMinutes(15));
                if (!b.ok()) throw new ChatOptions.UsageException("--config: " + b.why() + " (its log is in DevBuddy's data folder)");
            }
            List<String> words;
            try {
                words = LocalApp.words(c, appDir, LocalApp.flags(c, null, null, null));
            } catch (CommandWords.CommandException | IOException e) {
                throw new ChatOptions.UsageException("--config: " + e.getMessage().replace("--app-start", "start.command"));
            }
            a.add("--app-start");
            a.add(join(words));
            if (c.target().managementPort() == null) {
                a.add("--app-ready-path");
                a.add(c.ready().healthUrl());
            } else {
                a.add("--app-ready-log");
                a.add(c.ready().logLine() == null ? "Started " : c.ready().logLine());
            }
            a.add("--app-ready-timeout-s");
            a.add(Integer.toString(c.ready().timeoutSeconds()));
        }
        return new Expanded(a.toArray(String[]::new), c, cfgDir, appDir, startsJar);
    }

    /** What run_rate_test needs, read fresh for each run (the login token, the pages from the code). */
    public static RateTest.Inputs inputs(Expanded x, UnaryOperator<String> env, Secrets secrets) throws AngioException {
        DevBuddyConfig c = x.config();
        VerifiedTarget target = VerifiedTarget.loopback(c.target().baseUrl());
        RequestAuth auth = AuthSetup.from(c.auth(), env, secrets,
                HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NEVER).proxy(HttpClient.Builder.NO_PROXY).build(), target);
        List<com.proofix.runner.facts.model.Endpoint> endpoints = List.of();
        if (x.appDir() != null) {
            try {
                endpoints = InitDetector.detect(x.appDir()).endpoints();
            } catch (IOException | RuntimeException e) {
                // only pages.include is used
            }
        }
        PagePlan.Plan plan = PagePlan.plan(endpoints, c.pages(), x.cfgDir());
        if (plan.pages().isEmpty()) throw new AngioException("no page can be tested (see pages in devbuddy.yml)");
        return new RateTest.Inputs(c, target, auth, plan, Duration.ofSeconds(10));
    }

    /** Words back to one command line for --app-start: a word with a space is double-quoted. */
    static String join(List<String> words) throws ChatOptions.UsageException {
        StringBuilder b = new StringBuilder();
        for (String w : words) {
            if (w.contains("\"")) throw new ChatOptions.UsageException("--config: a start word holds a double quote; use start.command");
            if (b.length() > 0) b.append(' ');
            b.append(w.isEmpty() || w.chars().anyMatch(Character::isWhitespace) ? "\"" + w + "\"" : w);
        }
        return b.toString();
    }

    static String hash(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8))).substring(0, 12);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
