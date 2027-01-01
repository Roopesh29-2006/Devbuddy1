package com.proofix.agent.polyglot;

import com.proofix.agent.app.AppEnv;
import com.proofix.agent.app.DockerApp;
import com.proofix.agent.app.CommandWords;
import com.proofix.agent.app.ReadyCheck;
import com.proofix.runner.angio.AngioException;
import com.proofix.runner.angio.AngioPaths;
import com.proofix.runner.angio.LatencyStats;
import com.proofix.runner.angio.LoadGenerator;
import com.proofix.runner.angio.LoopbackGuard;
import com.proofix.runner.angio.StepUp;
import com.proofix.runner.angio.TraceFile;
import com.proofix.runner.polyglot.PolyglotAnalyzer;
import com.proofix.runner.polyglot.RepoAnalysis;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Thread-safe universal repository service for DevBuddy:
 * clones or opens any Git repo / local directory, detects any language/framework and HTTP endpoints,
 * starts/attaches/stops the app, and runs health + step-up load checks without requiring a Java-only .rl code map.
 */
public final class PolyglotRepoService implements AutoCloseable {

    private static final Duration HEALTH_TIMEOUT = Duration.ofSeconds(5);
    /** Large apps need 30 to 60 seconds with tracing on; one that crashes is reported at once, whatever this says. */
    static final int DEFAULT_READY_TIMEOUT_S = 180;
    private static final Duration STILL_STARTING_EVERY = Duration.ofSeconds(30);
    /** An app may open a second port first; it gets this long to answer at the address it was asked for. */
    private static final Duration NOTE_EVERY = Duration.ofSeconds(3);
    private static final Duration OTHER_PORT_AFTER = Duration.ofSeconds(8);

    public record RepoHandle(
            String id,
            String name,
            String source,
            Path localPath,
            boolean cloned,
            boolean usedOpenSslFallback,
            String commitSha,
            long durationMs) {}

    public record StartAppRequest(
            Path repoPath,
            List<String> startCommand,
            String baseUrl,
            String healthPath,
            int readyTimeoutSeconds,
            Map<String, String> env) {

        public StartAppRequest {
            startCommand = startCommand == null ? List.of() : List.copyOf(startCommand);
            baseUrl = baseUrl == null || baseUrl.isBlank() ? "http://127.0.0.1:8080" : baseUrl.trim();
            healthPath = healthPath == null || healthPath.isBlank() ? "/" : healthPath.trim();
            readyTimeoutSeconds = readyTimeoutSeconds > 0 ? readyTimeoutSeconds : DEFAULT_READY_TIMEOUT_S;
            env = env == null ? Map.of() : Map.copyOf(env);
        }

        public static StartAppRequest fromAnalysis(RepoAnalysis analysis) {
            return new StartAppRequest(
                    analysis.repoPath(),
                    analysis.startCommand(),
                    analysis.suggestedBaseUrl(),
                    analysis.healthPath(),
                    DEFAULT_READY_TIMEOUT_S,
                    Map.of());
        }

        public static StartAppRequest custom(Path repoPath, String commandString, String baseUrl, String healthPath) {
            List<String> words;
            if (commandString == null || commandString.isBlank()) {
                words = List.of();
            } else {
                try {
                    words = CommandWords.split(commandString);
                } catch (CommandWords.CommandException e) {
                    throw new IllegalArgumentException(e.getMessage(), e);
                }
            }
            return new StartAppRequest(repoPath, words, baseUrl, healthPath, DEFAULT_READY_TIMEOUT_S, Map.of());
        }
    }

    public record RunningApp(
            String id,
            String baseUrl,
            String healthPath,
            boolean managed,
            long pid,
            Path logFile,
            String startCommandDisplay,
            boolean ready,
            String message,
            long startupMs) {}

    public record HealthCheckResult(
            String url,
            boolean ok,
            int statusCode,
            double latencyMs,
            String error) {}

    public record QuickCheckRequest(
            String baseUrl,
            String method,
            String path,
            String body,
            List<Integer> levels,
            int secondsPerLevel,
            TestLogin login) {

        /** Nobody is logged in. */
        public QuickCheckRequest(String baseUrl, String method, String path, String body, List<Integer> levels, int secondsPerLevel) {
            this(baseUrl, method, path, body, levels, secondsPerLevel, null);
        }

        /** The same check by a test account that opened the page before (see {@link TestLogin#open}). */
        public QuickCheckRequest as(TestLogin account) {
            return new QuickCheckRequest(baseUrl, method, path, body, levels, secondsPerLevel, account);
        }

        public QuickCheckRequest {
            baseUrl = baseUrl == null ? "" : baseUrl.trim();
            method = method == null || method.isBlank() ? "GET" : method.trim().toUpperCase(Locale.ROOT);
            path = (path == null || path.isBlank()) ? "/" : (path.startsWith("/") ? path.trim() : "/" + path.trim());
            levels = (levels == null || levels.isEmpty()) ? List.of(5, 15, 30) : List.copyOf(levels);
            secondsPerLevel = secondsPerLevel > 0 ? Math.min(secondsPerLevel, 30) : 4;
        }

        public static QuickCheckRequest defaults(String baseUrl, String path) {
            return new QuickCheckRequest(baseUrl, "GET", path, null, List.of(5, 15, 30), 4);
        }
    }

    public record QuickCheckProgress(
            int levelIndex,
            int totalLevels,
            int users,
            long elapsedMs,
            long requests,
            long errors,
            long rateLimited,
            double avgMs,
            double p50Ms,
            double p95Ms,
            double p99Ms,
            double rps,
            String phase) {}

    public record LevelSummary(
            int users,
            long requests,
            long successes,
            long errors,
            long rateLimited,
            double errorRatePercent,
            double rps,
            double avgMs,
            double p50Ms,
            double p95Ms,
            double p99Ms,
            double maxMs) {}

    public record QuickCheckResult(
            String baseUrl,
            String method,
            String path,
            HealthCheckResult health,
            List<LevelSummary> levels,
            Integer breakingPointUsers,
            String breakingPointReason,
            String earlyStopReason,
            String verdict,
            String summaryText,
            long totalRequests,
            long totalErrors,
            double peakRps,
            double baselineP95Ms,
            double peakP95Ms) {

        public QuickCheckResult withSummary(String text) {
            return new QuickCheckResult(baseUrl, method, path, health, levels, breakingPointUsers, breakingPointReason, earlyStopReason,
                    verdict, text, totalRequests, totalErrors, peakRps, baselineP95Ms, peakP95Ms);
        }

        /**
         * With the label a person reads. {@link #verdict} only knows errors and the breaking point, so a check without
         * either still says when the page missed its target or {@code problem}: a problem was found inside its requests.
         */
        public QuickCheckResult labelled(int targetP95Ms, boolean problem) {
            if (!HEALTHY.equals(verdict)) return this;
            String label = peakP95Ms > targetP95Ms ? (problem ? TOO_SLOW + ", POSSIBLE PROBLEM FOUND" : TOO_SLOW)
                    : problem ? FAST_WITH_PROBLEM : HEALTHY;
            return new QuickCheckResult(baseUrl, method, path, health, levels, breakingPointUsers, breakingPointReason, earlyStopReason,
                    label, summaryText, totalRequests, totalErrors, peakRps, baselineP95Ms, peakP95Ms);
        }
    }

    static final String HEALTHY = "HEALTHY";
    static final String TOO_SLOW = "SLOWER THAN THE TARGET";
    static final String FAST_WITH_PROBLEM = "FAST ENOUGH, BUT POSSIBLE PROBLEM FOUND";

    /** Sends one level's load; {@link TracedCheck} also reads the traces it leaves. */
    public interface LevelRun {
        LoadGenerator.Result run(LoadGenerator.Spec spec, LoadGenerator.Progress progress) throws AngioException;

        /** What the traces of the level just run say; null when it was only timed. */
        default TraceFile.Measure trace() {
            return null;
        }

        /** Why the database calls of traced requests couldn't be counted, or null. */
        default String notCounted() {
            return null;
        }
    }

    private final Path workspaceRoot;
    private final AngioPaths paths;
    private final GitCloneService gitCloneService;
    private final Object appLock = new Object();
    private Process managedProcess;
    private RunningApp currentApp;
    private final Thread shutdownHook;
    private String managedId;
    private List<String> managedCommand = List.of();
    private int managedPort;
    /** The container of a running app that was started with Docker, else null. */
    private DockerApp managedContainer;
    private volatile AppLog appLog;
    private volatile Path appLogFile;
    private volatile Thread appLogThread;

    private Path notes() {
        return workspaceRoot.resolve("running");
    }

    public PolyglotRepoService() {
        this(defaultWorkspaceRoot(), defaultPaths());
    }

    public PolyglotRepoService(Path workspaceRoot) {
        this(workspaceRoot, new AngioPaths(workspaceRoot));
    }

    private PolyglotRepoService(Path workspaceRoot, AngioPaths paths) {
        this.paths = paths;
        this.workspaceRoot = workspaceRoot.toAbsolutePath().normalize();
        this.gitCloneService = new GitCloneService(this.workspaceRoot.resolve("clones"));
        this.shutdownHook = new Thread(this::stopApp, "devbuddy-polyglot-stop");
        Runtime.getRuntime().addShutdownHook(this.shutdownHook);
    }

    private static AngioPaths defaultPaths() {
        try {
            return AngioPaths.fromSystem();
        } catch (AngioException e) {
            return new AngioPaths(defaultWorkspaceRoot());
        }
    }

    /** DevBuddy's data folder: tracing packages, traces and runs. */
    public AngioPaths paths() {
        return paths;
    }

    private static Path defaultWorkspaceRoot() {
        try {
            return AngioPaths.fromSystem().root().resolve("polyglot");
        } catch (AngioException e) {
            return Path.of(System.getProperty("java.io.tmpdir"), "devbuddy-polyglot");
        }
    }

    /** Clones a Git URL (with Windows OpenSSL fallback on schannel SSL errors) or opens a local folder. */
    public RepoHandle cloneOrOpenRepo(String source, Consumer<String> progressListener) throws IOException {
        GitCloneService.CloneResult r = gitCloneService.cloneOrOpen(source, progressListener);
        String id = UUID.randomUUID().toString().substring(0, 8);
        String name = r.localPath().getFileName() != null ? r.localPath().getFileName().toString() : "repository";
        return new RepoHandle(id, name, r.source(), r.localPath(), r.cloned(), r.usedOpenSslFallback(), r.commitSha(), r.durationMs());
    }

    /** Scans any language repository for stacks, frameworks, endpoints, and start commands. */
    public RepoAnalysis analyzeRepo(Path repoRoot) throws IOException {
        return PolyglotAnalyzer.analyze(repoRoot);
    }

    /** Starts an application from the given request, waits until it responds on HTTP, and streams logs. */
    public RunningApp startApp(StartAppRequest request, Consumer<String> logListener) {
        long t0 = System.nanoTime();
        String id = UUID.randomUUID().toString().substring(0, 8);
        String baseUrl = normalizeBaseUrl(request.baseUrl());
        String healthPath = request.healthPath().startsWith("/") ? request.healthPath() : "/" + request.healthPath();
        String cmdDisplay = String.join(" ", request.startCommand());

        try {
            LoopbackGuard.check(baseUrl);
        } catch (AngioException e) {
            return new RunningApp(id, baseUrl, healthPath, true, -1, null, cmdDisplay, false,
                    "Only local loopback URLs can be started: " + e.getMessage(), elapsedMs(t0));
        }

        if (request.startCommand().isEmpty()) {
            return new RunningApp(id, baseUrl, healthPath, true, -1, null, "", false,
                    "No start command detected. Provide a start command or attach to an already-running URL.", elapsedMs(t0));
        }

        int left = OwnApps.stopLeftovers(notes());
        if (left > 0 && logListener != null) {
            logListener.accept("DevBuddy: stopped " + (left == 1 ? "an app" : left + " apps") + " that an earlier DevBuddy had started and left running.");
        }
        if (ReadyCheck.portBusy(baseUrl)) {
            return new RunningApp(id, baseUrl, healthPath, false, -1, null, cmdDisplay, false,
                    "Port for " + baseUrl + " is already in use. Attach to the running URL or stop the existing process.", elapsedMs(t0));
        }

        stopApp();

        Path logFile;
        Process proc;
        synchronized (appLock) {
            try {
                Path logsDir = workspaceRoot.resolve("logs");
                Files.createDirectories(logsDir);
                logFile = logsDir.resolve("app-" + id + ".log");
                appLogFile = logFile;

                boolean inFolder = request.repoPath() != null && Files.isDirectory(request.repoPath());
                ProcessBuilder pb = new ProcessBuilder(inFolder ? CommandWords.resolveIn(request.startCommand(), request.repoPath())
                        : request.startCommand());
                if (inFolder) pb.directory(request.repoPath().toFile());
                Map<String, String> env = AppEnv.forApp(System.getenv(), request.env());
                pb.environment().clear();
                pb.environment().putAll(env);
                pb.redirectErrorStream(true);
                proc = pb.start();
                com.proofix.agent.app.FullSpeed.keep(proc);
                managedProcess = proc;
                managedId = id;
                managedCommand = List.copyOf(request.startCommand());
                managedPort = URI.create(baseUrl).getPort();
                managedContainer = null;
                OwnApps.note(notes(), id, proc.toHandle());
            } catch (IOException | RuntimeException e) {
                return new RunningApp(id, baseUrl, healthPath, true, -1, null, cmdDisplay, false,
                        "Failed to launch start command: " + e.getMessage(), elapsedMs(t0));
            }
        }

        // Stream output to log file and optional live listener
        java.util.concurrent.atomic.AtomicInteger saidPort = new java.util.concurrent.atomic.AtomicInteger(-1);
        Thread logs = Thread.ofVirtual().name("polyglot-app-log-" + id).start(() -> streamProcessLogs(proc, logFile, line -> {
            if (saidPort.get() < 0) saidPort.set(StartFailure.saysPort(line));
            if (logListener != null) logListener.accept(line);
        }));
        appLogThread = logs;
        long otherPortSince = 0;
        long nextNote = System.nanoTime() + NOTE_EVERY.toNanos();

        String readyUrl = baseUrl + healthPath;
        long deadline = System.nanoTime() + Duration.ofSeconds(request.readyTimeoutSeconds()).toNanos();
        long nextWord = System.nanoTime() + STILL_STARTING_EVERY.toNanos();
        while (System.nanoTime() < deadline) {
            if (logListener != null && System.nanoTime() >= nextWord) {
                nextWord += STILL_STARTING_EVERY.toNanos();
                logListener.accept("DevBuddy: still starting after " + Math.round(elapsedMs(t0) / 1000.0) + " s; it waits up to "
                        + request.readyTimeoutSeconds() + " s.");
            }
            if (System.nanoTime() >= nextNote) {
                nextNote = System.nanoTime() + NOTE_EVERY.toNanos();
                OwnApps.note(notes(), id, proc.toHandle());
            }
            if (!proc.isAlive()) {
                awaitLog(logs);
                RunningApp failed = new RunningApp(id, baseUrl, healthPath, true, proc.pid(), logFile, cmdDisplay, false,
                        "App exited with code " + proc.exitValue() + " before becoming ready. See log: " + logFile, elapsedMs(t0));
                stopApp();
                return failed;
            }
            if (ReadyCheck.answers(readyUrl) || ReadyCheck.answers(baseUrl + "/")) {
                String stranger = proc.isAlive() ? OwnApps.stranger(URI.create(baseUrl).getPort(), proc.toHandle()) : null;
                if (stranger != null) {
                    stopApp();
                    return new RunningApp(id, baseUrl, healthPath, true, -1, null, cmdDisplay, false, "Another program answers at " + baseUrl + ": " + stranger
                            + ". It isn't the app DevBuddy just started, so nothing was tested. Stop that program, or use another port, and start again.", elapsedMs(t0));
                }
                DockerApp container = DockerApp.of(request.startCommand(), proc.toHandle(), URI.create(baseUrl).getPort(), AppEnv.forApp(System.getenv(), request.env()));
                synchronized (appLock) {
                    if (managedProcess == proc) managedContainer = container;
                }
                OwnApps.note(notes(), id, proc.toHandle(), container);
                RunningApp ok = new RunningApp(id, baseUrl, healthPath, true, proc.pid(), logFile, cmdDisplay, true,
                        "App is running and responding at " + baseUrl, elapsedMs(t0));
                synchronized (appLock) {
                    currentApp = ok;
                }
                return ok;
            }
            int said = saidPort.get();
            if (said > 0 && said != URI.create(baseUrl).getPort()) {
                String there = "http://127.0.0.1:" + said;
                if (otherPortSince == 0) otherPortSince = System.nanoTime();
                else if (System.nanoTime() - otherPortSince > OTHER_PORT_AFTER.toNanos() && ReadyCheck.answers(there + "/")) {
                    stopApp();
                    return new RunningApp(id, baseUrl, healthPath, true, -1, null, cmdDisplay, false, "The app started, but at " + there + ", not at "
                            + baseUrl + ". Change the address to " + there + " and start it again.", elapsedMs(t0));
                }
            }
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                stopApp();
                return new RunningApp(id, baseUrl, healthPath, true, proc.pid(), logFile, cmdDisplay, false,
                        "Interrupted while waiting for app to start.", elapsedMs(t0));
            }
        }

        stopApp();
        awaitLog(logs);
        return new RunningApp(id, baseUrl, healthPath, true, -1, logFile, cmdDisplay, false,
                "Timed out after " + request.readyTimeoutSeconds() + "s waiting for " + readyUrl, elapsedMs(t0));
    }

    /** Lets the last lines of an app that ended reach the log and the listener. */
    private static void awaitLog(Thread logs) {
        try {
            logs.join(Duration.ofSeconds(2));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Asks a started Flask or Django app for its page list (see {@link PageLister}). */
    PageLister.Listing listPages(StartAppRequest started, RepoAnalysis analysis, boolean countRows) {
        String python = analysis.startCommand().isEmpty() ? "python"
                : CommandWords.resolveIn(analysis.startCommand(), started.repoPath()).get(0);
        return PageLister.list(started.startCommand(), python, analysis.startCommand(), SafeStart.framework(started.startCommand(), analysis.primaryFramework()), started.repoPath(),
                AppEnv.forApp(System.getenv(), started.env()), countRows, workspaceRoot.resolve("tools"), analysis.endpoints());
    }

    /** Attaches DevBuddy to an already-running local HTTP app (any language) without spawning a process. */
    public RunningApp attachApp(String rawBaseUrl, String rawHealthPath) {
        long t0 = System.nanoTime();
        String id = UUID.randomUUID().toString().substring(0, 8);
        String baseUrl = normalizeBaseUrl(rawBaseUrl);
        String healthPath = (rawHealthPath == null || rawHealthPath.isBlank()) ? "/"
                : (rawHealthPath.startsWith("/") ? rawHealthPath.trim() : "/" + rawHealthPath.trim());

        try {
            LoopbackGuard.check(baseUrl);
        } catch (AngioException e) {
            return new RunningApp(id, baseUrl, healthPath, false, -1, null, "(attached)", false,
                    "Only local loopback URLs are allowed: " + e.getMessage(), elapsedMs(t0));
        }

        HealthCheckResult hc = runHealthCheck(baseUrl, healthPath);
        boolean reachable = hc.ok() || hc.statusCode() > 0;
        String msg = hc.ok()
                ? "Attached to running app at " + baseUrl + " (HTTP " + hc.statusCode() + ", " + round1(hc.latencyMs()) + " ms)"
                : (reachable
                ? "Attached to " + baseUrl + " (HTTP " + hc.statusCode() + " on " + healthPath + ")"
                : "Could not reach " + baseUrl + healthPath + ": " + hc.error());

        RunningApp app = new RunningApp(id, baseUrl, healthPath, false, -1, null, "(attached)", reachable, msg, elapsedMs(t0));
        synchronized (appLock) {
            if (managedProcess == null || !managedProcess.isAlive()) {
                currentApp = app;
            }
        }
        return app;
    }

    /** The program files of the running app that answer at its address. */
    List<Path> programs(String baseUrl) {
        Process app;
        synchronized (appLock) {
            app = managedProcess;
        }
        return app == null ? List.of() : OwnApps.programs(URI.create(baseUrl).getPort(), app.toHandle());
    }

    /** Stops the currently managed app process tree if one is running. */
    public boolean stopApp() {
        Process toStop;
        String id;
        List<String> command;
        int port;
        DockerApp container;
        synchronized (appLock) {
            toStop = managedProcess;
            id = managedId;
            command = managedCommand;
            port = managedPort;
            container = managedContainer;
            managedProcess = null;
            managedContainer = null;
            if (currentApp != null && currentApp.managed()) {
                currentApp = null;
            }
        }
        if (toStop == null) return true;
        Map<String, String> env = AppEnv.forApp(System.getenv(), Map.of());
        if (container == null) container = DockerApp.of(command, toStop.toHandle(), port, env); // it never became ready
        if (container != null) container.stop(env);
        try {
            java.util.Set<ProcessHandle> started = new java.util.LinkedHashSet<>(toStop.descendants().toList());
            started.forEach(ProcessHandle::destroy);
            toStop.descendants().forEach(p -> { // started meanwhile
                started.add(p);
                p.destroy();
            });
            toStop.destroy();
            if (!toStop.waitFor(3, TimeUnit.SECONDS)) {
                toStop.descendants().forEach(ProcessHandle::destroyForcibly);
                toStop.destroyForcibly();
                toStop.waitFor(2, TimeUnit.SECONDS);
            }
            started.stream().filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroyForcibly);
            if (!toStop.isAlive()) OwnApps.forget(notes(), id);
            return !toStop.isAlive();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            toStop.destroyForcibly();
            return false;
        }
    }

    public Optional<RunningApp> activeApp() {
        synchronized (appLock) {
            if (currentApp == null) return Optional.empty();
            if (currentApp.managed() && (managedProcess == null || !managedProcess.isAlive())) {
                currentApp = null;
                return Optional.empty();
            }
            return Optional.of(currentApp);
        }
    }

    /** Runs a single HTTP health probe against any loopback app. */
    public HealthCheckResult runHealthCheck(String rawBaseUrl, String rawPath) {
        return runHealthCheck(rawBaseUrl, rawPath, null);
    }

    private HealthCheckResult runHealthCheck(String rawBaseUrl, String rawPath, TestLogin login) {
        String baseUrl = normalizeBaseUrl(rawBaseUrl);
        String path = sanitizePathParams(rawPath);
        String fullUrl = baseUrl + path;
        try {
            LoopbackGuard.check(fullUrl);
        } catch (AngioException e) {
            return new HealthCheckResult(fullUrl, false, 0, 0, e.getMessage());
        }

        long t0 = System.nanoTime();
        try (HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(HEALTH_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER)
                .proxy(HttpClient.Builder.NO_PROXY)
                .build()) {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(fullUrl))
                    .timeout(HEALTH_TIMEOUT)
                    .GET();
            if (login != null) login.apply(req, URI.create(fullUrl));
            HttpResponse<Void> resp = client.send(req.build(), HttpResponse.BodyHandlers.discarding());
            double ms = (System.nanoTime() - t0) / 1e6;
            int code = resp.statusCode();
            return new HealthCheckResult(fullUrl, code >= 200 && code < 400, code, round2(ms), null);
        } catch (IOException | IllegalArgumentException e) {
            double ms = (System.nanoTime() - t0) / 1e6;
            return new HealthCheckResult(fullUrl, false, 0, round2(ms), e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new HealthCheckResult(fullUrl, false, 0, 0, "interrupted");
        }
    }

    /**
     * Runs a universal health + step-up load check against ANY language HTTP app without requiring a Java .rl code map.
     */
    public QuickCheckResult runQuickCheck(QuickCheckRequest request, Consumer<QuickCheckProgress> progressListener)
            throws AngioException {
        return runQuickCheck(request, progressListener, new LoadGenerator()::run);
    }

    /** The same check with every level sent by {@code levelRun}. */
    public QuickCheckResult runQuickCheck(QuickCheckRequest request, Consumer<QuickCheckProgress> progressListener, LevelRun levelRun)
            throws AngioException {
        String baseUrl = normalizeBaseUrl(request.baseUrl());
        String effectivePath = sanitizePathParams(request.path());
        LoopbackGuard.check(baseUrl);
        StepUp.checkLevels(request.levels());

        HealthCheckResult health = runHealthCheck(baseUrl, effectivePath, request.login());
        if (health.statusCode() == 0 && !health.ok()) {
            return new QuickCheckResult(
                    baseUrl, request.method(), effectivePath, health, List.of(),
                    null, null, "Endpoint unreachable: " + health.error(),
                    "UNREACHABLE",
                    "Nothing answers at " + baseUrl + effectivePath + " (" + health.error() + "). Is your app running? Start it, then check again.",
                    0, 0, 0, 0, 0);
        }

        String effectiveBody = request.body();
        if ((effectiveBody == null || effectiveBody.isBlank()) && isWriteMethod(request.method())) {
            effectiveBody = "{}";
        }
        byte[] bodyBytes = (effectiveBody == null || effectiveBody.isEmpty())
                ? null : effectiveBody.getBytes(StandardCharsets.UTF_8);
        Duration perLevel = Duration.ofSeconds(request.secondsPerLevel());

        List<StepUp.Level> rawLevels = new ArrayList<>();
        List<LevelSummary> summaries = new ArrayList<>();
        int totalLevels = request.levels().size();
        String earlyStopReason = null;

        for (int i = 0; i < totalLevels; i++) {
            int users = request.levels().get(i);
            int levelIdx = i;
            emitProgress(progressListener, new QuickCheckProgress(
                    levelIdx + 1, totalLevels, users, 0, 0, 0, 0, 0, 0, 0, 0, 0, "running"));

            LoadGenerator.Spec spec = new LoadGenerator.Spec(
                    baseUrl, request.method(), effectivePath, bodyBytes, users, perLevel, Duration.ZERO,
                    request.login() == null ? null : request.login().visitor(effectivePath));
            LoadGenerator.Result res = levelRun.run(spec, snap -> {
                double sec = Math.max(0.1, snap.elapsedMillis() / 1000.0);
                emitProgress(progressListener, new QuickCheckProgress(
                        levelIdx + 1, totalLevels, snap.users(), snap.elapsedMillis(),
                        snap.requests(), snap.errors(), snap.rateLimited(),
                        round2(snap.avgMs()), round2(snap.p50Ms()), round2(snap.p95Ms()), round2(snap.p99Ms()), round2(snap.requests() / sec), "running"));
            });

            if (request.login() != null) request.login().check();
            StepUp.Level level = new StepUp.Level(users, res, levelRun.trace());
            rawLevels.add(level);

            LatencyStats lat = res.latency();
            double errPct = res.answered() == 0 ? 0.0 : (100.0 * res.errors() / res.answered());
            double p95Ms = lat.p95Nanos() / 1e6;
            double maxMs = lat.maxNanos() / 1e6;
            double p99Ms = lat.p99Nanos() / 1e6;
            summaries.add(new LevelSummary(
                    users,
                    res.requests(),
                    res.successes(),
                    res.errors(),
                    res.rateLimited(),
                    round2(errPct),
                    round2(res.requestsPerSecond()),
                    round2(lat.avgNanos() / 1e6),
                    round2(lat.p50Nanos() / 1e6),
                    round2(p95Ms),
                    round2(p99Ms),
                    round2(maxMs)
            ));

            String stop = StepUp.stopReason(level);
            if (stop != null) {
                earlyStopReason = stop;
                break;
            }
        }

        StepUp.BreakingPoint bp = StepUp.breakingPoint(rawLevels);
        StepUp.EarlyStop es = StepUp.earlyStop(rawLevels, request.levels());
        String summaryText = StepUp.text(effectivePath, perLevel, rawLevels, bp, es);
        if (levelRun.notCounted() != null) summaryText = summaryText.replace("(no traces were recorded)", "(" + levelRun.notCounted() + ")");

        if (request.login() != null) summaryText += "\n" + TestLogin.SHARED;

        long totalReqs = summaries.stream().mapToLong(LevelSummary::requests).sum();
        long totalErrs = summaries.stream().mapToLong(LevelSummary::errors).sum();
        double peakRps = summaries.stream().mapToDouble(LevelSummary::rps).max().orElse(0);
        double baselineP95 = summaries.isEmpty() ? 0 : summaries.get(0).p95Ms();
        double peakP95 = summaries.stream().mapToDouble(LevelSummary::p95Ms).max().orElse(0);

        String verdict;
        if (bp != null) {
            verdict = totalErrs > 0 ? "BREAKING" : "DEGRADED";
        } else if (totalErrs > 0) {
            verdict = "DEGRADED";
        } else {
            verdict = HEALTHY;
        }

        emitProgress(progressListener, new QuickCheckProgress(
                summaries.size(), totalLevels,
                summaries.isEmpty() ? 0 : summaries.get(summaries.size() - 1).users(),
                0, totalReqs, totalErrs, 0, 0, 0, peakP95, 0, peakRps, "done"));

        return new QuickCheckResult(
                baseUrl,
                request.method(),
                effectivePath,
                health,
                summaries,
                bp == null ? null : bp.users(),
                bp == null ? null : bp.reason(),
                earlyStopReason,
                verdict,
                summaryText,
                totalReqs,
                totalErrs,
                round2(peakRps),
                round2(baselineP95),
                round2(peakP95)
        );
    }

    @Override
    public void close() {
        stopApp();
        try {
            Runtime.getRuntime().removeShutdownHook(shutdownHook);
        } catch (IllegalStateException ignored) {
            // JVM already shutting down
        }
    }

    /**
     * From now on {@code by} cleans every line of the started app before it is saved or shown; the lines wait until
     * {@link #goLog}. {@code atEnd} runs after the app's last line. False when no started app is writing a log.
     */
    public boolean cleanLog(java.util.function.UnaryOperator<String> by, Runnable atEnd) {
        AppLog log = appLog;
        if (log == null || !log.clean(by, atEnd)) return false;
        log.hold();
        return true;
    }

    public void goLog() {
        AppLog log = appLog;
        if (log != null) log.go();
    }

    /** After {@link #awaitLogEnd}: cleans every line that the last started app has saved. False when that wasn't possible. */
    public boolean cleanSavedLog(java.util.function.UnaryOperator<String> by) {
        Path log = appLogFile;
        if (log == null || !Files.exists(log)) return true;
        Path clean = log.resolveSibling(log.getFileName() + ".clean");
        try (BufferedReader in = Files.newBufferedReader(log, StandardCharsets.UTF_8); BufferedWriter out = Files.newBufferedWriter(clean, StandardCharsets.UTF_8)) {
            for (String line; (line = in.readLine()) != null; ) {
                out.write(by.apply(line));
                out.newLine();
            }
        } catch (IOException e) {
            LocalFiles.delete(List.of(clean));
            return false;
        }
        try {
            Files.move(clean, log, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (IOException e) {
            LocalFiles.delete(List.of(clean));
            return false;
        }
    }

    /** After a stop: until the app's last lines are written. */
    public void awaitLogEnd() {
        Thread t = appLogThread;
        if (t != null) awaitLog(t);
    }

    private void streamProcessLogs(Process proc, Path logFile, Consumer<String> listener) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8));
             BufferedWriter writer = Files.newBufferedWriter(logFile, StandardCharsets.UTF_8,
                     StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {
            AppLog log = new AppLog(line -> {
                try {
                    writer.write(line);
                    writer.newLine();
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
                if (listener != null) {
                    try {
                        listener.accept(line);
                    } catch (RuntimeException ignored) {
                        // listener must not disrupt logging
                    }
                }
            }, () -> {
                try {
                    writer.flush();
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            });
            appLog = log;
            try {
                String line;
                while ((line = reader.readLine()) != null) {
                    log.line(line);
                    if (!reader.ready()) writer.flush(); // not after every line: an app that prints a lot would wait for the disk
                }
            } finally {
                log.end();
            }
        } catch (IOException | java.io.UncheckedIOException ignored) {
            // stream closed on process exit
        }
    }

    private static void emitProgress(Consumer<QuickCheckProgress> listener, QuickCheckProgress progress) {
        if (listener == null) return;
        try {
            listener.accept(progress);
        } catch (RuntimeException ignored) {
            // never fail load check due to listener
        }
    }

    /**
     * Replaces templated REST path parameters such as {@code {plan_id}}, {@code :id}, or {@code <int:id>}
     * with {@code 1} so discovered routes can be probed directly. Express's optional parts ({@code /:slug?},
     * {@code (.json)?}) are left out: a "?" would begin the query.
     */
    public static String sanitizePathParams(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) return "/";
        String p = rawPath.trim();
        if (!p.startsWith("/")) p = "/" + p;
        p = p.replaceAll("/:[A-Za-z0-9_]+(?:\\*?\\?)(?=($|/))", "").replaceAll("\\([^()/]*\\)\\?", "");
        if (p.isEmpty()) return "/";
        p = p.replaceAll("\\{[^/]+\\}", "1");
        p = p.replaceAll("<[^/]+>", "1");
        p = p.replaceAll("/:[A-Za-z0-9_]+(?=($|/))", "/1");
        while (p.contains("//")) p = p.replace("//", "/");
        return p;
    }

    private static boolean isWriteMethod(String method) {
        if (method == null) return false;
        String m = method.trim().toUpperCase(Locale.ROOT);
        return "POST".equals(m) || "PUT".equals(m) || "PATCH".equals(m);
    }

    private static String normalizeBaseUrl(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
