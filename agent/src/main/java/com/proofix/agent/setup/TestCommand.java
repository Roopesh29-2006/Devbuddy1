package com.proofix.agent.setup;

import com.proofix.agent.app.AppController;
import com.proofix.agent.app.AppEnv;
import com.proofix.agent.app.AppHost;
import com.proofix.agent.app.CommandWords;
import com.proofix.agent.app.LocalApp;
import com.proofix.agent.app.ReadyCheck;
import com.proofix.agent.model.RetryingLlm;
import com.proofix.agent.rate.ConsoleProgress;
import com.proofix.agent.rate.CoverageMap;
import com.proofix.agent.rate.HtmlReport;
import com.proofix.agent.rate.RateJson;
import com.proofix.agent.rate.RateTest;
import com.proofix.agent.rate.Signals;
import com.proofix.runner.angio.AgentConfig;
import com.proofix.runner.angio.AngioException;
import com.proofix.runner.angio.TraceFile;
import com.proofix.runner.angio.AngioPaths;
import com.proofix.runner.angio.RateLoadGenerator;
import com.proofix.runner.angio.RateStepUp;
import com.proofix.runner.angio.RemoteHostCheck;
import com.proofix.runner.angio.RequestAuth;
import com.proofix.runner.angio.Secrets;
import com.proofix.runner.angio.VerifiedTarget;
import com.proofix.runner.facts.model.Endpoint;

import java.io.IOException;
import java.io.PrintStream;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@code devbuddy test --config devbuddy.yml [--i-own-this-host] [--report-dir <dir>]}: the full rate test without the
 * AI, deterministic. In order: read and check the config; verify where load may go (remote: token file + flag);
 * plan the pages; local mode builds and starts the app (attach and remote: check its health page); log in; run the
 * rate step-up; read the app's signals; stop the app; write the HTML report and its JSON. Typing the command is the
 * consent to run the test. Credentials are redacted from everything printed and written.
 * Exit codes: 0 the test ran (whatever the answer); 2 usage, config or refusal; 6 the app did not build, start or answer.
 */
public final class TestCommand {
    private TestCommand() {}

    public static final String USAGE = "usage: devbuddy test --config devbuddy.yml [--i-own-this-host] [--report-dir <dir>]";
    public static final int OK = 0;
    public static final int USAGE_ERROR = 2;
    public static final int APP_ERROR = 6;

    /** What the command needs from outside; tests replace it. */
    public record Env(Path cwd, AngioPaths paths, AppHost app, Clock clock, RetryingLlm.Sleeper sleeper, HttpClient remoteClient,
                      Duration warmup, java.util.function.Function<RequestAuth, RateLoadGenerator> generator, SignalReader signals) {}

    /** Reads the app's signals while the test runs (part of the deeper signals); {@link #NONE} reads nothing. */
    public interface SignalReader {
        /** Called just before the first level; the returned handle is closed after the test (with the level times). */
        Handle start(DevBuddyConfig c, VerifiedTarget management, RequestAuth auth, Path jfrFile, boolean jfrOn);

        /** Hears the levels start and end; {@link #beforeStop} runs while the app still runs (local mode). */
        interface Handle extends com.proofix.runner.angio.RateStepUp.Listener {
            default void beforeStop(long pid) {}

            /** {@code outcome}: null when the test failed (stop reading, nothing to sum up). */
            Signals finish(com.proofix.runner.angio.RateStepUp.Outcome outcome);
        }

        SignalReader NONE = (c, m, a, j, on) -> o -> Signals.none("Actuator metrics were not read", "no flight recording");
    }

    public static int run(String[] args, Env env, PrintStream out, PrintStream err) {
        String cfgArg = null;
        String reportArg = null;
        boolean own = false;
        for (int i = 1; i < args.length; i++) {
            switch (args[i]) {
                case "--config" -> {
                    if (i + 1 >= args.length) return usage(err, "--config needs a file");
                    cfgArg = args[++i];
                }
                case "--report-dir" -> {
                    if (i + 1 >= args.length) return usage(err, "--report-dir needs a folder");
                    reportArg = args[++i];
                }
                case RemoteHostCheck.FLAG -> own = true;
                default -> {
                    return usage(err, "unexpected argument " + args[i]);
                }
            }
        }
        if (cfgArg == null) cfgArg = DevBuddyConfig.FILE;
        Path cfgFile = env.cwd().resolve(cfgArg).toAbsolutePath().normalize();
        DevBuddyConfig c;
        try {
            c = DevBuddyConfig.read(cfgFile);
        } catch (DevBuddyConfig.ConfigException e) {
            err.println("test: " + e.getMessage());
            return USAGE_ERROR;
        }
        Path cfgDir = cfgFile.getParent();
        Path appDir = c.target().appDir() == null ? null : cfgDir.resolve(c.target().appDir()).normalize();
        Secrets secrets = new Secrets();
        PrintStream sout = redacting(out, secrets);
        PrintStream serr = redacting(err, secrets);

        VerifiedTarget target;
        try {
            target = TargetModes.target(c, env.remoteClient() == null ? new RemoteHostCheck(env.paths().hosts()) : new RemoteHostCheck(env.paths().hosts(), env.remoteClient()), own);
        } catch (AngioException e) {
            serr.println("test: " + e.getMessage());
            return USAGE_ERROR;
        }
        VerifiedTarget mgmt;
        try {
            mgmt = TargetModes.management(c, target);
        } catch (AngioException e) {
            serr.println("test: target.managementPort: " + e.getMessage());
            return USAGE_ERROR;
        }
        String mode = c.target().mode().name().toLowerCase(java.util.Locale.ROOT);
        sout.println("DevBuddy test, " + mode + " mode" + (c.target().mode() == DevBuddyConfig.Mode.REMOTE
                ? ", verified host " + target.base().getHost() : ""));
        sout.println(c.load().explain() + " ASSUMPTION: change load.targetUsers and load.secondsBetweenClicks in devbuddy.yml.");
        sout.println("Goal: the slowest 5% under " + com.proofix.agent.rate.Fmt.ms(c.load().targetP95Ms()) + " (" + c.load().goalSource() + ").");
        sout.println("Caps: at most " + c.load().maxRequestsPerSecond() + " requests per second, " + c.load().maxSecondsPerLevel()
                + " s per level, " + c.load().maxTotalMinutes() + " minutes in all; stop when more than "
                + Math.round(c.load().stopErrorRate() * 100) + "% fail for " + c.load().stopErrorSeconds() + " s.");
        if (c.load().targetRate() > c.load().maxRequestsPerSecond()) {
            sout.println("The target rate is above the rate cap: DevBuddy measures up to the cap and predicts the rest.");
        }

        // pages
        List<Endpoint> endpoints = List.of();
        if (appDir != null) {
            try {
                endpoints = InitDetector.detect(appDir).endpoints();
            } catch (IOException | RuntimeException e) {
                sout.println("The app's code could not be read for pages; only pages.include is used.");
            }
        }
        PagePlan.Plan plan = PagePlan.plan(endpoints, c.pages(), cfgDir);
        for (String w : plan.warnings()) sout.println(w);
        sout.println("Pages: " + plan.pages().size() + " to test" + (plan.skipped().isEmpty() ? "" : ", " + plan.skipped().size() + " skipped (see the report)") + ".");
        if (plan.pages().isEmpty() && (!c.pages().discoverIds() || plan.skipped().stream().noneMatch(PagePlan.Skipped::needsIds))) {
            serr.println("test: no page can be tested (" + (plan.skipped().isEmpty() ? "none found" : plan.skipped().get(0).page() + ": "
                    + plan.skipped().get(0).reason()) + ")");
            return USAGE_ERROR;
        }

        String stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").format(env.clock().instant().atZone(env.clock().getZone()));
        Path workDir = env.paths().root().resolve("tests").resolve(stamp);
        Path jfr = workDir.resolve("recording.jfr");
        LocalApp.Flags flags = LocalApp.Flags.NONE;
        Path agent = null;
        Path otelYaml = null;
        Path traces = workDir.resolve("traces.jsonl");
        AppController app = null;
        Thread hook = null;
        try {
            if (c.target().mode() == DevBuddyConfig.Mode.LOCAL) {
                if (ReadyCheck.portBusy(target.base().toString())) {
                    serr.println("test: port " + target.base().getPort() + " is already in use; stop that process (or use target.mode: attach). Nothing was started.");
                    return APP_ERROR;
                }
                Map<String, String> inherited = env.app().environment().get();
                Map<String, String> extra = new LinkedHashMap<>();
                for (String n : c.start().passEnv()) {
                    if (inherited.get(n) != null && !n.equalsIgnoreCase("GOOGLE_API_KEY") && !n.equalsIgnoreCase("GEMINI_API_KEY")) {
                        extra.put(n, inherited.get(n));
                        secrets.add(inherited.get(n));
                    }
                }
                Path log = workDir.resolve("app.log");
                if (c.start().build() != null) {
                    sout.println("Building your app...");
                    LocalApp.Built b = LocalApp.build(c, appDir, workDir.resolve("build.log"), AppEnv.forApp(inherited, extra), Duration.ofMinutes(15));
                    if (!b.ok()) {
                        serr.println("test: " + b.why() + " (log: " + workDir.resolve("build.log").getFileName() + " in DevBuddy's data folder)");
                        return APP_ERROR;
                    }
                }
                if (c.start().tracing()) {
                    agent = com.proofix.agent.app.TracingAgent.find(env.paths());
                    if (agent == null) {
                        sout.println("Tracing: the OpenTelemetry agent was not found (or failed its check), so database calls are not counted.");
                    } else {
                        try {
                            Files.createDirectories(workDir);
                            otelYaml = workDir.resolve("otel.yaml");
                            Files.writeString(otelYaml, AgentConfig.rateYaml(traces, AgentConfig.SAMPLE_RATIO), StandardCharsets.UTF_8);
                        } catch (AngioException e) {
                            sout.println("Tracing off: " + e.getMessage() + ".");
                            agent = null;
                            otelYaml = null;
                        }
                    }
                }
                flags = LocalApp.flags(c, jfr, agent, otelYaml);
                List<String> words;
                try {
                    words = LocalApp.words(c, appDir, flags);
                } catch (CommandWords.CommandException | IOException e) {
                    serr.println("test: " + e.getMessage().replace("--app-start", "start.command"));
                    return APP_ERROR;
                }
                Files.createDirectories(workDir);
                app = new AppController(new AppController.Config(words, mgmt.base() + c.ready().healthUrl(), c.ready().logLine(),
                        Duration.ofSeconds(c.ready().timeoutSeconds()), log, true), inherited, env.app().launcher(), env.clock(), env.sleeper(), sout);
                AppController owned = app;
                hook = new Thread(owned::shutdown, "devbuddy-stop-app");
                env.app().addHook().accept(hook);
                sout.println("Starting your app...");
                AppController.Started s = app.start(new AppController.Start(Map.of(), extra, appDir, Set.of()));
                if (!s.ready()) {
                    serr.println("test: your app did not start: " + s.why() + " (its output is in app.log in DevBuddy's data folder)");
                    return APP_ERROR;
                }
                sout.println("Your app is ready (" + s.took().toSeconds() + " s).");
            } else if (!ReadyCheck.healthy(mgmt.base() + c.ready().healthUrl())) {
                serr.println("test: the app's health page (ready.healthUrl) did not answer 2xx; is the app running at the configured address?");
                return APP_ERROR;
            }

            RequestAuth auth;
            try {
                auth = AuthSetup.from(c.auth(), k -> env.app().environment().get().get(k), secrets,
                        HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NEVER).proxy(HttpClient.Builder.NO_PROXY).build(), target);
            } catch (AngioException e) {
                serr.println("test: " + e.getMessage());
                return USAGE_ERROR;
            }
            RateTest.Inputs in = RateTest.withIds(new RateTest.Inputs(c, target, auth, plan, env.warmup()),
                    IdDiscovery.http(target, auth), sout);
            if (in.plan().pages().isEmpty()) {
                serr.println("test: no page can be tested (" + in.plan().skipped().get(0).page() + ": " + in.plan().skipped().get(0).reason() + ")");
                return USAGE_ERROR;
            }
            plan = in.plan();
            RateLoadGenerator gen = env.generator() != null ? env.generator().apply(auth) : new RateLoadGenerator(auth);
            boolean jfrOn = flags.jvm().stream().anyMatch(w -> w.startsWith("-XX:StartFlightRecording"));
            SignalReader.Handle sig = env.signals().start(c, mgmt, auth, jfr, jfrOn);
            ConsoleProgress progress = new ConsoleProgress(sout);
            com.proofix.runner.angio.RateStepUp.Listener both = new com.proofix.runner.angio.RateStepUp.Listener() {
                @Override
                public void levelStarts(int index, double rate, Duration duration) {
                    sig.levelStarts(index, rate, duration);
                    progress.levelStarts(index, rate, duration);
                }

                @Override
                public void second(double rate, long elapsedMillis, long answered, long errors, double p95Ms) {
                    progress.second(rate, elapsedMillis, answered, errors, p95Ms);
                }

                @Override
                public void levelDone(int index, RateLoadGenerator.LevelResult lr) {
                    sig.levelDone(index, lr);
                    progress.levelDone(index, lr);
                }

                @Override
                public void headroomStarts(int targetRate, int upTo) {
                    progress.headroomStarts(targetRate, upTo);
                }

                @Override
                public void rechecking(int index, double rate, Duration coolDown) {
                    progress.rechecking(index, rate, coolDown);
                }

                @Override
                public void recheckDone(int index, RateLoadGenerator.LevelResult lr) {
                    progress.recheckDone(index, lr);
                }
            };
            sout.println("Testing (it stops at the target, one level past the breaking point, or a cap)...");
            RateTest.Result r;
            long testStartNanos = env.clock().millis() * 1_000_000L;
            try {
                r = RateTest.run(in, gen, both);
            } catch (AngioException e) {
                sig.finish(null);
                serr.println("test: the test stopped: " + e.getMessage());
                return USAGE_ERROR;
            }
            if (app != null) {
                sig.beforeStop(app.pid()); // the flight recording is saved while the app still runs
                app.shutdown();
                env.app().removeHook().accept(hook);
                app = null;
            }
            Signals signals = sig.finish(r.outcome());
            if (otelYaml != null) {
                try {
                    signals = signals.withDb(new Signals.Db(TraceFile.perPage(traces, testStartNanos), AgentConfig.SAMPLE_RATIO, null));
                } catch (AngioException e) {
                    signals = signals.withDb(new Signals.Db(List.of(), AgentConfig.SAMPLE_RATIO, "the tracing agent ran, but its trace file "
                            + "could not be read (" + e.getMessage() + ")"));
                }
            }
            CoverageMap.Result cov = CoverageMap.build(r.outcome(), signals, false, r.verdict().answer() == RateTest.Answer.YES);
            List<String> writes = new ArrayList<>();
            for (PagePlan.Planned p : plan.pages()) if (p.writes()) writes.add(p.page());
            HtmlReport.Safety safety = new HtmlReport.Safety(mode, c.target().mode() == DevBuddyConfig.Mode.REMOTE ? target.base().getHost() : null,
                    flags.listed(), auth.describe(), writes);
            String html = secrets.redact(HtmlReport.render(r, cov, safety, env.clock().getZone()));
            Map<String, Object> json = RateJson.of(r);
            json.put("coverage", cov.areas().stream().map(a -> Map.of("area", a.name(), "status", a.status().name(), "evidence", a.evidence())).toList());
            json.put("bottleneck", Map.of("kind", cov.bottleneck().kind(), "advice", cov.bottleneck().advice()));
            Path reportDir = reportArg != null ? env.cwd().resolve(reportArg) : env.cwd().resolve("devbuddy-reports").resolve(stamp);
            Files.createDirectories(reportDir);
            Path htmlFile = reportDir.resolve("report.html");
            Files.writeString(htmlFile, html, StandardCharsets.UTF_8);
            Files.writeString(reportDir.resolve("report.json"), secrets.redact(new com.fasterxml.jackson.databind.ObjectMapper()
                    .writerWithDefaultPrettyPrinter().writeValueAsString(json)), StandardCharsets.UTF_8);
            sout.println();
            sout.println(r.verdict().text());
            if (r.outcome().knee() != null) {
                sout.println("Breaking point (MEASURED): about " + com.proofix.agent.rate.Fmt.rate(r.outcome().knee().rate())
                        + " requests per second: " + r.outcome().knee().reason() + ".");
            } else if (!r.outcome().inconclusive()) {
                String slower = RateStepUp.gotSlower(r.outcome().levels());
                if (slower != null) sout.println(slower);
            }
            if (r.outcome().headroom() != null) {
                sout.println("Headroom past the target" + (r.outcome().headroom().kind() == RateStepUp.HeadroomKind.NOT_RUN ? "" : " (MEASURED)")
                        + ": " + r.outcome().headroom().text() + ".");
            }
            sout.println(cov.bottleneck().advice());
            sout.println(com.proofix.agent.app.FullSpeed.line());
            sout.println("Report: " + env.cwd().relativize(htmlFile.toAbsolutePath()).toString().replace('\\', '/'));
            return OK;
        } catch (IOException e) {
            serr.println("test: the report could not be written (" + e.getClass().getSimpleName() + ")");
            return USAGE_ERROR;
        } finally {
            if (app != null) {
                app.shutdown();
                if (hook != null) env.app().removeHook().accept(hook);
            }
        }
    }

    /** A stream that removes every known credential from what passes through it, line by line. */
    static PrintStream redacting(PrintStream to, Secrets secrets) {
        return new PrintStream(new java.io.OutputStream() {
            private final java.io.ByteArrayOutputStream line = new java.io.ByteArrayOutputStream();

            @Override
            public synchronized void write(int b) {
                line.write(b);
                if (b == '\n') flush();
            }

            @Override
            public synchronized void flush() {
                if (line.size() == 0) return;
                to.print(secrets.redact(line.toString(StandardCharsets.UTF_8)));
                to.flush();
                line.reset();
            }
        }, true, StandardCharsets.UTF_8);
    }

    private static int usage(PrintStream err, String why) {
        err.println("test: " + why);
        err.println(USAGE);
        return USAGE_ERROR;
    }
}
