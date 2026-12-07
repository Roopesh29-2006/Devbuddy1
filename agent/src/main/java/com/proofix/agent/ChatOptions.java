package com.proofix.agent;

import com.proofix.agent.verdict.Target;
import com.proofix.runner.angio.AngioException;
import com.proofix.runner.angio.LoopbackGuard;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/**
 * {@code chat} arguments:
 * <pre>
 * chat --graph &lt;g.rl&gt; --base-url &lt;url&gt; [--body-file &lt;f&gt;] [--model &lt;name&gt;] [--target-p95-ms &lt;n&gt;]
 * chat --resume &lt;id&gt; --graph &lt;g.rl&gt; --base-url &lt;url&gt; [--body-file &lt;f&gt;] [--model &lt;name&gt;] [--target-p95-ms &lt;n&gt;]
 * chat --list
 * chat --check [--model &lt;name&gt;]
 * </pre>
 * {@code --debug} (any mode but --list) prints the redacted cause chain of a model failure to stderr.
 * {@code --app-start "<command>"} (new chat or --resume): DevBuddy starts the person's app with this
 * command, waits until it is ready ({@code --app-ready-path}: a health page that must answer 2xx; without it,
 * any HTTP answer on "/";
 * {@code --app-ready-log "<text>"}: also a line of its output containing the text;
 * {@code --app-ready-timeout-s}, default 120) and stops it when the chat ends. The command's text is
 * never printed or saved.
 * The model is {@code --model}, else {@value #MODEL_ENV}, else {@value #DEFAULT_MODEL}. The body
 * file (at most 64 KB) is sent to every page that is not a GET. {@code --target-p95-ms} sets the
 * response-time target (slowest 5% under n ms, 50-60000; default 1000); on {@code --resume} it
 * replaces the saved one.
 * {@code --test-cmd "<command>"} (with {@code --test-timeout-s}, 30-3600, default 600): the person's test
 * command, run by a proof in each copy's folder (never by the model; its text is never printed or saved).
 * {@code --prove <branch-or-commit> --page "<page>"} (needs --app-start): one proof without chatting and
 * without the model, then exit.
 */
public record ChatOptions(Mode mode, Path graph, String baseUrl, byte[] body, String model, String resumeId, boolean debug,
                          Integer targetP95Ms, App app, Tests tests, String proveRef, String provePage, Ui ui) {

    /** The chat options without tests or a proof. */
    public ChatOptions(Mode mode, Path graph, String baseUrl, byte[] body, String model, String resumeId, boolean debug,
                       Integer targetP95Ms, App app) {
        this(mode, graph, baseUrl, body, model, resumeId, debug, targetP95Ms, app, null, null, null, null);
    }

    public ChatOptions(Mode mode, Path graph, String baseUrl, byte[] body, String model, String resumeId, boolean debug,
                       Integer targetP95Ms, App app, Tests tests, String proveRef, String provePage) {
        this(mode, graph, baseUrl, body, model, resumeId, debug, targetP95Ms, app, tests, proveRef, provePage, null);
    }

    /** The DevBuddy page ({@code --ui}): its port (0: a free one). Null without --ui. */
    public record Ui(int port) {}

    /** The person's test command ({@code --test-cmd}) and its time limit; null without --test-cmd. */
    public record Tests(String command, int timeoutS) {
        @Override
        public String toString() {
            return "Tests[command set, timeoutS=" + timeoutS + "]"; // never the command's text
        }
    }

    /** How DevBuddy starts the person's app ({@code --app-start ...}); null without --app-start. */
    public record App(String command, String readyPath, String readyLog, int readyTimeoutS, boolean need2xx) {
        /** Without a health path: any HTTP answer on the ready path counts. */
        public App(String command, String readyPath, String readyLog, int readyTimeoutS) {
            this(command, readyPath, readyLog, readyTimeoutS, false);
        }

        @Override
        public String toString() {
            return "App[command set, readyPath=" + readyPath + "]"; // never the command's text
        }
    }

    public enum Mode { NEW, RESUME, LIST, CHECK, PROVE, UI }

    public static final String DEFAULT_MODEL = Thresholds.DEFAULT_MODEL;
    public static final String MODEL_ENV = "DEVBUDDY_MODEL";
    static final int MAX_BODY_BYTES = Thresholds.MAX_BODY_BYTES;
    private static final Pattern MODEL = Pattern.compile("[a-z0-9][a-z0-9.\\-]{0,63}");
    private static final Pattern CHAT_ID = Pattern.compile("\\d{8}-\\d{6}-[0-9a-f]{4}");

    public static final String USAGE = "usage: devbuddy-agent chat --graph <g.rl> --base-url <url> [--body-file <f>] [--model <name>]"
            + " [--target-p95-ms <n>]\n"
            + "           [--app-start \"<command>\" [--app-ready-path </path>] [--app-ready-log \"<text>\"] [--app-ready-timeout-s <n>]]\n"
            + "           [--test-cmd \"<command>\" [--test-timeout-s <n>]] [--ui [--ui-port <n>]]\n"
            + "       devbuddy-agent chat --prove <branch-or-commit> --page \"<page>\" --graph <g.rl> --base-url <url>"
            + " --app-start \"<command>\" [...]\n"
            + "       devbuddy-agent chat --resume <id> --graph <g.rl> --base-url <url> [--body-file <f>] [--model <name>]"
            + " [--target-p95-ms <n>]\n"
            + "       devbuddy-agent chat --config devbuddy.yml [--model <name>] [--ui]   (local or attach mode; adds run_rate_test)\n"
            + "       devbuddy-agent chat --list\n"
            + "       devbuddy-agent chat --check [--model <name>]   (one real call: key, model and tools)\n"
            +"       add --debug to print the cause chain of a model failure (redacted) to stderr";

    /** A wrong argument; the message is safe to print (no file contents, no values from the environment). */
    public static final class UsageException extends Exception {
        public UsageException(String message) {
            super(message);
        }
    }

    public static ChatOptions parse(String[] args, UnaryOperator<String> env) throws UsageException {
        if (args.length == 0 || !args[0].equals("chat")) throw new UsageException("the first argument must be chat");
        Map<String, String> o = new LinkedHashMap<>();
        for (int i = 1; i < args.length; i++) {
            String a = args[i];
            if (a.equals("--list") || a.equals("--check") || a.equals("--debug") || a.equals("--ui")) {
                if (o.put(a.substring(2), "") != null) throw new UsageException(a + " given twice");
                continue;
            }
            if (!a.startsWith("--") || a.length() < 3) throw new UsageException("unexpected argument " + a);
            if (i + 1 >= args.length) throw new UsageException(a + " needs a value");
            if (o.put(a.substring(2), args[++i]) != null) throw new UsageException(a + " given twice");
        }
        if (o.containsKey("ui-port") && !o.containsKey("ui")) throw new UsageException("--ui-port needs --ui");
        if (o.containsKey("ui") && (o.containsKey("list") || o.containsKey("check") || o.containsKey("prove"))) {
            throw new UsageException("--ui is for a chat; it does not go with --list, --check or --prove");
        }
        Ui ui = null;
        if (o.containsKey("ui")) {
            int port = 0;
            if (o.containsKey("ui-port")) {
                String v = o.get("ui-port");
                if (!v.matches("\\d{4,5}") || Integer.parseInt(v) < 1024 || Integer.parseInt(v) > 65535) {
                    throw new UsageException("--ui-port must be 1024 to 65535");
                }
                port = Integer.parseInt(v);
            }
            ui = new Ui(port);
            o.remove("ui");
            o.remove("ui-port");
        }
        if (o.containsKey("list")) {
            if (o.size() != 1) throw new UsageException("--list takes no other options");
            return new ChatOptions(Mode.LIST, null, null, null, null, null, false, null, null);
        }
        boolean debug = o.remove("debug") != null;
        for (String k : o.keySet()) {
            if (!List.of("graph", "base-url", "body-file", "model", "resume", "check", "target-p95-ms", "app-start",
                    "app-ready-path", "app-ready-log", "app-ready-timeout-s", "test-cmd", "test-timeout-s", "prove", "page").contains(k)) {
                throw new UsageException("unknown option --" + k);
            }
        }
        if (o.containsKey("check")) {
            for (String k : o.keySet()) {
                if (!List.of("check", "model", "graph").contains(k)) throw new UsageException("--check takes only --model, --graph and --debug");
            }
            return new ChatOptions(Mode.CHECK, o.containsKey("graph") ? Path.of(o.get("graph")) : null, null, null,
                    model(o, env), null, debug, null, null);
        }
        String resume = o.get("resume");
        if (resume != null && !CHAT_ID.matcher(resume).matches()) {
            throw new UsageException("--resume needs a chat id like 20261126-201500-a1b2 (see chat --list)");
        }
        if (ui != null && resume == null && !o.containsKey("graph") && !o.containsKey("prove")) {
            String baseOpt = o.get("base-url");
            if (baseOpt != null) {
                try {
                    LoopbackGuard.check(baseOpt);
                } catch (AngioException e) {
                    throw new UsageException("--base-url: " + e.getMessage());
                }
            }
            return new ChatOptions(Mode.UI, null, baseOpt, null, model(o, env), null, debug, null, null, null, null, null, ui);
        }
        Path graph = Path.of(need(o, "graph"));
        if (!graph.getFileName().toString().endsWith(".rl")) throw new UsageException("--graph must be a .rl file");
        String base = need(o, "base-url");
        try {
            LoopbackGuard.check(base);
        } catch (AngioException e) {
            throw new UsageException("--base-url: " + e.getMessage());
        }
        byte[] body = o.containsKey("body-file") ? bodyFile(Path.of(o.get("body-file"))) : null;
        Integer target = null;
        if (o.containsKey("target-p95-ms")) {
            String v = o.get("target-p95-ms");
            if (!v.matches("\\d{1,6}")) throw new UsageException("--target-p95-ms needs a whole number of milliseconds, like 1000");
            String why = Target.check(Long.parseLong(v));
            if (why != null) throw new UsageException("--target-p95-ms: " + why);
            target = Integer.parseInt(v);
        }
        App app = app(o);
        Tests tests = tests(o);
        String ref = o.get("prove");
        String page = o.get("page");
        if (ref == null) {
            if (page != null) throw new UsageException("--page needs --prove");
            return new ChatOptions(resume == null ? Mode.NEW : Mode.RESUME, graph, base, body, model(o, env), resume, debug, target,
                    app, tests, null, null, ui);
        }
        if (resume != null) throw new UsageException("--prove runs without a chat; leave out --resume");
        if (ref.isBlank() || ref.startsWith("-")) throw new UsageException("--prove needs a branch or commit, like fix/my-change");
        if (app == null) {
            throw new UsageException("--prove needs --app-start: DevBuddy starts each copy of your app itself");
        }
        if (page == null) throw new UsageException("--prove needs --page, like --page \"POST /accounts\"");
        try {
            page = com.proofix.agent.tools.Names.page(page).toString();
        } catch (com.proofix.agent.tools.ToolException e) {
            throw new UsageException("--page: " + e.getMessage());
        }
        return new ChatOptions(Mode.PROVE, graph, base, body, model(o, env), null, debug, target, app, tests, ref.strip(), page);
    }

    private static Tests tests(Map<String, String> o) throws UsageException {
        String cmd = o.get("test-cmd");
        if (cmd == null) {
            if (o.containsKey("test-timeout-s")) throw new UsageException("--test-timeout-s needs --test-cmd");
            return null;
        }
        if (cmd.isBlank()) throw new UsageException("--test-cmd needs the command that runs your tests");
        try {
            com.proofix.agent.app.CommandWords.split(cmd);
        } catch (com.proofix.agent.app.CommandWords.CommandException e) {
            throw new UsageException(e.getMessage().replace("--app-start", "--test-cmd"));
        }
        int timeout = Thresholds.DEFAULT_TEST_TIMEOUT_S;
        if (o.containsKey("test-timeout-s")) {
            String v = o.get("test-timeout-s");
            if (!v.matches("\\d{1,5}") || Integer.parseInt(v) < Thresholds.MIN_TEST_TIMEOUT_S
                    || Integer.parseInt(v) > Thresholds.MAX_TEST_TIMEOUT_S) {
                throw new UsageException("--test-timeout-s must be " + Thresholds.MIN_TEST_TIMEOUT_S + " to "
                        + Thresholds.MAX_TEST_TIMEOUT_S + " seconds");
            }
            timeout = Integer.parseInt(v);
        }
        return new Tests(cmd, timeout);
    }

    private static App app(Map<String, String> o) throws UsageException {
        String cmd = o.get("app-start");
        if (cmd == null) {
            for (String k : List.of("app-ready-path", "app-ready-log", "app-ready-timeout-s")) {
                if (o.containsKey(k)) throw new UsageException("--" + k + " needs --app-start");
            }
            return null;
        }
        if (cmd.isBlank()) throw new UsageException("--app-start needs the command that starts your app");
        String path = o.getOrDefault("app-ready-path", "/");
        if (!path.startsWith("/") || path.chars().anyMatch(c -> c <= ' ' || c > '~')) {
            throw new UsageException("--app-ready-path must be a path like / or /health");
        }
        String log = o.get("app-ready-log");
        if (log != null && log.isEmpty()) throw new UsageException("--app-ready-log needs the text to wait for");
        int timeout = Thresholds.DEFAULT_APP_READY_TIMEOUT_S;
        if (o.containsKey("app-ready-timeout-s")) {
            String v = o.get("app-ready-timeout-s");
            if (!v.matches("\\d{1,4}") || Integer.parseInt(v) < Thresholds.MIN_APP_READY_TIMEOUT_S
                    || Integer.parseInt(v) > Thresholds.MAX_APP_READY_TIMEOUT_S) {
                throw new UsageException("--app-ready-timeout-s must be " + Thresholds.MIN_APP_READY_TIMEOUT_S + " to "
                        + Thresholds.MAX_APP_READY_TIMEOUT_S + " seconds");
            }
            timeout = Integer.parseInt(v);
        }
        // an explicit ready path is a health page: it must answer 2xx; without one, the log line (if any) decides
        return new App(cmd, path, log, timeout, o.containsKey("app-ready-path"));
    }

    private static String model(Map<String, String> o, UnaryOperator<String> env) throws UsageException {
        String model = o.containsKey("model") ? o.get("model") : env.apply(MODEL_ENV);
        if (model == null || model.isBlank()) model = DEFAULT_MODEL;
        if (!MODEL.matcher(model).matches()) throw new UsageException("the model name must look like " + DEFAULT_MODEL);
        return model;
    }

    private static String need(Map<String, String> o, String k) throws UsageException {
        String v = o.get(k);
        if (v == null || v.isEmpty()) throw new UsageException("--" + k + " is required");
        return v;
    }

    private static byte[] bodyFile(Path f) throws UsageException {
        try {
            if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) throw new UsageException("--body-file is not a regular file");
            if (Files.size(f) > MAX_BODY_BYTES) throw new UsageException("--body-file is larger than 64 KB");
            return Files.readAllBytes(f);
        } catch (IOException e) {
            throw new UsageException("--body-file could not be read");
        }
    }
}
