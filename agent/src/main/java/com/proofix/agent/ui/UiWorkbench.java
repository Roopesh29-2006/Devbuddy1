package com.proofix.agent.ui;

import com.fasterxml.jackson.databind.JsonNode;
import com.proofix.agent.approval.Approver;
import com.proofix.agent.polyglot.AppAgain;
import com.proofix.agent.polyglot.AppStarter;
import com.proofix.agent.polyglot.GitCloneService;
import com.proofix.agent.polyglot.InsideLook;
import com.proofix.agent.polyglot.LoginGate;
import com.proofix.agent.polyglot.PolyglotRepoService;
import com.proofix.agent.polyglot.Moved;
import com.proofix.agent.polyglot.RealAddresses;
import com.proofix.agent.polyglot.TestLogin;
import com.proofix.agent.polyglot.WaitingLine;
import com.proofix.agent.polyglot.PoolSetting;
import com.proofix.agent.polyglot.PoolTest;
import com.proofix.agent.polyglot.RepoProof;
import com.proofix.agent.proof.Git;
import com.proofix.agent.questions.QuestionRun;
import com.proofix.agent.proof.PrProofCard;
import com.proofix.agent.settings.ExperimentKnobs;
import com.proofix.runner.angio.AngioException;
import com.proofix.runner.angio.LoginLostException;
import com.proofix.runner.angio.LoadGenerator;
import com.proofix.runner.angio.LoopbackGuard;
import com.proofix.runner.polyglot.PolyglotEndpoint;
import com.proofix.runner.polyglot.RepoAnalysis;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Thread-safe bridge between the DevBuddy Web UI and:
 * <ul>
 *   <li>{@link PolyglotRepoService}: real-time Git cloning, multi-language detection, app lifecycle, and Quick Check;</li>
 *   <li>{@link TelemetryCollector}: live 1-second system + load telemetry and transparent calculations;</li>
 *   <li>{@link PrProofCard} &amp; {@link ExperimentKnobs}: PR Proof Card Markdown/SVG generation and knob catalog.</li>
 * </ul>
 */
public final class UiWorkbench implements AutoCloseable {

    private final Events events;
    private final TelemetryCollector telemetry;
    private final PolyglotRepoService repoService;
    private final ExecutorService runner;
    private final AtomicBoolean checkRunning = new AtomicBoolean(false);

    private volatile PolyglotRepoService.RepoHandle currentHandle;
    private volatile RepoAnalysis currentAnalysis;
    private volatile PolyglotRepoService.QuickCheckResult latestCheck;
    private volatile List<Map<String, Object>> latestSweepRows = List.of();
    private volatile Map<String, Object> lastProofEvent;
    private volatile PrProofCard.Card latestCard;
    /** The newest result is a proof (else a check). */
    private volatile boolean cardFromProof;
    private volatile StartArgs lastStart;
    /** A proof starts and stops the copies itself: stopping or starting something meanwhile would be blamed on the fix. */
    private volatile boolean proving;
    static final String PROVING = "DevBuddy is testing your app. Wait until it is finished.";
    private volatile int lastTargetP95Ms = 1000;
    private volatile String confirmedTestCommand = "";
    private volatile Approver approver;
    private volatile InsideLook inside;
    private final AtomicBoolean starting = new AtomicBoolean(false);
    /** The running app was started without tracing, for its times; DevBuddy can start it with tracing again. */
    private volatile boolean cleanStart;
    /** When the running app was started: code that changed later is not in it. */
    private volatile long startedAt;
    /** The person stopped the app, opened another or left since the check began: it must not start the app again. */
    private volatile boolean stopAsked;
    /** The pages of the last check that need a login; null before a check. */
    private volatile LoginCheck loginCheck;
    /** The test account in use; null: none. */
    private volatile TestLogin login;
    /** The test account of a running proof: not logged in itself, its copies are. */
    private volatile TestLogin proofLogin;
    /** Every test account tried since the app started: its log is cleaned of all of them until its last line. */
    private final List<TestLogin> tried = new java.util.concurrent.CopyOnWriteArrayList<>();

    public UiWorkbench(Events events, TelemetryCollector telemetry) {
        this(events, telemetry, new PolyglotRepoService());
    }

    public UiWorkbench(Events events, TelemetryCollector telemetry, PolyglotRepoService repoService) {
        this.events = events;
        this.telemetry = telemetry;
        this.repoService = repoService;
        this.runner = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "devbuddy-workbench");
            t.setDaemon(true);
            return t;
        });
        if (events != null) {
            events.watch((type, ev) -> {
                if ("proof".equals(type)) {
                    lastProofEvent = ev;
                    cardFromProof = true;
                } else if (("config".equals(type) || "target".equals(type)) && ev.get("targetP95Ms") instanceof Number n) {
                    lastTargetP95Ms = n.intValue();
                }
            });
        }
    }

    /** Who is asked before tracing packages are installed (the page's buttons). */
    void approver(Approver approver) {
        this.approver = approver;
    }

    public Map<String, Object> state() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("handle", currentHandle);
        out.put("analysis", currentAnalysis);
        out.put("runningApp", repoService.activeApp().orElse(null));
        out.put("testCommand", confirmedTestCommand);
        out.put("checkRunning", checkRunning.get());
        out.put("loggedIn", login != null);
        out.put("hasCheck", latestCheck != null);
        out.put("hasProof", lastProofEvent != null);
        out.put("knobs", ExperimentKnobs.catalogJson());
        return out;
    }

    /** Clones a Git URL or opens a local directory and runs universal multi-language analysis. */
    public Map<String, Object> cloneAndAnalyze(String source) throws IOException {
        if (source == null || source.isBlank()) {
            throw new IllegalArgumentException("Provide a Git URL or local repository path.");
        }
        if (proving || again) throw new IllegalArgumentException(PROVING);
        String trimmed = source.strip();
        String refusal = GitCloneService.refusal(trimmed); // before the address is shown anywhere
        if (refusal != null) throw new IllegalArgumentException(refusal);
        emitProgress("Cloning / opening " + trimmed + "...");
        PolyglotRepoService.RepoHandle handle = repoService.cloneOrOpenRepo(trimmed, this::emitProgress);
        currentHandle = handle;
        emitProgress("Analyzing stack, runtime, and endpoints in " + handle.name() + "...");
        RepoAnalysis analysis = repoService.analyzeRepo(handle.localPath());
        currentAnalysis = analysis;
        forgetLogin();
        loginCheck = null;
        inside = null;
        confirmedTestCommand = "";
        lastProofEvent = null;
        cardFromProof = false;
        lastStart = null;
        latestCheck = null;
        latestSweepRows = List.of();
        if (events != null) {
            events.emit("repo_analysis", Map.of("handle", handle, "analysis", analysis));
            events.emit("notice", Map.of("text", (handle.cloned() ? "Cloned " : "Opened ") + analysis.repoName()
                    + " [" + analysis.primaryLanguage() + " / " + analysis.primaryFramework() + "], " + analysis.pagesText() + "."));
            emitInitialAnalysisFlow(analysis);
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("ok", true);
        res.put("handle", handle);
        res.put("analysis", analysis);
        return res;
    }

    private boolean opened() {
        return currentAnalysis != null;
    }

    /** "Test a fix" of an opened repo; Java apps are proved in the chat. */
    private boolean notJava() {
        RepoAnalysis a = currentAnalysis;
        return a != null && !"java".equals(a.primaryLanguage());
    }

    /**
     * Start App is the person's yes to the start and test command shown. {@code countRows}: they also allowed
     * read-only row counts in the app's database.
     */
    public Map<String, Object> startOrAttach(boolean attachOnly, String command, String baseUrl, String healthPath,
                                             String testCommand, boolean countRows) {
        if (proving || again) return Map.of("ok", false, "why", PROVING);
        forgetLogin();
        RepoAnalysis before = currentAnalysis;
        if (attachOnly || !opened()) {
            inside = attachOnly && opened() ? InsideLook.off("DevBuddy didn't start this app, so it can't look inside its requests") : null;
            return startOrAttach(attachOnly, command, baseUrl, healthPath);
        }
        if (!starting.compareAndSet(false, true)) {
            return Map.of("ok", false, "why", "The app is already being started. If DevBuddy asked you something in the chat, answer that first.");
        }
        try {
            return startOther(before, command, baseUrl, healthPath, testCommand, countRows);
        } finally {
            starting.set(false);
        }
    }

    private Map<String, Object> startOther(RepoAnalysis before, String command, String baseUrl, String healthPath,
                                           String testCommand, boolean countRows) {
        return startOther(before, command, baseUrl, healthPath, testCommand, countRows, true, false);
    }

    /** {@code quiet}: a check starts the app again and says so itself; then nothing is installed either. */
    private Map<String, Object> startOther(RepoAnalysis before, String command, String baseUrl, String healthPath,
                                           String testCommand, boolean countRows, boolean trace, boolean quiet) {
        cleanStart = !trace;
        startedAt = System.currentTimeMillis();
        confirmedTestCommand = testCommand == null ? "" : testCommand.strip();
        lastStart = new StartArgs(before, command, baseUrl, healthPath, testCommand, countRows);
        AppStarter.Started s = AppStarter.start(repoService, before, command,
                baseUrl == null || baseUrl.isBlank() ? before.suggestedBaseUrl() : baseUrl.strip(),
                healthPath == null || healthPath.isBlank() ? before.healthPath() : healthPath.strip(),
                countRows, appLines(), quiet ? null : approver, Map.of(), trace);
        currentAnalysis = s.analysis();
        inside = s.failure() != null ? null : !trace ? InsideLook.off(CLEAN) : s.notTraced() != null ? InsideLook.off(s.notTraced())
                : InsideLook.on(repoService.paths(), s.analysis(), s.checkBegins());
        if (events != null) {
            events.emit("repo_app", Map.of("app", s.app()));
            if (s.failure() != null) events.emit("error", Map.of("text", s.failure()));
            else if (!quiet) events.emit("notice", Map.of("text", s.app().message()));
            if (!quiet && s.analysis() != before) {
                events.emit("repo_pages", Map.of("analysis", s.analysis()));
                emitInitialAnalysisFlow(s.analysis());
            }
            if (!quiet) for (String note : s.notes()) events.emit("notice", Map.of("text", note));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", s.app().ready());
        out.put("app", s.app());
        out.put("notes", s.notes());
        if (s.failure() != null) out.put("why", s.failure());
        return out;
    }

    private static final String CLEAN = "the last check started your app without tracing. To look inside its requests, press Start App again";

    /** A check is starting the person's app again. */
    private volatile boolean again;

    /** One more start of the person's Flask or Django app for one check: see {@link AppAgain}. */
    private final class Again implements AppAgain {
        private final TestLogin account;
        private final int starts;
        private Running now;

        private Again(TestLogin account) {
            this.account = account;
            this.starts = codeChanged() ? 2 : 1;
        }

        @Override
        public int starts() {
            return starts;
        }

        @Override
        public Running first() {
            if (now == null) now = starts == 2 ? start(true, account) : new Running(!cleanStart, inside, account);
            return now;
        }

        @Override
        public Running other() {
            now = start(!first().traced(), now.login());
            return now;
        }

        private Running start(boolean trace, TestLogin old) {
            TestLogin next = old == null ? null : old.again();
            if (stopAsked || old != null && next == null) throw new NotStarted(STOPPED_TEST, true);
            StartArgs how = lastStart;
            if (events != null) events.emit("notice", Map.of("text", trace ? "Starting your app again with tracing, to look inside the requests." : "Starting your app again without tracing, which would make the times longer."));
            again = true;
            try {
                forget();
                repoService.stopApp();
                if (!tried.isEmpty()) repoService.awaitLogEnd();
                if (events != null) {
                    Map<String, Object> none = new LinkedHashMap<>();
                    none.put("app", null);
                    events.emit("repo_app", none);
                }
                RepoProof.portFree(how.baseUrl() == null || how.baseUrl().isBlank() ? how.analysis().suggestedBaseUrl() : how.baseUrl().strip());
                boolean up = !stopAsked && Boolean.TRUE.equals(startOther(how.analysis(), how.command(), how.baseUrl(), how.healthPath(), how.testCommand(), how.countRows(), trace, true).get("ok"));
                if (stopAsked) {
                    stopNow();
                    throw new NotStarted(STOPPED_TEST, true);
                }
                if (!up) throw new NotStarted("Your app didn't start again, so there is no result.", false);
                String why = next == null ? null : logInAgain(next);
                if (stopAsked) {
                    stopNow();
                    throw new NotStarted(STOPPED_TEST, true);
                }
                if (why != null) throw new NotStarted("The login after the new start failed, so there is no result. DevBuddy doesn't try it again. " + why, false);
                return new Running(trace, inside, next);
            } finally {
                again = false;
                if (next != null && next != login) next.end();
            }
        }
    }

    /** The app at {@code baseUrl} for one check: with one more start when its times can be taken without tracing. */
    private AppAgain appFor(String baseUrl, TestLogin account) {
        RepoAnalysis a = currentAnalysis;
        InsideLook i = inside;
        PolyglotRepoService.RunningApp app = repoService.activeApp().orElse(null);
        boolean can = a != null && List.of("flask", "django").contains(a.primaryFramework()) && lastStart != null && app != null && app.managed()
                && sameAddress(app.baseUrl(), baseUrl) && (cleanStart || i != null && i.off() == null);
        return can ? new Again(account) : AppAgain.asItRuns(opened() ? i : null, account);
    }

    private static final java.util.Set<String> NOT_THE_CODE = java.util.Set.of("node_modules", "__pycache__", "site-packages", "venv", "env");

    /** Whether the running app is older than its code. */
    private boolean codeChanged() {
        boolean[] changed = {false};
        try {
            java.nio.file.Files.walkFileTree(currentAnalysis.repoPath(), new java.nio.file.SimpleFileVisitor<>() {
                @Override
                public java.nio.file.FileVisitResult preVisitDirectory(Path dir, java.nio.file.attribute.BasicFileAttributes at) {
                    String name = String.valueOf(dir.getFileName());
                    return !dir.equals(currentAnalysis.repoPath()) && (name.startsWith(".") || NOT_THE_CODE.contains(name))
                            ? java.nio.file.FileVisitResult.SKIP_SUBTREE : java.nio.file.FileVisitResult.CONTINUE;
                }

                @Override
                public java.nio.file.FileVisitResult visitFile(Path file, java.nio.file.attribute.BasicFileAttributes at) {
                    changed[0] = at.lastModifiedTime().toMillis() > startedAt && String.valueOf(file.getFileName()).matches("(?i).*\\.(?:py|html|jinja2?|j2|env)");
                    return changed[0] ? java.nio.file.FileVisitResult.TERMINATE : java.nio.file.FileVisitResult.CONTINUE;
                }

                @Override
                public java.nio.file.FileVisitResult visitFileFailed(Path file, IOException e) {
                    return java.nio.file.FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            return false;
        }
        return changed[0];
    }

    /** Before a Quick Check with a test login, because the app is started again and forgets who was logged in. */
    record LoginAgain(String page, int logins) implements Approver.Ask {
        @Override
        public String question() {
            String times = logins == 1 ? "once" : logins + " times";
            return "To check " + page + ", DevBuddy starts your app again " + times + (logins == 1 ? "" : ", because your code has changed since the start,")
                    + " and logs in with the test account " + times + (logins == 1 ? "" : ", once after each start")
                    + ". If a login fails, it stops and never tries again. Go on? [y/n] ";
        }
    }

    /** What one check of a page measured, with its label. */
    private record Checked(PolyglotRepoService.QuickCheckResult result, InsideLook.Seen seen) {}

    private static final java.util.regex.Pattern CALLS_LINE = java.util.regex.Pattern.compile("Each [^\n]*? made (?:about )?\\d+ database calls?\\.|Database calls could not be counted \\([^\n]*?\\)\\.");

    /** The times from the start without tracing, everything inside the requests from the one with it. */
    private Checked checkTwice(AppAgain app, PolyglotRepoService.QuickCheckRequest req, int targetMs, java.util.function.Consumer<PolyglotRepoService.QuickCheckProgress> live,
                               java.util.function.Consumer<String> say) throws AngioException {
        AppAgain.Running now = app.first();
        PolyglotRepoService.QuickCheckResult timed = null;
        PolyglotRepoService.QuickCheckResult judged = null;
        PolyglotRepoService.QuickCheckResult traced = null;
        InsideLook.Seen seen = InsideLook.NOTHING;
        Double calls = null;
        for (int i = 0; i < 2; i++) {
            if (i == 1) now = app.other();
            if (i == 1 || app.starts() == 2) warm(req, now.login());
            PolyglotRepoService.QuickCheckRequest mine = req.as(now.login());
            PolyglotRepoService.QuickCheckResult r;
            if (now.traced()) {
                say.accept("Looking inside the requests, with tracing...");
                r = traced = repoService.runQuickCheck(mine, null, now.inside().open(mine.method(), mine.path(), mine.baseUrl(), now.login()));
                if (!r.levels().isEmpty()) seen = InsideLook.measuredWithTracing(now.inside().seen());
                calls = now.inside().dbCalls();
            } else {
                say.accept("Measuring the times, without tracing...");
                r = timed = repoService.runQuickCheck(mine, live);
                // the waiting line is measured on this start too; what is known only later is asked below
                judged = traced != null && (calls == null || seen.problem()) ? timed : WaitingLine.judge(timed, targetMs, true, false);
            }
            if (stopAsked) throw new AppAgain.NotStarted(STOPPED_TEST, true);
            if (now.login() != null && now.login().ended()) throw new LoginLostException();
            if (r.levels().isEmpty()) return new Checked(r, InsideLook.NOTHING); // nothing answers there
        }
        if (calls == null || seen.problem()) judged = timed;
        java.util.regex.Matcher counted = CALLS_LINE.matcher(traced.summaryText());
        String line = !counted.find() ? null : counted.group().startsWith("Each") ? counted.group().replaceFirst("\\.$", ", measured with tracing.") : counted.group();
        return new Checked((line == null ? judged : judged.withSummary(CALLS_LINE.matcher(judged.summaryText()).replaceFirst(java.util.regex.Matcher.quoteReplacement(line))))
                .labelled(targetMs, seen.problem()), seen);
    }

    /** The first answers of a fresh start take long and count for nothing. */
    private void warm(PolyglotRepoService.QuickCheckRequest req, TestLogin account) throws LoginLostException {
        try (HttpClient http = com.proofix.agent.polyglot.PageLook.client()) {
            String path = PolyglotRepoService.sanitizePathParams(req.path());
            if (account != null && TestLogin.LOST.equals(account.open(path))) throw new LoginLostException();
            for (int i = 0; i < 2; i++) com.proofix.agent.polyglot.PageLook.at(http, req.baseUrl(), path, account);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** How the person started the app, to start it the same way after a proof. */
    private record StartArgs(RepoAnalysis analysis, String command, String baseUrl, String healthPath, String testCommand, boolean countRows) {}

    /** The local branches of a cloned or opened repo that isn't Java, newest first; null when the chat's own list counts. */
    List<String> branches() {
        RepoAnalysis a = currentAnalysis;
        if (a == null || !notJava()) return null;
        try {
            return new Git(a.repoPath(), repoService.paths().root().resolve("worktrees").resolve(".no-hooks"), System.getenv()).branches();
        } catch (Git.GitException e) {
            return List.of();
        }
    }

    /** True when "Test a fix" is about the opened repo, not the chat's app. */
    boolean provesHere() {
        return currentAnalysis != null && notJava();
    }

    /** "Test a fix" for the opened repo; the question comes before anything runs. */
    Map<String, Object> startProof(JsonNode body) {
        RepoAnalysis a = currentAnalysis;
        if (!checkRunning.compareAndSet(false, true)) return Map.of("accepted", false, "why", "DevBuddy is still busy with a check or a proof.");
        if (starting.get()) {
            checkRunning.set(false);
            return Map.of("accepted", false, "why", "The app is being started. Wait until it runs.");
        }
        List<String> addresses = new ArrayList<>();
        for (JsonNode n : body.path("addresses")) if (n.isTextual()) addresses.add(n.asText());
        int target = body.path("targetP95Ms").isInt() ? Math.max(50, Math.min(60_000, body.path("targetP95Ms").asInt())) : lastTargetP95Ms;
        List<Integer> levels = parseLevels(body).stream().distinct().sorted().toList();
        int seconds = body.path("secondsPerLevel").isInt() ? Math.max(2, Math.min(30, body.path("secondsPerLevel").asInt())) : RepoProof.SECONDS;
        String baseUrl = textOr(body, "baseUrl", a.suggestedBaseUrl()).strip();
        TestLogin known = login;
        TestLogin account = known != null && sameAddress(baseUrl, known.baseUrl()) ? known.again() : null;
        boolean mine = lastStart != null && repoService.activeApp().map(PolyglotRepoService.RunningApp::managed).orElse(false);
        RepoProof.Request q = new RepoProof.Request(textOr(body, "ref", ""), textOr(body, "method", "GET").toUpperCase(java.util.Locale.ROOT),
                textOr(body, "path", "/"), addresses, levels, seconds, target, textOr(body, "command", a.startCommandDisplay()),
                baseUrl, textOr(body, "healthPath", a.healthPath()), textOr(body, "testCommand", ""), account, account != null && mine);
        proving = true;
        proofLogin = account;
        runner.submit(() -> withoutOwnApp("proof", "Proving " + q.ref() + "...", stop ->
                new RepoProof(repoService, approver, this::emitProgress, System.getenv(), java.time.Clock.systemUTC()).run(a, q, stop)));
        return Map.of("accepted", true);
    }

    /** The pool sizes of the opened repo, for "Test a setting"; {@code why}: in words, when none can be tested. */
    Map<String, Object> settings() {
        RepoAnalysis a = currentAnalysis;
        List<PoolSetting> all = a == null ? List.of() : PoolTest.settings(a, System.getenv());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("settings", all.stream().filter(s -> s.variable() != null).map(PoolSetting::toJson).toList());
        PoolSetting fixed = all.stream().filter(s -> s.variable() == null).findFirst().orElse(null);
        String why = null;
        if (all.stream().noneMatch(s -> s.variable() != null)) {
            why = fixed != null ? "The pool size is written in the code (" + fixed.current() + ", " + fixed.file() + " line " + fixed.line()
                    + "). To test another one, let the app read it from an environment variable."
                    : "DevBuddy found no connection pool size in this app's code.";
        }
        out.put("why", why);
        return out;
    }

    /** "Test a setting" for the opened repo; the question comes before anything runs. */
    Map<String, Object> startSettingTest(JsonNode body) {
        RepoAnalysis a = currentAnalysis;
        if (a == null || !notJava()) return Map.of("accepted", false, "why", "Open a Flask or Django repo first.");
        if (!body.path("value").isInt()) return Map.of("accepted", false, "why", "Give the new value as a whole number.");
        if (!checkRunning.compareAndSet(false, true)) return Map.of("accepted", false, "why", "DevBuddy is still busy with a check or a proof.");
        if (starting.get()) {
            checkRunning.set(false);
            return Map.of("accepted", false, "why", "The app is being started. Wait until it runs.");
        }
        int target = body.path("targetP95Ms").isInt() ? Math.max(50, Math.min(60_000, body.path("targetP95Ms").asInt())) : lastTargetP95Ms;
        int seconds = body.path("secondsPerLevel").isInt() ? Math.max(2, Math.min(30, body.path("secondsPerLevel").asInt())) : RepoProof.SECONDS;
        PoolTest.Request q = new PoolTest.Request(textOr(body, "variable", ""), body.path("value").asInt(),
                textOr(body, "method", "GET").toUpperCase(java.util.Locale.ROOT), textOr(body, "path", "/"),
                parseLevels(body).stream().distinct().sorted().toList(), seconds, target, textOr(body, "command", a.startCommandDisplay()),
                textOr(body, "baseUrl", a.suggestedBaseUrl()).strip(), textOr(body, "healthPath", a.healthPath()));
        proving = true;
        runner.submit(() -> withoutOwnApp("setting_test", "Testing " + q.variable() + " = " + q.value() + "...", stop ->
                new PoolTest(repoService, approver, this::emitProgress, System.getenv()).run(a, q, stop)));
        return Map.of("accepted", true);
    }

    /** Runs {@code work} with the person's own app stopped once it asks for that, and starts the app again afterwards. */
    private void withoutOwnApp(String event, String busy, java.util.function.Function<Runnable, Map<String, Object>> work) {
        StartArgs again = lastStart;
        TestLogin account = proofLogin;
        boolean[] stopped = {false};
        Power.Source[] before = {null}; // null: nothing was measured
        try {
            Map<String, Object> result = work.apply(() -> {
                if (events != null) events.emit("busy", Map.of("busy", true, "text", busy));
                boolean mine = repoService.activeApp().map(PolyglotRepoService.RunningApp::managed).orElse(false);
                if (mine) {
                    stopNow();
                    stopped[0] = true;
                }
                before[0] = Power.now();
            });
            if (events != null) events.emit(event, before[0] == null ? result
                    : withLine(withLine(result, Power.note(before[0], Power.now())), com.proofix.agent.app.FullSpeed.line()));
        } catch (RuntimeException e) {
            if (events != null) events.emit("error", Map.of("text", "The test failed: " + e.getClass().getSimpleName()));
        } finally {
            if (stopped[0] && again != null) {
                emitProgress("Starting your own app again...");
                boolean up = Boolean.TRUE.equals(startOther(again.analysis(), again.command(), again.baseUrl(), again.healthPath(), again.testCommand(), again.countRows()).get("ok"));
                if (account != null && up) logInAgain(account);
            }
            if (account != null && account != login) account.end();
            proofLogin = null;
            proving = false;
            checkRunning.set(false);
            if (events != null) events.emit("busy", Map.of("busy", false, "text", ""));
        }
    }

    /** The result with one more line, such as the battery note; the verdict stays as computed. */
    static Map<String, Object> withLine(Map<String, Object> result, String note) {
        if (note == null) return result;
        Map<String, Object> out = new LinkedHashMap<>(result);
        List<Object> lines = new ArrayList<>();
        if (result.get("lines") instanceof List<?> l) lines.addAll(l);
        lines.add(note);
        out.put("lines", lines);
        return out;
    }

    /** Starts the detected app (or custom command) or attaches to an already-running URL. */
    public Map<String, Object> startOrAttach(boolean attachOnly, String command, String baseUrl, String healthPath) {
        String resolvedHealth = (healthPath != null && !healthPath.isBlank()) ? healthPath.strip()
                : (currentAnalysis != null && currentAnalysis.healthPath() != null ? currentAnalysis.healthPath() : "/");
        String resolvedUrl = (baseUrl != null && !baseUrl.isBlank()) ? baseUrl.strip()
                : (currentAnalysis != null && currentAnalysis.suggestedBaseUrl() != null
                ? currentAnalysis.suggestedBaseUrl() : "http://127.0.0.1:8080");

        PolyglotRepoService.RunningApp app;
        if (attachOnly) {
            app = repoService.attachApp(resolvedUrl, resolvedHealth);
        } else {
            PolyglotRepoService.StartAppRequest req;
            Path repoPath = currentHandle != null ? currentHandle.localPath()
                    : (currentAnalysis != null ? currentAnalysis.repoPath() : Path.of("").toAbsolutePath());
            if (command != null && !command.isBlank()) {
                req = PolyglotRepoService.StartAppRequest.custom(repoPath, command.strip(), resolvedUrl, resolvedHealth);
            } else if (currentAnalysis != null) {
                req = PolyglotRepoService.StartAppRequest.fromAnalysis(currentAnalysis);
            } else {
                throw new IllegalArgumentException("Clone/scan a repo or enter a start command first.");
            }
            app = repoService.startApp(req, appLines());
        }
        if (events != null) {
            events.emit("repo_app", Map.of("app", app));
            events.emit("notice", Map.of("text", app.message()));
        }
        return Map.of("ok", app.ready(), "app", app);
    }

    public Map<String, Object> stopApp() {
        if (!proving) stopAsked = true;
        return proving ? Map.of("ok", false, "stopped", false, "why", PROVING) : stopNow();
    }

    private Map<String, Object> stopNow() {
        if (login != null && repoService.activeApp().map(a -> !a.managed()).orElse(false)) { // the person's own program goes on
            forget();
            return Map.of("ok", true, "stopped", false, "forgot", true);
        }
        forget();
        boolean stopped = repoService.stopApp();
        if (!tried.isEmpty()) repoService.awaitLogEnd();
        if (events != null) {
            Map<String, Object> ev = new LinkedHashMap<>();
            ev.put("app", null);
            events.emit("repo_app", ev);
            if (stopped) events.emit("notice", Map.of("text", "Managed app stopped."));
        }
        return Map.of("ok", true, "stopped", stopped);
    }

    private static final java.util.regex.Pattern LOAD_INTENT = java.util.regex.Pattern.compile(
            "(?i)\\b(test|check|chek|load|benchmark|stress|run|users?|concurrent|latency|p95|rps|throughput|endpoint|selected|handle|break|capacity|scale|perf|performance|probe)\\b");
    private static final java.util.regex.Pattern ALL_ENDPOINTS_INTENT = java.util.regex.Pattern.compile(
            "(?i)\\b(all\\s+endpoints?|every\\s+endpoint|sweep|all\\s+routes?|all\\s+apis?)\\b");

    public boolean hasClonedRepo() {
        return currentAnalysis != null;
    }

    /** Returns true whenever a polyglot repo is active so every chat message stays on the cloned repo. */
    public boolean shouldHandleChatQuestion(String question) {
        return hasClonedRepo() && question != null && !question.isBlank();
    }

    /** Builds a sensible step-up ramp up to N users if the question mentions a user count (e.g. "100 users"). */
    static List<Integer> extractRampFromQuestion(String question) {
        long n = Capacity.users(question);
        if (n <= 0) return List.of();
        if (n > Capacity.MOST) return Capacity.LEVELS; // see Capacity: far fewer users at once can answer it
        int cap = (int) n;
        if (cap <= 5) return List.of(cap);
        if (cap <= 15) return List.of(Math.max(1, cap / 2), cap);
        int s1 = Math.max(5, cap / 10);
        int s2 = Math.max(s1 + 1, cap / 4);
        int s3 = Math.max(s2 + 1, cap / 2);
        List<Integer> ramp = new ArrayList<>();
        ramp.add(s1);
        if (s2 < cap) ramp.add(s2);
        if (s3 < cap && s3 > s2) ramp.add(s3);
        ramp.add(cap);
        return ramp;
    }

    /** Routes a chat question to All-Endpoints Sweep, selected-endpoint Quick Check, or cloned-repo optimization advice. */
    public Map<String, Object> handleChatQuestion(String question, JsonNode context) {
        if (ALL_ENDPOINTS_INTENT.matcher(question).find()) {
            return startCheckAll(context, question);
        }
        if (!LOAD_INTENT.matcher(question).find()) {
            if (events != null) {
                events.emit("user", Map.of("text", question));
                events.emit("agent", Map.of("text", formatPolyglotAdvice(question)));
            }
            return Map.of("accepted", true, "mode", "advice");
        }
        String refusal = notConnected(context);
        if (refusal == null) refusal = writeRefusal(context);
        if (refusal != null) return Map.of("accepted", false, "why", refusal);
        if (!checkRunning.compareAndSet(false, true)) {
            return Map.of("accepted", false, "why", "A Quick Check is already running.");
        }
        String baseUrl = address(context);
        String defaultPath = currentAnalysis != null && currentAnalysis.healthPath() != null ? currentAnalysis.healthPath() : "/";
        String method = textOr(context, "method", "GET").toUpperCase();
        String path = textOr(context, "path", defaultPath);
        String reqBody = textOr(context, "body", null);
        int targetMs = context != null && context.path("targetP95Ms").isInt() ? context.path("targetP95Ms").asInt() : lastTargetP95Ms;
        if (targetMs >= 50 && targetMs <= 60_000) {
            lastTargetP95Ms = targetMs;
            telemetry.setTargetP95Ms(targetMs);
        }
        List<Integer> fromQuestion = extractRampFromQuestion(question);
        List<Integer> levels = !fromQuestion.isEmpty() ? fromQuestion : parseLevels(context);
        int secondsPerLevel = context != null && context.path("secondsPerLevel").isInt()
                ? Math.max(2, Math.min(30, context.path("secondsPerLevel").asInt())) : 5;

        PolyglotRepoService.QuickCheckRequest req = new PolyglotRepoService.QuickCheckRequest(
                baseUrl, method, path, reqBody, levels, secondsPerLevel);
        String pageLabel = method + " " + path;

        if (events != null) {
            events.emit("user", Map.of("text", question));
            events.emit("busy", Map.of("busy", true, "text", "Testing " + pageLabel + " (" + levels + " users)..."));
        }
        long wanted = Capacity.sustained(question);
        runner.submit(() -> runCheckAsync(req, pageLabel, targetMs, true, wanted));
        return Map.of("accepted", true, "page", pageLabel, "baseUrl", baseUrl, "levels", levels);
    }

    /** The command of the app DevBuddy started; null when it was attached to. */
    private String startedWith() {
        return repoService.activeApp().filter(PolyglotRepoService.RunningApp::managed).map(PolyglotRepoService.RunningApp::startCommandDisplay).orElse(null);
    }

    private String address(JsonNode body) {
        return textOr(body, "baseUrl", repoService.activeApp().map(PolyglotRepoService.RunningApp::baseUrl)
                .orElse(currentAnalysis != null ? currentAnalysis.suggestedBaseUrl() : "http://127.0.0.1:8080"));
    }

    /**
     * Requests go only to an app DevBuddy started or was attached to: when a start fails, another program of the
     * person's may answer at the same address. Null when it may be tested.
     */
    private String notConnected(JsonNode body) {
        if (!opened()) return null;
        String url = address(body);
        PolyglotRepoService.RunningApp app = repoService.activeApp().orElse(null);
        if (app == null) {
            return com.proofix.agent.app.ReadyCheck.portBusy(url)
                    ? "DevBuddy didn't start the program that answers at " + url + ", so it doesn't test it. Start your app, or press Attach if that program is your app."
                    : "Nothing answers at " + url + ". Start your app first, then check again.";
        }
        return sameAddress(app.baseUrl(), url) ? null
                : "DevBuddy is connected to " + app.baseUrl() + ", not to " + url + ". Start or attach to the app at that address first.";
    }

    static boolean sameAddress(String a, String b) {
        try {
            java.net.URI x = java.net.URI.create(a.strip());
            java.net.URI y = java.net.URI.create(b.strip());
            return x.getPort() == y.getPort() && host(x).equals(host(y));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static String host(java.net.URI u) {
        String h = String.valueOf(u.getHost()).toLowerCase(java.util.Locale.ROOT);
        return h.equals("localhost") ? "127.0.0.1" : h;
    }

    /** Why the page chosen in {@code body} must not get requests (it changes data and was not allowed), or null. */
    private static String writeRefusal(JsonNode body) {
        String method = textOr(body, "method", "GET");
        String path = textOr(body, "path", "/");
        if (RealAddresses.logsOut(path)) return "DevBuddy never opens a logout page.";
        String why = WritePages.from(body).refusal(method, path);
        return why == null ? null : method.strip().toUpperCase() + " " + path + " " + why;
    }

    /** The one warning before a page that Check All never opens. */
    record OpenAnyway(String page, String load) implements Approver.Ask {
        @Override
        public String question() {
            return "Opening this page may change something in your test data. " + page + " would be opened many times (" + load + "). Test it anyway? [y/n] ";
        }
    }

    /** Null when the page may be opened, else what to say. */
    private String mayOpen(PolyglotRepoService.QuickCheckRequest q, long wanted) {
        if (!"GET".equals(q.method()) || !RealAddresses.pageActs(q.path().split("[?#]", 2)[0])) return null;
        String load = wanted > 0 ? "the traffic of " + Sustain.number(wanted) + " users"
                : q.levels().stream().map(String::valueOf).collect(java.util.stream.Collectors.joining(", ")) + (q.levels().equals(List.of(1)) ? " user, " : " users, ") + q.secondsPerLevel() + " s each";
        Approver a = approver;
        return a != null && a.approve(new OpenAnyway("GET " + q.path(), load)) ? null : "You said no, so this page was not opened.";
    }

    /** Starts an asynchronous Quick Check load test and streams live progress into TelemetryCollector. */
    public Map<String, Object> startQuickCheck(JsonNode body) {
        String refusal = notConnected(body);
        if (refusal == null) refusal = writeRefusal(body);
        if (refusal != null) return Map.of("accepted", false, "why", refusal);
        if (!checkRunning.compareAndSet(false, true)) {
            return Map.of("accepted", false, "why", "A Quick Check is already running.");
        }
        String baseUrl = address(body);
        String method = textOr(body, "method", "GET").toUpperCase();
        String path = textOr(body, "path", currentAnalysis != null && currentAnalysis.healthPath() != null ? currentAnalysis.healthPath() : "/");
        String reqBody = textOr(body, "body", null);
        int targetMs = body != null && body.path("targetP95Ms").isInt() ? body.path("targetP95Ms").asInt() : lastTargetP95Ms;
        if (targetMs >= 50 && targetMs <= 60_000) {
            lastTargetP95Ms = targetMs;
            telemetry.setTargetP95Ms(targetMs);
        }
        List<Integer> levels = parseLevels(body);
        int secondsPerLevel = body != null && body.path("secondsPerLevel").isInt()
                ? Math.max(2, Math.min(30, body.path("secondsPerLevel").asInt())) : 5;

        PolyglotRepoService.QuickCheckRequest req = new PolyglotRepoService.QuickCheckRequest(
                baseUrl, method, path, reqBody, levels, secondsPerLevel);
        String pageLabel = method + " " + path;

        runner.submit(() -> runCheckAsync(req, pageLabel, targetMs, false));
        return Map.of("accepted", true, "page", pageLabel, "baseUrl", baseUrl);
    }

    /**
     * Probes the discovered endpoints on this machine and load-tests top healthy GET endpoints without stopping on
     * 401/403. Endpoints that change data are listed as skipped unless {@link WritePages} allows them.
     */
    public Map<String, Object> startCheckAll(JsonNode body, String chatQuestion) {
        String baseUrl = address(body);
        if (baseUrl.endsWith("/")) baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
        try {
            LoopbackGuard.check(baseUrl);
        } catch (AngioException e) {
            return Map.of("accepted", false, "why", e.getMessage());
        }
        String refusal = notConnected(body);
        if (refusal != null) return Map.of("accepted", false, "why", refusal);
        if (!com.proofix.agent.app.ReadyCheck.portBusy(baseUrl)) {
            return Map.of("accepted", false, "why", "Nothing answers at " + baseUrl + ". Start your app first, then check all pages.");
        }
        if (!checkRunning.compareAndSet(false, true)) {
            return Map.of("accepted", false, "why", "A check is already running.");
        }
        WritePages writePages = WritePages.from(body);
        int targetMs = body != null && body.path("targetP95Ms").isInt() ? body.path("targetP95Ms").asInt() : lastTargetP95Ms;
        if (targetMs >= 50 && targetMs <= 60_000) {
            lastTargetP95Ms = targetMs;
            telemetry.setTargetP95Ms(targetMs);
        }
        List<PolyglotEndpoint> endpoints = (currentAnalysis != null && !currentAnalysis.endpoints().isEmpty())
                ? currentAnalysis.endpoints()
                : List.of(new PolyglotEndpoint("GET", "/", "", 0, "generic", ""));
        List<Integer> levels = parseLevels(body);

        if (events != null) {
            if (chatQuestion != null && !chatQuestion.isBlank()) {
                events.emit("user", Map.of("text", chatQuestion));
            }
            events.emit("busy", Map.of("busy", true, "text", "Sweeping " + endpoints.size() + " endpoints..."));
            events.emit("notice", Map.of("text", "Starting All-Endpoints Sweep across " + endpoints.size() + " endpoints..."));
            events.emit("sweep_start", Map.of("total", endpoints.size(), "baseUrl", baseUrl, "targetP95Ms", targetMs));
        }
        String finalBaseUrl = baseUrl;
        runner.submit(() -> runCheckAllAsync(finalBaseUrl, endpoints, targetMs, levels, writePages, chatQuestion != null));
        return Map.of("accepted", true, "total", endpoints.size(), "baseUrl", baseUrl);
    }

    private void runCheckAllAsync(String baseUrl, List<PolyglotEndpoint> endpoints, int targetMs,
                                  List<Integer> levels, WritePages writePages, boolean fromChat) {
        telemetry.resetLoadTest("ALL (" + endpoints.size() + " endpoints)");
        List<Map<String, Object>> rows = new ArrayList<>();
        boolean loginRules = opened();
        Map<String, String> loginAt = new java.util.HashMap<>();
        try {
            Power.Source before = Power.now();
            HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(3))
                    .followRedirects(HttpClient.Redirect.NEVER).proxy(HttpClient.Builder.NO_PROXY).build();
            int total = endpoints.size();
            RealAddresses real = loginRules ? realAddresses(baseUrl, endpoints) : RealAddresses.NONE;
            for (int i = 0; i < total; i++) {
                PolyglotEndpoint ep = endpoints.get(i);
                String method = ep.method();
                String known = "GET".equals(method) ? real.of(ep.path()) : null;
                String path = known != null ? known : PolyglotRepoService.sanitizePathParams(ep.path());
                boolean madeUp = loginRules && known == null && RealAddresses.needsOne(ep.path());
                String endpointLabel = method + " " + path;
                int httpCode = 0;
                double probeMs = 0.0;
                String status;
                boolean needsLogin = false;
                boolean sentOn = false;
                String skipped = writePages.refusal(method, ep.path());
                boolean mayChange = skipped == null && (RealAddresses.pageActs(ep.path()) || known != null && RealAddresses.acts(known));
                if (mayChange) skipped = RealAddresses.MAY_CHANGE;
                if (skipped != null) {
                    status = "SKIPPED";
                } else try {
                    HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(baseUrl + path))
                            .timeout(Duration.ofSeconds(3));
                    if ("POST".equals(method) || "PUT".equals(method) || "PATCH".equals(method)) {
                        rb.header("Content-Type", "application/json")
                                .method(method, HttpRequest.BodyPublishers.ofString("{}"));
                    } else if ("GET".equals(method) || "DELETE".equals(method) || "HEAD".equals(method)) {
                        rb.method(method, HttpRequest.BodyPublishers.noBody());
                    } else {
                        rb.method("GET", HttpRequest.BodyPublishers.noBody());
                    }
                    long t0 = System.nanoTime();
                    HttpResponse<java.io.InputStream> resp = client.send(rb.build(), HttpResponse.BodyHandlers.ofInputStream());
                    String text = LoginGate.text(resp.body());
                    probeMs = Math.round(((System.nanoTime() - t0) / 1_000_000.0) * 10.0) / 10.0;
                    httpCode = resp.statusCode();
                    needsLogin = loginRules && LoginGate.asksForLogin(httpCode, resp.headers().firstValue("Location").orElse(null), text, URI.create(baseUrl + path));
                    sentOn = !needsLogin && LoginGate.heldBack(httpCode, LoginGate.first(text));
                    if (needsLogin) {
                        String to = LoginGate.address(httpCode, resp.headers().firstValue("Location").orElse(null), text, URI.create(baseUrl + path));
                        if (to != null) loginAt.putIfAbsent(path, URI.create(baseUrl + path).resolve(to.strip()).toString());
                        status = "AUTH";
                        probeMs = 0.0; // the time of a login redirect is not the page's time
                    } else if (httpCode >= 200 && httpCode < 400) {
                        status = probeMs > targetMs ? "DEGRADED" : "PASS";
                    } else if (httpCode == 400 || httpCode == 422) {
                        status = "SCHEMA";
                    } else if (httpCode == 401 || httpCode == 403) {
                        status = "AUTH";
                    } else if (httpCode == 404 && madeUp) {
                        status = NO_ADDRESS; // nobody says that the page is broken
                        probeMs = 0.0;
                    } else if (httpCode == 404 || httpCode == 405) {
                        status = "NOT_FOUND";
                    } else {
                        status = "ERROR";
                    }
                } catch (IOException | InterruptedException | RuntimeException ex) {
                    if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
                    status = "ERROR";
                }

                Map<String, Object> row = new LinkedHashMap<>();
                row.put("endpoint", endpointLabel);
                row.put("method", method);
                row.put("path", path);
                row.put("page", ep.path());
                row.put("status", status);
                row.put("httpCode", httpCode);
                row.put("probeMs", probeMs);
                row.put("p95Ms", probeMs);
                row.put("rps", 0.0);
                if (skipped != null) row.put("note", skipped);
                if (mayChange) row.put("mayChange", true);
                if (sentOn) row.put("sentOn", true);
                if (NO_ADDRESS.equals(status)) row.put("note", "not tested: DevBuddy found no real address for " + ep.path());
                if (needsLogin) {
                    row.put("login", true);
                    row.put("note", LoginGate.PAGE);
                }
                row.put("errorRatePct", skipped != null || NO_ADDRESS.equals(status) || (httpCode >= 200 && httpCode < 400) || httpCode == 400 || httpCode == 422 || httpCode == 401 || httpCode == 403 ? 0.0 : 100.0);
                row.put("loadTested", false);
                rows.add(row);

                if (skipped == null && !needsLogin && !NO_ADDRESS.equals(status)) telemetry.updateLiveLoad(endpointLabel, 1, 0.0, probeMs, probeMs, probeMs, probeMs,
                        (double) row.get("errorRatePct"), i + 1L, "ERROR".equals(status) ? 1L : 0L, "probing");
                if (events != null) {
                    events.emit("sweep_progress", Map.of(
                            "done", i + 1, "total", total, "phase", "probing", "row", new LinkedHashMap<>(row)));
                }
            }

            List<Map<String, Object>> candidates = new ArrayList<>();
            for (Map<String, Object> r : rows) {
                int code = ((Number) r.get("httpCode")).intValue();
                if (code >= 200 && code < 400 && "GET".equals(r.get("method")) && !r.containsKey("login")) {
                    candidates.add(r);
                }
            }
            candidates.sort((a, b) -> Double.compare(((Number) b.get("probeMs")).doubleValue(), ((Number) a.get("probeMs")).doubleValue()));
            int loadLimit = Math.min(6, candidates.size());
            int loadUsers = levels.isEmpty() ? 10 : Math.min(50, levels.get(0));

            for (int i = 0; i < loadLimit; i++) {
                Map<String, Object> row = candidates.get(i);
                String epLabel = (String) row.get("endpoint");
                String method = (String) row.get("method");
                String path = (String) row.get("path");
                try {
                    PolyglotRepoService.QuickCheckRequest qReq = new PolyglotRepoService.QuickCheckRequest(
                            baseUrl, method, path, null, List.of(loadUsers), 2);
                    PolyglotRepoService.QuickCheckResult res = repoService.runQuickCheck(qReq, prog -> {
                        double errPct = prog.requests() > 0 ? (prog.errors() * 100.0) / prog.requests() : 0.0;
                        telemetry.updateLiveLoad(epLabel, prog.users(), prog.rps(), prog.avgMs(),
                                prog.p50Ms(), prog.p95Ms(), prog.p99Ms(),
                                errPct, prog.requests(), prog.errors(), "loading");
                    });
                    double p95 = res.peakP95Ms();
                    double rps = res.peakRps();
                    double errPct = res.totalRequests() > 0 ? Math.round((res.totalErrors() * 1000.0) / res.totalRequests()) / 10.0 : 0.0;
                    String newStatus = (p95 > targetMs || errPct >= 1.0) ? "DEGRADED" : "PASS";
                    row.put("p95Ms", Math.round(p95 * 10.0) / 10.0);
                    row.put("rps", Math.round(rps * 10.0) / 10.0);
                    row.put("errorRatePct", errPct);
                    row.put("loadTested", true);
                    row.put("status", newStatus);
                    emitSweepFanoutFlow(baseUrl, rows, loadUsers, targetMs);
                } catch (AngioException | RuntimeException ignored) {
                    row.put("status", "ERROR");
                }
                if (events != null) {
                    events.emit("sweep_progress", Map.of(
                            "done", i + 1, "total", loadLimit, "phase", "loading", "row", new LinkedHashMap<>(row)));
                }
            }

            rows.sort(Comparator
                    .comparingInt((Map<String, Object> r) -> sweepRank((String) r.get("status")))
                    .thenComparing((Map<String, Object> a, Map<String, Object> b) ->
                            Double.compare(((Number) b.get("p95Ms")).doubleValue(), ((Number) a.get("p95Ms")).doubleValue())));

            int passed = 0;
            int degraded = 0;
            int schemaRequired = 0;
            int authRequired = 0;
            int skippedWrites = 0;
            int mayChange = 0;
            int noAddress = 0;
            int errors = 0;
            for (Map<String, Object> r : rows) {
                String st = (String) r.get("status");
                if ("PASS".equals(st)) passed++;
                else if ("DEGRADED".equals(st)) degraded++;
                else if ("SCHEMA".equals(st)) schemaRequired++;
                else if ("AUTH".equals(st)) authRequired++;
                else if (r.containsKey("mayChange")) mayChange++;
                else if ("SKIPPED".equals(st)) skippedWrites++;
                else if (NO_ADDRESS.equals(st)) noAddress++;
                else errors++;
            }

            latestSweepRows = List.copyOf(rows);
            LoginCheck needing = LoginCheck.of(baseUrl, endpoints, latestSweepRows, loginAt, targetMs);
            loginCheck = needing;
            telemetry.markLoadFinished();
            String power = Power.note(before, Power.now());
            emitSweepFanoutFlow(baseUrl, rows, loadUsers, targetMs);
            if (events != null) {
                Map<String, Object> doneEv = new LinkedHashMap<>();
                doneEv.put("total", rows.size());
                doneEv.put("passed", passed);
                doneEv.put("degraded", degraded);
                doneEv.put("schemaRequired", schemaRequired);
                doneEv.put("authRequired", authRequired);
                doneEv.put("skipped", skippedWrites);
                doneEv.put("mayChange", mayChange);
                doneEv.put("noAddress", noAddress);
                doneEv.put("errors", errors);
                doneEv.put("loadTested", loadLimit);
                doneEv.put("rows", rows);
                if (needing.note() != null) {
                    doneEv.put("needLogin", needing.needLogin());
                    doneEv.put("loginNote", needing.note());
                    doneEv.put("canLogIn", needing.canLogIn() && login == null);
                }
                if (power != null) doneEv.put("power", power);
                events.emit("sweep_done", doneEv);

                String summaryLine = "Sweep complete: " + rows.size() + " endpoints ("
                        + passed + " PASS, " + degraded + " DEGRADED, " + schemaRequired + " SCHEMA, "
                        + authRequired + " AUTH, " + (skippedWrites + mayChange) + " SKIPPED, " + (noAddress == 0 ? "" : noAddress + " without a real address, ") + errors + " ERROR)";
                events.emit("verdict", Map.of(
                        "page", "ALL (" + rows.size() + " endpoints)",
                        "missed", degraded > 0 || errors > 0,
                        "line", summaryLine));
                if (fromChat || !rows.isEmpty()) {
                    events.emit("agent", Map.of("text", (needing.note() == null ? "" : needing.note() + "\n") + formatSweepSummary(rows, passed, degraded, schemaRequired, authRequired, skippedWrites, mayChange, noAddress, errors, loadLimit, baseUrl, targetMs)
                            + (power == null ? "" : "\n" + power) + "\n" + com.proofix.agent.app.FullSpeed.line()));
                }
            }
            TestLogin account = login;
            if (account != null && needing.needLogin() > 0) { // logged in before: no second login
                repoService.cleanLog(this::withoutSecrets, this::forgetTried);
                try {
                    lookAgain(needing, account);
                } finally {
                    repoService.goLog();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            telemetry.markLoadFinished();
            if (events != null) {
                events.emit("error", Map.of("text", "Endpoint sweep failed: " + e.getMessage()));
            }
        } finally {
            checkRunning.set(false);
            if (events != null) {
                events.emit("busy", Map.of("busy", false, "text", ""));
            }
        }
    }

    /** How "What could break my app?" reaches the AI; tests put a scripted one here. */
    private volatile java.util.function.Supplier<QuestionRun.Ai> questionAi = UiWorkbench::gemini;

    void questionAi(java.util.function.Supplier<QuestionRun.Ai> ai) {
        this.questionAi = ai;
    }

    private static QuestionRun.Ai gemini() {
        String name = QuestionRun.model(System::getenv);
        com.proofix.agent.ApiKey key = com.proofix.agent.ApiKey.read(System::getenv).orElse(null);
        return new QuestionRun.Ai(key == null ? null : com.proofix.agent.DevBuddyAgent.geminiOnce(name, key), name,
                com.proofix.agent.model.RetryingLlm.Sleeper.REAL, io.reactivex.rxjava3.schedulers.Schedulers.computation(),
                new com.proofix.agent.chats.Redact(System.getenv(com.proofix.agent.ApiKey.ENV)));
    }

    /**
     * "What could break my app?" for a Flask or Django app that DevBuddy started. {@code namesOnly} in {@code body}: sends
     * no facts, only to compare (benchmark/questions.py).
     */
    Map<String, Object> startQuestions(JsonNode body) {
        RepoAnalysis a = currentAnalysis;
        if (a == null) return Map.of("accepted", false, "why", "Open your app first.");
        if (!List.of("flask", "django").contains(a.primaryFramework())) return Map.of("accepted", false, "why", "This works for Flask and Django apps only so far.");
        if (proving) return Map.of("accepted", false, "why", PROVING);
        PolyglotRepoService.RunningApp app = repoService.activeApp().orElse(null);
        if (app == null || !app.managed()) {
            return Map.of("accepted", false, "why", "This works only for an app that DevBuddy started, because only then it can look inside. Press Start App first.");
        }
        if (!checkRunning.compareAndSet(false, true)) return Map.of("accepted", false, "why", "A check is already running.");
        TestLogin known = login;
        TestLogin account = known != null && !known.ended() && sameAddress(app.baseUrl(), known.baseUrl()) ? known : null;
        stopAsked = false;
        boolean namesOnly = body.path("namesOnly").asBoolean(false);
        runner.submit(() -> askQuestions(a, app, account, namesOnly));
        return Map.of("accepted", true, "baseUrl", app.baseUrl());
    }

    private void askQuestions(RepoAnalysis a, PolyglotRepoService.RunningApp app, TestLogin account, boolean namesOnly) {
        Map<String, Object> done;
        if (events != null) events.emit("busy", Map.of("busy", true, "text", "Looking for what could break your app..."));
        try {
            String at = java.net.URI.create(app.baseUrl()).getAuthority();
            Power.Source before = Power.now();
            done = new QuestionRun(repoService, appFor(app.baseUrl(), account), account == null ? app.baseUrl() : account.baseUrl(), account, approver, questionAi.get(), java.time.Clock.systemDefaultZone(),
                    () -> stopAsked || repoService.activeApp().isEmpty(),
                    text -> !withoutSecrets(text).equals(text) || text.contains(at) || text.contains("127.0.0.1") || text.contains("localhost"),
                    (type, fields) -> {
                        if (events != null) events.emit(type, fields);
                    }).run(a.endpoints(), namesOnly);
            String power = done.containsKey("pages") ? Power.note(before, Power.now()) : null;
            if (power != null) done.put("power", power);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            done = Map.of("trouble", "DevBuddy was stopped.");
        } catch (RuntimeException e) {
            done = Map.of("trouble", "DevBuddy couldn't finish (" + e.getClass().getSimpleName() + ").");
        } finally {
            checkRunning.set(false);
            if (events != null) events.emit("busy", Map.of("busy", false, "text", ""));
        }
        if (events != null) events.emit("questions_done", done);
    }

    /**
     * Logs in with a test account and looks again at the pages that asked for a login. The person's press on the button is
     * the yes to the one login that is sent.
     */
    Map<String, Object> startLogin(JsonNode body) {
        String user = body.path("user").asText("").strip();
        String password = body.path("password").asText("");
        if (!body.path("testAccount").isBoolean() || !body.path("testAccount").asBoolean()) {
            return Map.of("accepted", false, "why", "Tick \"This is a test account\" first.");
        }
        if (user.isEmpty() || password.isEmpty() || user.length() > 300 || password.length() > 300) {
            return Map.of("accepted", false, "why", "Give the email or username and the password of a test account.");
        }
        if (proving) return Map.of("accepted", false, "why", PROVING);
        LoginCheck pages = loginCheck;
        if (pages == null || !pages.canLogIn()) return Map.of("accepted", false, "why", "Check all pages first, so DevBuddy finds the login page.");
        PolyglotRepoService.RunningApp app = repoService.activeApp().orElse(null);
        if (app == null || !sameAddress(app.baseUrl(), pages.baseUrl())) return Map.of("accepted", false, "why", "Your app isn't running at " + pages.baseUrl() + ".");
        if (!checkRunning.compareAndSet(false, true)) return Map.of("accepted", false, "why", "A check is already running.");
        TestLogin account;
        try {
            account = new TestLogin(pages.baseUrl(), user, password);
        } catch (AngioException e) {
            checkRunning.set(false);
            return Map.of("accepted", false, "why", e.getMessage());
        }
        runner.submit(() -> logIn(pages, account));
        return Map.of("accepted", true);
    }

    private void logIn(LoginCheck pages, TestLogin account) {
        if (events != null) events.emit("busy", Map.of("busy", true, "text", "Logging in with the test account..."));
        try {
            TestLogin old = login;
            if (old != null) old.end();
            login = account;
            tried.add(account);
            repoService.cleanLog(this::withoutSecrets, this::forgetTried);
            String why = account.logIn(pages.loginPages(), pages.asked());
            if (account.ended()) why = STOPPED_LOGIN;
            if (why != null) {
                dropLogin();
                loginDone(why, null);
                return;
            }
            if (events != null) events.emit("login_state", Map.of("loggedIn", true));
            lookAgain(pages, account);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            dropLogin();
            loginDone("The login failed (" + e.getClass().getSimpleName() + "). Nothing was tested.", null);
        } finally {
            repoService.goLog();
            checkRunning.set(false);
            if (events != null) events.emit("busy", Map.of("busy", false, "text", ""));
        }
    }

    /** The person's own app was started again, so its login is gone. A question announced this login. Null when it worked, else why not. */
    private String logInAgain(TestLogin account) {
        String why = null;
        if (!account.ended()) {
            login = account;
            tried.add(account);
            repoService.cleanLog(this::withoutSecrets, this::forgetTried);
            try {
                why = account.logIn();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                account.end();
            } finally {
                repoService.goLog();
            }
        }
        boolean in = why == null && !account.ended();
        if (!in) dropLogin();
        if (!in && why == null) why = STOPPED_LOGIN;
        if (events == null) return why;
        events.emit("login_state", Map.of("loggedIn", in));
        events.emit("notice", Map.of("text", in ? "Logged in to your own app again with the test account."
                : "The test account is no longer logged in. Press Check All Endpoints to log in again."));
        return why;
    }

    private static final String STOPPED_LOGIN = "The app was stopped during the login. Nothing was tested.";

    private void lookAgain(LoginCheck pages, TestLogin account) throws InterruptedException {
        LoginCheck.Result r = pages.look(account, (done, total) -> {
            if (events != null) events.emit("sweep_progress", Map.of("done", done, "total", total, "phase", "login"));
        });
        if (r == null) {
            loginDone(STOPPED_LOGIN, null);
            return;
        }
        if (r.rows() == null) {
            dropLogin();
            loginDone(r.text(), null);
            return;
        }
        List<Map<String, Object>> rows = new ArrayList<>(r.rows());
        rows.sort(Comparator.comparingInt((Map<String, Object> x) -> LoginCheck.GROUPS.indexOf(x.get("group")))
                .thenComparing(x -> sweepRank((String) x.get("status"))).thenComparing(x -> -((Number) x.get("p95Ms")).doubleValue()));
        latestSweepRows = List.copyOf(rows);
        emitSweepFanoutFlow(pages.baseUrl(), rows, 1, pages.targetMs());
        loginDone(r.text(), r);
    }

    private void loginDone(String text, LoginCheck.Result r) {
        if (events == null) return;
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("ok", r != null);
        e.put("text", text);
        if (r != null) {
            e.put("opened", r.opened());
            e.put("of", r.of());
            e.put("more", r.more());
            e.put("rows", latestSweepRows);
        }
        events.emit("login_done", e);
        events.emit("agent", Map.of("text", text));
    }

    /** Ends the test account's use; what an app's log must not show stays known until the app has printed its last line. */
    private void dropLogin() {
        TestLogin l = login;
        login = null;
        if (l != null) l.end();
        if (l != null && events != null) events.emit("login_state", Map.of("loggedIn", false));
    }

    /** On Stop, End session, another app or another repo. */
    void forgetLogin() {
        stopAsked = true;
        forget();
    }

    private void forget() {
        dropLogin();
        tried.forEach(TestLogin::end);
        if (!tried.isEmpty() && !repoService.cleanLog(this::withoutSecrets, this::forgetTried)) forgetTried();
        else repoService.goLog();
    }

    private void forgetTried() {
        tried.forEach(TestLogin::forget);
        tried.clear();
    }

    private String withoutSecrets(String line) {
        for (TestLogin l : tried) line = l.clean(line);
        return line;
    }

    /** A reading page whose address needs a name or a number that DevBuddy couldn't find: not tested, not an error. */
    static final String NO_ADDRESS = "NO_ADDRESS";

    /** Real addresses from the links on the app's own pages. */
    private RealAddresses realAddresses(String baseUrl, List<PolyglotEndpoint> endpoints) {
        try {
            RealAddresses real = RealAddresses.find(baseUrl, endpoints);
            if (real.needed() > 0 && events != null) {
                events.emit("notice", Map.of("text", "Found real addresses for " + real.found() + " of " + real.needed()
                        + " pages that need a name or a number, from your app's own pages."));
            }
            return real;
        } catch (AngioException | RuntimeException e) {
            return RealAddresses.NONE;
        }
    }

    private static int sweepRank(String status) {
        if ("ERROR".equals(status)) return 0;
        if ("DEGRADED".equals(status)) return 1;
        if ("PASS".equals(status)) return 2;
        if ("SCHEMA".equals(status)) return 3;
        if ("AUTH".equals(status)) return 4;
        return 5;
    }

    private static String formatSweepSummary(List<Map<String, Object>> rows, int passed, int degraded,
                                             int schemaRequired, int authRequired, int skippedWrites, int mayChange, int noAddress, int errors,
                                             int loadTested, String baseUrl, int targetMs) {
        StringBuilder sb = new StringBuilder();
        sb.append("Swept ").append(rows.size()).append(" endpoints at ").append(baseUrl)
                .append(" (target p95: ").append(targetMs).append(" ms, load-tested top ").append(loadTested).append(" public GETs):\n");
        sb.append("- PASS: ").append(passed)
                .append(" | DEGRADED: ").append(degraded)
                .append(" | SCHEMA (400/422): ").append(schemaRequired)
                .append(" | AUTH (401/403): ").append(authRequired)
                .append(" | SKIPPED (would change data): ").append(skippedWrites)
                .append(mayChange == 0 ? "" : " | SKIPPED (opening it may change something): " + mayChange)
                .append(noAddress == 0 ? "" : " | NOT TESTED (no real address found): " + noAddress)
                .append(" | ERROR: ").append(errors).append("\n");
        int shown = Math.min(6, rows.size());
        sb.append("- Top findings:\n");
        for (int i = 0; i < shown; i++) {
            Map<String, Object> r = rows.get(i);
            if ("SKIPPED".equals(r.get("status")) || NO_ADDRESS.equals(r.get("status"))) {
                sb.append("  * ").append(r.get("endpoint")).append(" -> ").append(r.get("note")).append("\n");
                continue;
            }
            if (r.containsKey("login")) {
                sb.append("  * ").append(r.get("endpoint")).append(" -> needs login, not timed (HTTP ").append(r.get("httpCode")).append(")\n");
                continue;
            }
            sb.append("  * ").append(r.get("endpoint")).append(" -> ").append(r.get("status"))
                    .append(" (HTTP ").append(r.get("httpCode")).append(", ")
                    .append(r.get("p95Ms")).append(" ms");
            if (Boolean.TRUE.equals(r.get("loadTested"))) {
                sb.append(", ").append(r.get("rps")).append(" req/s");
            }
            sb.append(")\n");
        }
        return sb.toString().stripTrailing();
    }

    private String formatPolyglotAdvice(String question) {
        RepoAnalysis a = currentAnalysis;
        String repoLabel = a != null
                ? a.repoName() + " (" + a.primaryLanguage() + "/" + a.primaryFramework() + ")"
                : "cloned repository";
        String lang = a != null && a.primaryLanguage() != null ? a.primaryLanguage().toLowerCase() : "generic";
        double osCpu = currentOsCpuPct();
        StringBuilder sb = new StringBuilder();
        sb.append("Analysis for ").append(repoLabel).append(" (host OS CPU ").append(Math.round(osCpu)).append("%):\n");

        List<Map<String, Object>> sweep = latestSweepRows;
        if (!sweep.isEmpty()) {
            int passed = 0, degraded = 0, schema = 0, auth = 0, skipped = 0, noAddress = 0, errs = 0;
            List<Map<String, Object>> flagged = new ArrayList<>();
            for (Map<String, Object> r : sweep) {
                String st = String.valueOf(r.get("status"));
                if ("PASS".equals(st)) passed++;
                else if ("DEGRADED".equals(st)) { degraded++; flagged.add(r); }
                else if ("SCHEMA".equals(st)) schema++;
                else if ("AUTH".equals(st)) auth++;
                else if ("SKIPPED".equals(st)) skipped++;
                else if (NO_ADDRESS.equals(st)) noAddress++;
                else { errs++; flagged.add(r); }
            }
            long mayChange = sweep.stream().filter(r -> r.containsKey("mayChange")).count();
            sb.append("- Latest sweep across ").append(sweep.size()).append(" endpoints: ")
                    .append(passed).append(" PASS, ").append(degraded).append(" DEGRADED, ")
                    .append(schema).append(" SCHEMA (400/422), ").append(auth).append(" AUTH (401/403), ")
                    .append(skipped - mayChange).append(" SKIPPED (would change data), ")
                    .append(mayChange == 0 ? "" : mayChange + " skipped (opening it may change something), ")
                    .append(noAddress == 0 ? "" : noAddress + " not tested (no real address found), ")
                    .append(errs).append(" ERROR.\n");
            if (!flagged.isEmpty()) {
                sb.append("- Endpoints needing attention:\n");
                int n = Math.min(6, flagged.size());
                for (int i = 0; i < n; i++) {
                    Map<String, Object> r = flagged.get(i);
                    sb.append("  * ").append(r.get("endpoint")).append(" -> ").append(r.get("status"))
                            .append(" (HTTP ").append(r.get("httpCode")).append(", p95/probe ")
                            .append(r.get("p95Ms")).append(" ms");
                    if (Boolean.TRUE.equals(r.get("loadTested"))) {
                        sb.append(", ").append(r.get("rps")).append(" req/s");
                    }
                    sb.append(")\n");
                }
            }
        } else if (latestCheck != null) {
            PolyglotRepoService.QuickCheckResult r = latestCheck;
            sb.append("- Latest check on ").append(r.method()).append(" ").append(r.path()).append(": ")
                    .append(r.verdict()).append(", peak ").append(Math.round(r.peakP95Ms()))
                    .append(" ms p95 at ").append(Math.round(r.peakRps())).append(" req/s");
            if (r.breakingPointUsers() != null) {
                sb.append(" (breaking point ~").append(r.breakingPointUsers()).append(" users)");
            }
            sb.append(".\n");
        } else {
            sb.append("- No Quick Check or All-Endpoints Sweep has been run on this repo yet.\n");
        }

        sb.append("- Recommended improvements:\n");
        if (lang.contains("python")) {
            sb.append("  1. Scale workers: run uvicorn with multiple workers (e.g. --workers 4) if single-worker saturation keeps OS CPU low while p95 spikes.\n");
            sb.append("  2. Avoid blocking the async event loop: move synchronous DB/HTTP/file calls in FastAPI routes to async drivers or asyncio.to_thread().\n");
            sb.append("  3. Cache or lightweight-ping health/metadata routes (e.g. /v1/health, /api/modules) instead of running heavy DB/LLM probes per request.\n");
            sb.append("  4. Reuse persistent HTTP/DB connection pools at app startup (lifespan) rather than opening new connections per request.\n");
        } else if (lang.contains("javascript") || lang.contains("typescript")) {
            sb.append("  1. Offload CPU/sync work from the Node.js event loop and run cluster/multiple worker instances.\n");
            sb.append("  2. Add connection pooling and short-TTL caching on slow read/health routes.\n");
        } else if (lang.contains("java")) {
            sb.append("  1. Batch per-row repository lookups (eliminate N+1 queries) and tune HikariCP/Tomcat worker threads.\n");
            sb.append("  2. Add short-TTL caching or async timeouts on slow downstream calls.\n");
        } else {
            sb.append("  1. Pool database/HTTP connections, cache read-heavy endpoints, and check worker concurrency limits.\n");
        }
        sb.append("- After applying a fix, click Run Quick Check or Check All Endpoints to verify p95 drops below ")
                .append(lastTargetP95Ms).append(" ms and export a PR Proof Card.");
        return sb.toString();
    }

    private void emitSweepFanoutFlow(String baseUrl, List<Map<String, Object>> rows, int loadUsers, int targetMs) {
        if (events == null || rows == null || rows.isEmpty()) return;

        int passed = 0;
        int degraded = 0;
        int schemaRequired = 0;
        int authRequired = 0;
        int skipped = 0;
        int errors = 0;
        for (Map<String, Object> r : rows) {
            String st = String.valueOf(r.get("status"));
            if ("PASS".equals(st)) passed++;
            else if ("DEGRADED".equals(st)) degraded++;
            else if ("SCHEMA".equals(st)) schemaRequired++;
            else if ("AUTH".equals(st)) authRequired++;
            else if ("SKIPPED".equals(st) || NO_ADDRESS.equals(st)) skipped++;
            else errors++;
        }

        List<Map<String, Object>> loadTestedRows = new ArrayList<>();
        List<Map<String, Object>> otherRows = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            if (Boolean.TRUE.equals(r.get("loadTested"))) loadTestedRows.add(r);
            else otherRows.add(r);
        }
        loadTestedRows.sort((a, b) -> Double.compare(
                ((Number) b.get("p95Ms")).doubleValue(), ((Number) a.get("p95Ms")).doubleValue()));
        otherRows.sort(Comparator
                .comparingInt((Map<String, Object> r) -> sweepRank(String.valueOf(r.get("status"))))
                .thenComparing((a, b) -> Double.compare(
                        ((Number) b.get("p95Ms")).doubleValue(), ((Number) a.get("p95Ms")).doubleValue())));

        List<Map<String, Object>> selected = new ArrayList<>(rows.size());
        selected.addAll(loadTestedRows);
        selected.addAll(otherRows);
        if (selected.isEmpty()) return;

        double sumMs = 0.0;
        double totalRps = 0.0;
        for (Map<String, Object> r : selected) {
            sumMs += Math.max(1.0, ((Number) r.get("p95Ms")).doubleValue());
            totalRps += Math.max(0.0, ((Number) r.get("rps")).doubleValue());
        }
        if (sumMs <= 0.0) sumMs = 1.0;
        double effectiveTotalRps = Math.max(2.0, totalRps > 0.0 ? totalRps : selected.size() * 2.0);

        List<Map<String, Object>> nodes = new ArrayList<>();
        List<Map<String, Object>> edges = new ArrayList<>();

        nodes.add(flowNode("client", loadUsers + " users", "Sweep against " + baseUrl, "page", 0, 1.0, "neutral"));
        String appName = currentAnalysis != null
                ? currentAnalysis.primaryLanguage() + "." + currentAnalysis.primaryFramework()
                : "http.server";
        String appBand = (errors > 0 || degraded > 0) ? "warn" : "neutral";
        nodes.add(flowNode("app", appName, baseUrl, "method", 1, 1.0, appBand));
        edges.add(flowEdge("client", "app", effectiveTotalRps, 1.0, 0.6, false));

        List<String> hostSources = new ArrayList<>();
        List<String> schemaSources = new ArrayList<>();
        List<String> authSources = new ArrayList<>();
        List<String> errSources = new ArrayList<>();

        for (int i = 0; i < selected.size(); i++) {
            Map<String, Object> r = selected.get(i);
            String epId = "ep-" + i;
            String epLabel = String.valueOf(r.get("endpoint"));
            String st = String.valueOf(r.get("status"));
            double ms = ((Number) r.get("p95Ms")).doubleValue();
            double rps = ((Number) r.get("rps")).doubleValue();
            double share = Math.min(1.0, Math.max(0.01, ms / sumMs));
            String band = ("ERROR".equals(st) || ms > targetMs)
                    ? "bad"
                    : ("DEGRADED".equals(st) || ms > targetMs * 0.8 ? "warn" : "neutral");
            String full = "SKIPPED".equals(st) || NO_ADDRESS.equals(st) || r.containsKey("login") ? epLabel + " (" + r.get("note") + ")" : epLabel + " (HTTP " + r.get("httpCode") + ", " + ms + " ms)";
            Map<String, Object> epNode = flowNode(epId, epLabel, full, "endpoint", 2, share, band);
            epNode.put("method", r.get("method"));
            epNode.put("path", r.get("path"));
            epNode.put("status", st);
            epNode.put("httpCode", ((Number) r.get("httpCode")).intValue());
            epNode.put("probeMs", ((Number) r.get("probeMs")).doubleValue());
            epNode.put("p95Ms", ms);
            epNode.put("rps", rps);
            epNode.put("errorRatePct", ((Number) r.get("errorRatePct")).doubleValue());
            epNode.put("loadTested", Boolean.TRUE.equals(r.get("loadTested")));
            nodes.add(epNode);
            if (!"SKIPPED".equals(st) && !NO_ADDRESS.equals(st)) edges.add(flowEdge("app", epId, Math.max(2.0, rps > 0.0 ? rps : 4.0), 1.0,
                    Math.max(0.25, Math.min(2.5, ms / 1000.0)), i == 0 && ("bad".equals(band) || "warn".equals(band))));

            if ("PASS".equals(st) || "DEGRADED".equals(st)) hostSources.add(epId);
            else if ("SCHEMA".equals(st)) schemaSources.add(epId);
            else if ("AUTH".equals(st)) authSources.add(epId);
            else if (!"SKIPPED".equals(st) && !NO_ADDRESS.equals(st)) errSources.add(epId);
        }

        double osCpu = currentOsCpuPct();
        String cpuBand = osCpu >= 85.0 ? "bad" : (osCpu >= 65.0 ? "warn" : "neutral");
        nodes.add(flowNode("host", "OS CPU " + Math.round(osCpu) + "%", "Host CPU utilization",
                "host", 3, Math.min(1.0, Math.max(0.0, osCpu / 100.0)), cpuBand));
        if (hostSources.isEmpty()) {
            edges.add(flowEdge("app", "host", 2.0, 1.0, 0.5, false));
        } else {
            for (String src : hostSources) {
                edges.add(flowEdge(src, "host", 4.0, 1.0, 0.5, false));
            }
        }

        if (schemaRequired > 0) {
            nodes.add(flowNode("schema-gate", "Schema 400/422 (" + schemaRequired + ")",
                    schemaRequired + " write routes require request body", "host", 3,
                    Math.min(1.0, schemaRequired / (double) Math.max(1, rows.size())), "neutral"));
            if (schemaSources.isEmpty()) {
                edges.add(flowEdge("app", "schema-gate", Math.max(2.0, schemaRequired), 1.0, 0.7, false));
            } else {
                for (String src : schemaSources) {
                    edges.add(flowEdge(src, "schema-gate", 3.0, 1.0, 0.7, false));
                }
            }
        }

        if (authRequired > 0) {
            nodes.add(flowNode("auth-gate", "Auth 401/403 (" + authRequired + ")",
                    authRequired + " endpoints require auth", "host", 3,
                    Math.min(1.0, authRequired / (double) Math.max(1, rows.size())), "warn"));
            if (authSources.isEmpty()) {
                edges.add(flowEdge("app", "auth-gate", Math.max(2.0, authRequired), 1.0, 0.7, false));
            } else {
                for (String src : authSources) {
                    edges.add(flowEdge(src, "auth-gate", 3.0, 1.0, 0.7, false));
                }
            }
        }

        if (errors > 0) {
            nodes.add(flowNode("err-sink", "Errors (" + errors + ")",
                    errors + " endpoints returned 5xx/404/timeout", "host", 3,
                    Math.min(1.0, errors / (double) Math.max(1, rows.size())), "bad"));
            if (errSources.isEmpty()) {
                edges.add(flowEdge("app", "err-sink", Math.max(2.0, errors), 1.0, 0.8, true));
            } else {
                for (String src : errSources) {
                    edges.add(flowEdge(src, "err-sink", 3.0, 1.0, 0.8, true));
                }
            }
        }

        Map<String, Object> flow = new LinkedHashMap<>();
        flow.put("tag", "stepup");
        flow.put("page", "ALL (" + rows.size() + " endpoints)");
        flow.put("label", passed + " PASS, " + degraded + " DEGRADED, " + schemaRequired + " SCHEMA, "
                + authRequired + " AUTH, " + skipped + " SKIPPED, " + errors + " ERROR");
        flow.put("measured", true);
        flow.put("sampleRatio", 1.0);
        flow.put("dotScale", Math.max(1, (int) Math.ceil(effectiveTotalRps / 40.0)));
        flow.put("maxDots", 400);
        flow.put("nodes", nodes);
        flow.put("edges", edges);
        events.emit("flow", flow);
    }

    private void runCheckAsync(PolyglotRepoService.QuickCheckRequest asked, String pageLabel, int targetMs, boolean fromChat) {
        runCheckAsync(asked, pageLabel, targetMs, fromChat, 0);
    }

    /** {@code wanted}: more users than DevBuddy sends, as the question named them; 0: none. */
    private void runCheckAsync(PolyglotRepoService.QuickCheckRequest asked, String pageLabel, int targetMs, boolean fromChat, long wanted) {
        String no = mayOpen(asked, wanted);
        if (no != null) {
            if (events != null) {
                events.emit("quick_check_done", Map.of("page", pageLabel, "error", no));
                events.emit(fromChat ? "agent" : "notice", Map.of("text", pageLabel + ": " + no));
                if (fromChat) events.emit("busy", Map.of("busy", false, "text", ""));
            }
            checkRunning.set(false);
            return;
        }
        stopAsked = false;
        boolean reading = opened() && "GET".equals(asked.method());
        TestLogin known = login;
        TestLogin account = reading && known != null && !known.ended() && sameAddress(asked.baseUrl(), known.baseUrl()) ? known : null;
        String baseUrl = account == null ? asked.baseUrl() : account.baseUrl();
        String not = reading && account == null && LoginGate.asksForLogin(asked.baseUrl(), asked.path()) ? LoginGate.ONE : null;
        Moved.To to = reading && not == null ? Moved.follow(baseUrl, asked.path(), account) : new Moved.To(null, not);
        if (account != null) {
            try {
                if (LoginGate.ONE.equals(to.why())) to = new Moved.To(null, account.refused());
                else if (to.why() == null) to = new Moved.To(to.path(), account.open(to.path() != null ? to.path() : PolyglotRepoService.sanitizePathParams(asked.path())));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (account.ended() || TestLogin.LOST.equals(to.why())) {
                withoutVerdict(account, pageLabel, fromChat);
                return;
            }
        } else if (known != null && opened() && !"GET".equals(asked.method()) && events != null) {
            events.emit("notice", Map.of("text", pageLabel + " is sent without the login: the test account only opens pages, it never changes data."));
        }
        PolyglotRepoService.QuickCheckRequest req = new PolyglotRepoService.QuickCheckRequest(baseUrl, asked.method(), to.path() == null ? asked.path() : to.path(),
                asked.body(), asked.levels(), asked.secondsPerLevel(), account);
        if (to.path() != null && events != null) {
            events.emit("notice", Map.of("text", pageLabel + " sends visitors to " + to.path() + ", so DevBuddy tests that address."));
        }
        if (to.why() != null) {
            if (events != null) {
                events.emit("quick_check_done", Map.of("page", pageLabel, "error", to.why()));
                events.emit(fromChat ? "agent" : "notice", Map.of("text", pageLabel + ": " + to.why() + " No load was sent."));
                if (fromChat) events.emit("busy", Map.of("busy", false, "text", ""));
            }
            checkRunning.set(false);
            return;
        }
        AppAgain app = reading ? appFor(req.baseUrl(), account) : AppAgain.asItRuns(opened() ? inside : null, account);
        boolean twice = app.starts() > 0;
        if (twice && account != null && (approver == null || !approver.approve(new LoginAgain(pageLabel, app.starts())))) {
            noResult("You said no, so nothing was measured.", pageLabel, fromChat, false);
            return;
        }
        telemetry.resetLoadTest(pageLabel);
        String sessionId = "qc-" + System.currentTimeMillis();
        if (wanted > 0 && events != null && "GET".equals(req.method())) {
            try {
                sustain(app, req, pageLabel, targetMs, wanted, sessionId);
            } finally {
                telemetry.markLoadFinished();
                checkRunning.set(false);
                events.emit("busy", Map.of("busy", false, "text", ""));
            }
            return;
        }
        if (events != null) {
            events.emit("notice", Map.of("text", "Starting Quick Check on " + pageLabel + " (" + req.baseUrl() + ")..."));
            emitPolyglotFlow(pageLabel, "starting " + req.levels().get(0) + " users", false,
                    req.levels().get(0), 1.0, 0.0, targetMs, req.baseUrl(), findHandlerHint(pageLabel));
            events.emit("progress", Map.of("tag", "stepup", "state", "warmup", "page", pageLabel, "users", req.levels().get(0)));
        }
        try {
            InsideLook look = opened() ? inside : null;
            Power.Source before = Power.now();
            java.util.function.Consumer<PolyglotRepoService.QuickCheckProgress> live = prog -> {
                double errPct = prog.requests() > 0 ? (prog.errors() * 100.0) / prog.requests() : 0.0;
                telemetry.updateLiveLoad(pageLabel, prog.users(), prog.rps(), prog.avgMs(), prog.p50Ms(), prog.p95Ms(), prog.p99Ms(),
                        errPct, prog.requests(), prog.errors(), prog.phase());
                if (events != null) {
                    Map<String, Object> pe = new LinkedHashMap<>();
                    pe.put("tag", "stepup");
                    pe.put("state", "live");
                    pe.put("page", pageLabel);
                    pe.put("users", prog.users());
                    pe.put("seconds", req.secondsPerLevel());
                    pe.put("elapsedSeconds", Math.max(1, prog.elapsedMs() / 1000));
                    pe.put("requests", prog.requests());
                    pe.put("errors", prog.errors());
                    pe.put("avgMs", prog.avgMs());
                    pe.put("p50Ms", prog.p50Ms());
                    pe.put("p95Ms", prog.p95Ms());
                    pe.put("p99Ms", prog.p99Ms());
                    events.emit("progress", pe);
                }
            };
            Checked checked = null;
            PolyglotRepoService.QuickCheckResult measured;
            if (twice) {
                checked = checkTwice(app, req, targetMs, live, text -> say(text, fromChat));
                measured = checked.result();
            } else {
                measured = repoService.runQuickCheck(req, live, look == null ? new LoadGenerator()::run : look.open(req.method(), req.path(), req.baseUrl(), account));
                if (account != null && account.ended()) throw new LoginLostException();
            }
            String power = measured.levels().isEmpty() ? null : Power.note(before, Power.now());
            String dev = measured.breakingPointUsers() == null && measured.peakP95Ms() <= targetMs || wanted > 0 ? null : com.proofix.agent.polyglot.DevMode.note(startedWith());
            if (dev != null) power = power == null ? dev : dev + "\n" + power;
            if (!reading && traces()) power = (power == null ? "" : power + "\n") + TIMES_WITH_TRACING;
            InsideLook.Seen seen = twice ? checked.seen() : look == null || measured.levels().isEmpty() ? InsideLook.NOTHING : look.seen();
            PolyglotRepoService.QuickCheckResult result = twice ? measured : WaitingLine.judge(measured, targetMs, look != null && look.dbCalls() != null, seen.problem())
                    .labelled(targetMs, seen.problem());

            latestCheck = result;
            cardFromProof = false;

            for (PolyglotRepoService.LevelSummary lvl : result.levels()) {
                telemetry.recordLevelPoint(new TelemetryCollector.LevelPoint(
                        lvl.users(), lvl.rps(), lvl.p50Ms(), lvl.p95Ms(), lvl.p99Ms(), lvl.errorRatePercent()));
                if (events != null) {
                    Map<String, Object> le = new LinkedHashMap<>();
                    le.put("tag", "stepup");
                    le.put("session", sessionId);
                    le.put("page", pageLabel);
                    le.put("users", lvl.users());
                    le.put("seconds", req.secondsPerLevel());
                    le.put("requests", lvl.requests());
                    le.put("errors", lvl.errors());
                    le.put("avgMs", lvl.avgMs());
                    le.put("p50Ms", lvl.p50Ms());
                    le.put("p95Ms", lvl.p95Ms());
                    le.put("p99Ms", lvl.p99Ms());
                    le.put("meetsTarget", lvl.p95Ms() <= targetMs && lvl.errorRatePercent() < 1.0);
                    events.emit("level", le);
                    emitPolyglotFlow(pageLabel,
                            lvl.users() + " users, p95 " + Math.round(lvl.p95Ms()) + " ms",
                            true, lvl.users(), lvl.rps(), lvl.p95Ms(), targetMs,
                            req.baseUrl(), findHandlerHint(pageLabel));
                }
            }

            if (!result.levels().isEmpty()) {
                PolyglotRepoService.LevelSummary last = result.levels().get(result.levels().size() - 1);
                telemetry.updateLiveLoad(pageLabel, last.users(), last.rps(), last.avgMs(), last.p50Ms(), last.p95Ms(), last.p99Ms(),
                        last.errorRatePercent(), result.totalRequests(), result.totalErrors(), "done");
            }
            telemetry.markLoadFinished();

            if (events != null) {
                boolean missed = result.peakP95Ms() > targetMs || result.breakingPointUsers() != null;
                events.emit("verdict", Map.of("page", pageLabel, "missed", missed, "line", result.summaryText()));
                events.emit("quick_check_done", Map.of(
                        "page", pageLabel,
                        "verdict", result.verdict(),
                        "peakRps", result.peakRps(),
                        "baselineP95Ms", result.baselineP95Ms(),
                        "peakP95Ms", result.peakP95Ms(),
                        "summary", result.summaryText(),
                        "inside", seen.text(),
                        "power", power == null ? "" : power,
                        "findings", com.proofix.agent.findings.Finding.json(seen.findings())));
                if (fromChat) {
                    String capacity = wanted > 0 ? Capacity.answer(wanted, result, targetMs, com.proofix.agent.polyglot.DevMode.instead(startedWith())) : null;
                    events.emit("agent", Map.of("text", (capacity == null ? "" : capacity + "\n\n") + formatChatSummary(result, req, targetMs)
                            + (seen.text().isEmpty() ? "" : "\n" + seen.text()) + (power == null ? "" : "\n" + power) + "\n" + com.proofix.agent.app.FullSpeed.line()));
                } else {
                    if (!seen.text().isEmpty()) events.emit("notice", Map.of("text", pageLabel + ": " + seen.text()));
                    if (power != null) events.emit("notice", Map.of("text", power));
                    events.emit("notice", Map.of("text", com.proofix.agent.app.FullSpeed.line()));
                }
            }
        } catch (AppAgain.NotStarted e) {
            noResult(e.getMessage(), pageLabel, fromChat, false);
        } catch (LoginLostException e) {
            withoutVerdict(account, pageLabel, fromChat);
        } catch (AngioException | RuntimeException e) {
            telemetry.markLoadFinished();
            if (events != null) {
                String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                events.emit("quick_check_done", Map.of("page", pageLabel, "error", msg));
                events.emit("error", Map.of("text", "Quick Check failed: " + msg));
                if (fromChat) {
                    events.emit("agent", Map.of("text",
                            "Could not test " + pageLabel + " at " + req.baseUrl() + ": " + msg
                                    + "\nMake sure the app is running (click Start App or Attach in the Any-Repo bar above)."));
                }
            }
        } finally {
            checkRunning.set(false);
            if (fromChat && events != null) {
                events.emit("busy", Map.of("busy", false, "text", ""));
            }
        }
    }

    /** "Can it sustain N users?": see {@link Sustain}. Then a short look inside the requests for a known cause. */
    private static final String LOST_TEST = TestLogin.LOST + ". The app asked for it again, so there is no verdict. Press Check All Endpoints to log in again, then repeat the test.";
    private static final String STOPPED_TEST = "You pressed Stop, so the test ended. There is no verdict.";

    /** The login ended during a test: nothing that was measured is shown or kept. */
    private void withoutVerdict(TestLogin account, String pageLabel, boolean fromChat) {
        boolean stopped = stopAsked;
        if (!stopped) dropLogin();
        noResult(stopped ? STOPPED_TEST : LOST_TEST, pageLabel, fromChat, !stopped);
    }

    private void noResult(String text, String pageLabel, boolean fromChat, boolean lost) {
        latestCheck = null;
        telemetry.resetLoadTest(pageLabel);
        telemetry.markLoadFinished();
        if (events != null) {
            events.emit("quick_check_done", Map.of("page", pageLabel, "error", text, "lost", lost));
            events.emit(fromChat ? "agent" : "notice", Map.of("text", pageLabel + ": " + text));
            if (fromChat) events.emit("busy", Map.of("busy", false, "text", ""));
        }
        checkRunning.set(false);
    }

    private static final String TIMES_WITH_TRACING = "These times were measured with tracing, so they are longer than without it. DevBuddy sends requests that may write only once, so there is no second start for the times.";

    /** Whether the running app is a Flask or Django app with DevBuddy's tracing. */
    private boolean traces() {
        InsideLook i = inside;
        return opened() && i != null && i.off() == null && List.of("flask", "django").contains(currentAnalysis.primaryFramework());
    }

    private void say(String text, boolean fromChat) {
        if (events == null) return;
        if (fromChat) events.emit("busy", Map.of("busy", true, "text", text));
        else events.emit("notice", Map.of("text", text));
    }

    private InsideLook.Seen lookWithTracing(AppAgain.Running now, PolyglotRepoService.QuickCheckRequest req) throws AngioException {
        InsideLook.Seen seen = SustainCheck.look(repoService, now.inside(), req.baseUrl(), req.path(), now.login());
        if (stopAsked) throw new AppAgain.NotStarted(STOPPED_TEST, true);
        return InsideLook.measuredWithTracing(seen);
    }

    private void sustain(AppAgain app, PolyglotRepoService.QuickCheckRequest req, String pageLabel, int targetMs, long wanted, String sessionId) {
        events.emit("notice", Map.of("text", "Testing whether " + pageLabel + " sustains " + Sustain.number(wanted) + " users: " + Sustain.number(Sustain.rateFor(wanted))
                + " requests per second. DevBuddy warms the app up first; this takes one to three minutes."));
        int first = (int) Math.min(Integer.MAX_VALUE, wanted);
        events.emit("progress", Map.of("tag", "stepup", "state", "warmup", "page", pageLabel, "users", first));
        try {
            AppAgain.Running now = app.first();
            SustainCheck.Look look;
            if (app.starts() == 0) {
                look = inside == null ? null : () -> SustainCheck.look(repoService, inside, req.baseUrl(), req.path(), req.login());
            } else if (now.traced()) {
                say("Looking inside the requests, with tracing...", true);
                if (app.starts() == 2) warm(req, now.login());
                InsideLook.Seen early = lookWithTracing(now, req);
                now = app.other();
                warm(req, now.login());
                look = () -> early;
            } else {
                look = () -> {
                    AppAgain.Running traced = app.other();
                    warm(req, traced.login());
                    return lookWithTracing(traced, req);
                };
            }
            SustainCheck.Outcome o = SustainCheck.run(look, req.baseUrl(), req.path(), wanted, targetMs, com.proofix.agent.polyglot.DevMode.instead(startedWith()), now.login(), (rate, seconds, answered, errors, p95) -> {
                int users = (int) Sustain.usersFor(rate);
                double per = seconds > 0 ? (double) answered / seconds : 0;
                telemetry.updateLiveLoad(pageLabel, users, per, p95, p95, p95, p95, answered > 0 ? errors * 100.0 / answered : 0, answered, errors, "running");
                events.emit("busy", Map.of("busy", true, "text", "Sending " + Sustain.number(rate) + " requests per second, like " + Sustain.number(users) + " users (" + seconds + " s)..."));
            }, () -> events.emit("busy", Map.of("busy", true, "text", "Looking inside the requests for a cause...")));
            Sustain.Result r = o.result();
            for (Sustain.Step s : r.steps()) {
                int users = (int) Sustain.usersFor(s.rate());
                double errors = s.errorShare() * 100;
                telemetry.recordLevelPoint(new TelemetryCollector.LevelPoint(users, s.answered(), s.p95Ms(), s.p95Ms(), s.p95Ms(), errors));
                events.emit("level", Map.of("tag", "stepup", "session", sessionId, "page", pageLabel, "users", users, "p95Ms", s.p95Ms(), "errors", Math.round(s.errorShare() * s.rate()),
                        "requests", Math.round(s.answered()), "meetsTarget", o.flow().went(s)));
            }
            events.emit("agent", Map.of("text", o.text(), "details", o.details()));
            double most = r.steps().stream().mapToDouble(Sustain.Step::answered).max().orElse(0);
            events.emit("verdict", Map.of("page", pageLabel, "missed", r.answer() != Sustain.Answer.CAN, "line", r.headline()));
            events.emit("quick_check_done", Map.of("page", pageLabel, "sustain", true, "verdict", r.headline(), "peakRps", most, "summary", o.text(), "inside", o.seen().text(),
                    "findings", com.proofix.agent.findings.Finding.json(o.seen().findings())));
        } catch (AppAgain.NotStarted e) {
            noResult(e.getMessage(), pageLabel, true, false);
        } catch (LoginLostException e) {
            withoutVerdict(req.login(), pageLabel, true);
        } catch (AngioException | RuntimeException e) {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            events.emit("quick_check_done", Map.of("page", pageLabel, "error", msg));
            events.emit("agent", Map.of("text", "NOT KNOWN: the test of " + pageLabel + " didn't finish (" + msg + "). Is the app running?"));
        }
    }

    private String formatChatSummary(PolyglotRepoService.QuickCheckResult r, PolyglotRepoService.QuickCheckRequest req, int targetMs) {
        String repoLabel = currentAnalysis != null
                ? currentAnalysis.repoName() + " (" + currentAnalysis.primaryLanguage() + "/" + currentAnalysis.primaryFramework() + ")"
                : "active repo";
        StringBuilder sb = new StringBuilder();
        sb.append("Measured ").append(r.method()).append(" ").append(r.path())
                .append(" on ").append(repoLabel).append(" at ").append(req.baseUrl()).append(":\n");
        sb.append("- Verdict: ").append(r.verdict()).append(" (").append(r.summaryText()).append(")\n");
        sb.append("- Total: ").append(r.totalRequests()).append(" requests, ")
                .append(r.totalErrors()).append(" errors, peak ")
                .append(Math.round(r.peakRps() * 10.0) / 10.0).append(" req/s\n");
        sb.append("- Target p95: ").append(targetMs).append(" ms (baseline ")
                .append(Math.round(r.baselineP95Ms())).append(" ms, peak ")
                .append(Math.round(r.peakP95Ms())).append(" ms)\n");
        for (PolyglotRepoService.LevelSummary lvl : r.levels()) {
            sb.append("  * ").append(lvl.users()).append(" users: p50 ")
                    .append(Math.round(lvl.p50Ms())).append(" ms, p95 ")
                    .append(Math.round(lvl.p95Ms())).append(" ms, p99 ")
                    .append(Math.round(lvl.p99Ms())).append(" ms, ")
                    .append(Math.round(lvl.rps() * 10.0) / 10.0).append(" req/s, ")
                    .append(Math.round(lvl.errorRatePercent() * 10.0) / 10.0).append("% errors\n");
        }
        if (r.breakingPointUsers() != null) {
            sb.append("- Breaking point: ").append(r.breakingPointUsers()).append(" users");
            if (r.breakingPointReason() != null && !r.breakingPointReason().isBlank()) {
                sb.append(" (").append(r.breakingPointReason()).append(")");
            }
            sb.append('\n');
        }
        if (r.health() != null && !r.health().ok()) {
            sb.append("- Note: target health check returned ")
                    .append(r.health().error() != null ? r.health().error() : "HTTP " + r.health().statusCode())
                    .append(". Click Start App or Attach if the server is not running yet.");
        }
        return sb.toString().strip();
    }

    /**
     * The card of the newest result: a proof's with its verdict, or a check's with what was measured and no verdict. One
     * check, or two checks at different times, say nothing about a fix, so numbers sent by the page are not taken either.
     */
    public Map<String, Object> generateProofCard() {
        PrProofCard.Input input;
        Map<String, Object> proof = lastProofEvent;
        if (cardFromProof && proof != null) {
            if ("NOT RUN".equals(proof.get("result"))) {
                return Map.of("ok", false, "why", "The last proof did not run" + (proof.get("why") instanceof String w && !w.isBlank() ? ": " + w.replaceAll("[.\\s]+$", "") + "." : "."));
            }
            int target = proof.get("targetP95Ms") instanceof Number n ? n.intValue() : lastTargetP95Ms;
            input = PrProofCard.fromProofMap(proof, target);
        } else if (latestCheck != null && !latestCheck.levels().isEmpty()) {
            String title = currentAnalysis != null ? currentAnalysis.repoName() + " (" + currentAnalysis.primaryLanguage() + ")" : "DevBuddy Load Check";
            PolyglotRepoService.LevelSummary top = latestCheck.levels().get(latestCheck.levels().size() - 1);
            if (latestCheck.summaryText().endsWith(TestLogin.SHARED)) title += ". " + TestLogin.SHARED;
            input = PrProofCard.measured(title, latestCheck.method() + " " + latestCheck.path(), top.p95Ms(), lastTargetP95Ms, top.users(), top.rps());
        } else {
            return Map.of("ok", false, "why", "No load check or proof run recorded yet. Run a Quick Check or Prove a Fix first.");
        }

        PrProofCard.Card card = PrProofCard.generate(input);
        latestCard = card;
        return Map.of("ok", true, "card", card.toJson());
    }

    public Optional<String> latestCardSvg() {
        return latestCard == null ? Optional.empty() : Optional.ofNullable(latestCard.svg());
    }

    public List<Map<String, Object>> knobsCatalog() {
        return ExperimentKnobs.catalogJson();
    }

    /** At most this many lines of one start are shown at once; then one per second. The app's log file has them all. */
    static final int APP_LINES = 300;

    /** Shows what a started app prints. An app that prints several lines per request must not flood the page. */
    java.util.function.Consumer<String> appLines() {
        int[] shown = {0};
        long[] last = {0};
        return line -> {
            synchronized (shown) {
                long now = System.nanoTime();
                if (shown[0] >= APP_LINES && now - last[0] < 1_000_000_000L) return;
                shown[0]++;
                last[0] = now;
            }
            emitProgress("app: " + line);
        };
    }

    private void emitProgress(String msg) {
        if (events != null && msg != null && !msg.isBlank()) {
            events.emit("repo_progress", Map.of("text", msg));
        }
    }

    private void emitInitialAnalysisFlow(RepoAnalysis analysis) {
        if (events == null || analysis == null) return;
        List<Map<String, Object>> nodes = new ArrayList<>();
        List<Map<String, Object>> edges = new ArrayList<>();

        nodes.add(flowNode("client", "HTTP Clients", analysis.suggestedBaseUrl(), "page", 0, 1.0, "neutral"));
        String appName = analysis.primaryLanguage() + "." + analysis.primaryFramework();
        nodes.add(flowNode("app", appName, analysis.repoName() + " (" + analysis.runtime() + ")", "method", 1, 1.0, "neutral"));
        edges.add(flowEdge("client", "app", 1.0, 1.0, 1.0, false));

        List<PolyglotEndpoint> eps = analysis.endpoints();
        int count = eps.size();
        if (count == 0) {
            String fallbackPath = analysis.healthPath() != null ? analysis.healthPath() : "/";
            String fallback = "GET " + fallbackPath;
            Map<String, Object> epNode = flowNode("ep-0", fallback, analysis.suggestedBaseUrl(), "endpoint", 2, 1.0, "neutral");
            epNode.put("method", "GET");
            epNode.put("path", fallbackPath);
            epNode.put("loadTested", false);
            nodes.add(epNode);
            edges.add(flowEdge("app", "ep-0", 1.0, 1.0, 1.0, false));
        } else {
            for (int i = 0; i < count; i++) {
                PolyglotEndpoint ep = eps.get(i);
                String id = "ep-" + i;
                String label = ep.method() + " " + ep.path();
                String full = ep.file().isEmpty() ? label : ep.file() + ":" + ep.line();
                Map<String, Object> epNode = flowNode(id, label, full, "endpoint", 2, 1.0, "neutral");
                epNode.put("method", ep.method());
                epNode.put("path", ep.path());
                epNode.put("loadTested", false);
                nodes.add(epNode);
                edges.add(flowEdge("app", id, 1.0, 1.0, 1.0, false));
            }
        }

        String primaryPage = count > 0 ? eps.get(0).display() : "GET " + analysis.healthPath();
        Map<String, Object> flow = new LinkedHashMap<>();
        flow.put("tag", "stepup");
        flow.put("page", primaryPage);
        flow.put("label", analysis.pagesText());
        flow.put("pagesUnknown", count == 0);
        flow.put("measured", false);
        flow.put("sampleRatio", 1.0);
        flow.put("dotScale", 1);
        flow.put("maxDots", 400);
        flow.put("nodes", nodes);
        flow.put("edges", edges);
        events.emit("flow", flow);
    }

    private void emitPolyglotFlow(String pageLabel, String label, boolean measured, int users,
                                  double rps, double p95Ms, int targetMs, String baseUrl, String handlerHint) {
        if (events == null) return;
        String band = !measured ? "neutral"
                : (p95Ms > targetMs ? "bad" : (p95Ms > targetMs * 0.8 ? "warn" : "neutral"));
        double osCpu = currentOsCpuPct();
        String cpuBand = !measured ? "neutral"
                : (osCpu >= 85.0 ? "bad" : (osCpu >= 65.0 ? "warn" : "neutral"));
        String appName = currentAnalysis != null
                ? currentAnalysis.primaryLanguage() + "." + currentAnalysis.primaryFramework()
                : "http.server";
        String appFull = currentAnalysis != null
                ? currentAnalysis.repoName() + " @ " + baseUrl
                : baseUrl;

        List<Map<String, Object>> nodes = new ArrayList<>();
        nodes.add(flowNode("client", users + " users", "Virtual users against " + baseUrl, "page", 0, 1.0, "neutral"));
        nodes.add(flowNode("app", appName, appFull, "method", 1, 1.0, band));
        Map<String, Object> epNode = flowNode("endpoint", pageLabel, handlerHint != null ? handlerHint : baseUrl, "endpoint", 2, 1.0, band);
        int sp = pageLabel != null ? pageLabel.indexOf(' ') : -1;
        if (sp > 0 && sp + 1 < pageLabel.length()) {
            epNode.put("method", pageLabel.substring(0, sp));
            epNode.put("path", pageLabel.substring(sp + 1));
        } else {
            epNode.put("method", "GET");
            epNode.put("path", pageLabel != null ? pageLabel : "/");
        }
        epNode.put("loadTested", measured);
        if (measured) {
            epNode.put("p95Ms", Math.round(p95Ms * 10.0) / 10.0);
            epNode.put("rps", Math.round(rps * 10.0) / 10.0);
            epNode.put("status", p95Ms > targetMs ? "DEGRADED" : "PASS");
        }
        nodes.add(epNode);
        nodes.add(flowNode("host", "OS CPU " + Math.round(osCpu) + "%", "Host CPU utilization",
                "host", 3, Math.min(1.0, Math.max(0.0, osCpu / 100.0)), cpuBand));

        double rate = Math.max(1.0, rps);
        double travel = measured ? Math.max(0.25, Math.min(3.0, p95Ms / 1000.0)) : 1.0;
        boolean heavy = measured && p95Ms > targetMs;

        List<Map<String, Object>> edges = List.of(
                flowEdge("client", "app", rate, 1.0, travel, heavy),
                flowEdge("app", "endpoint", rate, 1.0, travel, heavy),
                flowEdge("endpoint", "host", rate, 1.0, travel, false)
        );

        Map<String, Object> flow = new LinkedHashMap<>();
        flow.put("tag", "stepup");
        flow.put("page", pageLabel);
        flow.put("label", label);
        flow.put("measured", measured);
        flow.put("sampleRatio", 1.0);
        flow.put("dotScale", Math.max(1, (int) Math.ceil(rate / 40.0)));
        flow.put("maxDots", 400);
        flow.put("nodes", nodes);
        flow.put("edges", edges);
        events.emit("flow", flow);
    }

    private double currentOsCpuPct() {
        if (telemetry == null) return 0.0;
        Map<String, Object> snap = telemetry.latest();
        if (snap != null && snap.get("system") instanceof Map<?, ?> sys && sys.get("systemCpuPct") instanceof Number n) {
            return n.doubleValue();
        }
        return 0.0;
    }

    private String findHandlerHint(String pageLabel) {
        if (currentAnalysis == null || pageLabel == null) return null;
        for (PolyglotEndpoint ep : currentAnalysis.endpoints()) {
            if (pageLabel.equalsIgnoreCase(ep.display())) {
                return ep.file().isEmpty() ? ep.handler() : ep.file() + ":" + ep.line();
            }
        }
        return null;
    }

    private static Map<String, Object> flowNode(String id, String name, String full, String kind,
                                                int col, double share, String band) {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", id);
        n.put("name", name);
        n.put("full", full == null ? name : full);
        n.put("kind", kind);
        n.put("col", col);
        n.put("share", share);
        n.put("band", band);
        return n;
    }

    private static Map<String, Object> flowEdge(String from, String to, double rate,
                                                double callsPerRequest, double travelSeconds, boolean heaviest) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("from", from);
        e.put("to", to);
        e.put("rate", rate);
        e.put("callsPerRequest", callsPerRequest);
        e.put("travelSeconds", travelSeconds);
        e.put("heaviest", heaviest);
        return e;
    }

    private static List<Integer> parseLevels(JsonNode body) {
        if (body != null && body.path("levels").isArray() && !body.path("levels").isEmpty()) {
            List<Integer> out = new ArrayList<>();
            for (JsonNode n : body.path("levels")) {
                if (n.isInt() && n.asInt() > 0 && n.asInt() <= 500) out.add(n.asInt());
            }
            if (!out.isEmpty()) return out;
        }
        return List.of(5, 15, 30);
    }

    private static String textOr(JsonNode body, String field, String fallback) {
        if (body == null) return fallback;
        JsonNode n = body.path(field);
        return n.isTextual() && !n.asText().isBlank() ? n.asText() : fallback;
    }

    @Override
    public void close() {
        stopAsked = true;
        runner.shutdownNow();
        try {
            repoService.close();
        } catch (RuntimeException ignored) {
            // best-effort cleanup
        }
        TestLogin account = proofLogin;
        if (account != null) account.end();
        forgetLogin();
    }
}
