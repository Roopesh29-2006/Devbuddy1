package com.proofix.agent.ui;

import com.proofix.agent.app.AppEnv;
import com.proofix.agent.app.CommandWords;
import com.proofix.agent.app.LocalApp;
import com.proofix.agent.evidence.EvidencePacket;
import com.proofix.agent.findings.Finding;
import com.proofix.agent.polyglot.AppStarter;
import com.proofix.agent.polyglot.DevMode;
import com.proofix.agent.polyglot.InsideLook;
import com.proofix.agent.polyglot.PolyglotRepoService;
import com.proofix.runner.polyglot.RepoAnalysis;
import com.proofix.agent.setup.DevBuddyConfig;
import com.proofix.runner.angio.AngioException;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code devbuddy sustain}: builds and starts the app of a devbuddy.yml, asks {@link SustainCheck} whether one page sustains
 * the given users, writes an evidence packet and stops the app. Needs no key and asks nothing, so a coding agent can run it.
 */
public final class SustainCommand {
    private SustainCommand() {}

    public static final String USAGE = "usage: devbuddy sustain --page \"GET /path\" --users <n> [--config devbuddy.yml] [--target-p95-ms <n>]";
    private static final int WRONG_USE = 2;
    private static final int NO_APP = 3;
    private static final int KEPT = 15;

    public static int run(String[] args, Path cwd, PrintStream out, PrintStream err) {
        Map<String, String> given = new LinkedHashMap<>();
        for (int i = 1; i < args.length; i += 2) {
            if (!List.of("--page", "--users", "--config", "--target-p95-ms").contains(args[i]) || i + 1 >= args.length) return usage(err, "unexpected or incomplete argument " + args[i]);
            given.put(args[i], args[i + 1]);
        }
        String page = given.get("--page");
        if (page == null || given.get("--users") == null) return usage(err, "--page and --users are needed");
        page = page.strip().startsWith("/") ? "GET " + page.strip() : page.strip();
        if (!page.matches("GET /\\S*")) {
            return usage(err, "only GET pages can be tested this way: \"" + page + "\" would create or change data thousands of times");
        }
        long users;
        int target;
        try {
            users = Long.parseLong(given.get("--users"));
            target = Integer.parseInt(given.getOrDefault("--target-p95-ms", "0"));
            if (users < 1 || users > 1_000_000_000L || target < 0 || target > 60_000) throw new NumberFormatException();
        } catch (NumberFormatException e) {
            return usage(err, "--users must be a whole number from 1, and --target-p95-ms at most 60000");
        }
        Path file = cwd.resolve(given.getOrDefault("--config", DevBuddyConfig.FILE)).toAbsolutePath().normalize();
        DevBuddyConfig c;
        try {
            c = DevBuddyConfig.read(file);
        } catch (DevBuddyConfig.ConfigException e) {
            err.println("sustain: " + e.getMessage());
            return WRONG_USE;
        }
        if (c.target().mode() != DevBuddyConfig.Mode.LOCAL) {
            err.println("sustain: only target.mode local works: DevBuddy starts the app itself, so it knows what it measures.");
            return WRONG_USE;
        }
        if (target == 0) target = c.load().targetP95Ms();
        Path app = file.getParent().resolve(c.target().appDir()).normalize();
        try (PolyglotRepoService service = new PolyglotRepoService()) {
            return measure(service, c, app, page, users, target, out, err);
        }
    }

    private static int measure(PolyglotRepoService service, DevBuddyConfig c, Path app, String page, long users, int target, PrintStream out, PrintStream err) {
        Map<String, String> extra = new LinkedHashMap<>();
        for (String n : c.start().passEnv()) {
            if (System.getenv(n) != null && !n.equalsIgnoreCase("GOOGLE_API_KEY") && !n.equalsIgnoreCase("GEMINI_API_KEY")) extra.put(n, System.getenv(n));
        }
        String command;
        try {
            command = prepared(service, c, app, extra, out);
        } catch (IOException | CommandWords.CommandException e) {
            err.println("sustain: " + e.getMessage());
            return NO_APP;
        }
        RepoAnalysis analysis;
        try {
            analysis = service.analyzeRepo(app);
        } catch (IOException e) {
            err.println("sustain: the app's folder could not be read");
            return NO_APP;
        }
        out.println("Starting your app...");
        Deque<String> last = new ArrayDeque<>();
        String url = "http://127.0.0.1:" + c.target().port();
        AppStarter.Started s = AppStarter.start(service, analysis, command, url, c.ready().healthUrl(), false, line -> {
            synchronized (last) {
                if (last.size() == KEPT) last.removeFirst();
                last.addLast(line);
            }
        }, null, extra);
        if (s.failure() != null) {
            err.println("sustain: " + hidden(s.failure(), extra));
            return NO_APP;
        }
        for (String note : s.notes()) out.println(note);
        try {
            String path = page.substring(4);
            InsideLook inside = s.notTraced() != null ? InsideLook.off(s.notTraced()) : InsideLook.on(service.paths(), s.analysis(), s.checkBegins());
            out.println("Testing whether " + page + " sustains " + Sustain.number(users) + " users: " + Sustain.number(Sustain.rateFor(users))
                    + " requests per second. The app is warmed up first; this takes one to three minutes.");
            SustainCheck.Outcome o = SustainCheck.run(service, inside, s.app().baseUrl(), path, users, target, DevMode.instead(command), null, (rate, seconds, answered, errors, p95) -> {
                if (seconds % 5 == 0) out.println("  " + Sustain.number(rate) + " requests per second, " + seconds + " s: " + answered + " answered, " + errors + " failed");
            }, () -> out.println("Looking inside the requests for a cause..."));
            out.println();
            out.println(o.text());
            if (!o.details().isEmpty()) out.println("Details:\n" + o.details());
            Instant now = Instant.now();
            Path written = EvidencePacket.write(EvidencePacket.dir(System.getenv(), service.paths().root()), packet(o, page, users, target, now));
            out.println("Evidence: " + written.getFileName());
            return 0;
        } catch (AngioException | RuntimeException e) {
            err.println("sustain: the test didn't finish: " + e.getMessage());
            return 1;
        } catch (IOException e) {
            err.println("sustain: the evidence could not be saved");
            return 1;
        } finally {
            service.stopApp();
        }
    }

    /** Builds the app as its settings say; the command that starts it. "a && b": a is run first, b starts the app. */
    private static String prepared(PolyglotRepoService service, DevBuddyConfig c, Path app, Map<String, String> extra, PrintStream out) throws IOException, CommandWords.CommandException {
        List<String> steps = new ArrayList<>();
        String command = c.start().command() == null ? null : c.start().command().replace("{jvmFlags}", "").replace("{appFlags}", "").strip();
        if (command == null) {
            if (c.start().build() != null) steps.add(c.start().build());
        } else {
            List<String> parts = List.of(command.split("\\s+&&\\s+"));
            steps.addAll(parts.subList(0, parts.size() - 1));
            command = parts.get(parts.size() - 1);
        }
        Path log = service.paths().root().resolve("polyglot").resolve("logs").resolve("build-" + System.currentTimeMillis() + ".log");
        for (String step : steps) {
            out.println("Building your app: " + step);
            LocalApp.Built b = LocalApp.build(step, app, log, AppEnv.forApp(System.getenv(), extra), Duration.ofMinutes(15));
            if (!b.ok()) throw new IOException(b.why() + ": " + log);
        }
        return command != null ? command : AppStarter.line(LocalApp.words(c, app, LocalApp.Flags.NONE));
    }

    /** The app's last lines may hold a value it was given. */
    private static String hidden(String text, Map<String, String> secrets) {
        for (String v : secrets.values()) if (v.length() >= 4) text = text.replace(v, "[hidden]");
        return text;
    }

    static Map<String, Object> packet(SustainCheck.Outcome o, String page, long users, int target, Instant now) {
        Map<String, Object> p = EvidencePacket.header("diagnosis", "sustain-" + now.toString().replaceAll("[-:]|\\..*", ""), now, page, "devbuddy sustain");
        p.put("targetP95Ms", target);
        List<Map<String, Object>> levels = new ArrayList<>();
        for (Sustain.Step s : o.result().steps()) {
            Map<String, Object> l = new LinkedHashMap<>();
            l.put("ratePerSecond", Math.round(s.rate()));
            l.put("p95Ms", Math.round(s.p95Ms() * 10) / 10.0);
            l.put("answeredPerSecond", Math.round(s.answered()));
            l.put("failedPercent", Math.round(s.errorShare() * 1000) / 10.0);
            l.put("wentWell", o.flow().went(s));
            levels.add(l);
        }
        p.put("levels", levels);
        Finding cause = SustainCheck.cause(o.seen());
        if (cause != null) p.put("suspectedCause", Map.of("rule", cause.kind(), "text", cause.text(), "confirmedByExperiment", false));
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("users", users);
        answer.put("secondsBetweenClicks", Capacity.SECONDS_BETWEEN_CLICKS);
        answer.put("answer", o.result().answer().name().replace('_', ' '));
        answer.put("headline", o.result().headline());
        answer.put("reason", o.result().reason());
        answer.put("sustainedUsers", o.result().safeRate() == 0 ? 0 : Sustain.usersFor(o.result().safeRate()));
        p.put("sustain", answer);
        return p;
    }

    private static int usage(PrintStream err, String why) {
        err.println("sustain: " + why);
        err.println(USAGE);
        return WRONG_USE;
    }
}
