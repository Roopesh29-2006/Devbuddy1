package com.proofix.agent.app;

import com.proofix.agent.Thresholds;
import com.proofix.agent.model.RetryingLlm;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * DevBuddy owns the person's app for one chat ({@code --app-start}): it starts it, waits until it
 * is ready, restarts it with another setting value for an experiment, and stops it when the chat
 * ends (also on Ctrl+C, through {@link #shutdown()} in a shutdown hook). Each start fills the
 * command's placeholders and adds environment variables for that start only; nothing is written to
 * the person's files. The command's text is never printed or saved.
 */
public final class AppController {

    /** {@code readyUrl}: base URL + ready path; {@code readyLog}: text a line of output must contain (or null). */
    public record Config(List<String> words, String readyUrl, String readyLog, Duration readyTimeout, Path log, boolean need2xx) {
        public Config {
            words = List.copyOf(words);
        }

        /** Any HTTP answer counts (the log-line fallback). */
        public Config(List<String> words, String readyUrl, String readyLog, Duration readyTimeout, Path log) {
            this(words, readyUrl, readyLog, readyTimeout, log, false);
        }
    }

    /**
     * What one start sets: placeholder values ({@code {pool_size}}) and environment variables; for a proof's
     * copy also the folder it starts in ({@code dir}, null: the current folder) and the placeholders left out
     * of the command ({@code leaveOut}: the copy runs with its own config, see {@link CommandWords#leaveOut}).
     */
    public record Start(Map<String, String> placeholders, Map<String, String> env, Path dir, java.util.Set<String> leaveOut) {
        public static final Start PLAIN = new Start(Map.of(), Map.of());

        public Start {
            placeholders = Map.copyOf(placeholders);
            env = Map.copyOf(env);
            leaveOut = java.util.Set.copyOf(leaveOut);
        }

        public Start(Map<String, String> placeholders, Map<String, String> env) {
            this(placeholders, env, null, java.util.Set.of());
        }
    }

    /** How a start went: {@code ready}, else why not ({@code why}, safe to show), and how long it took. */
    public record Started(boolean ready, String why, Duration took) {}

    private final Config config;
    private final Map<String, String> inheritedEnv;
    private final AppProcess.Launcher launcher;
    private final Clock clock;
    private final RetryingLlm.Sleeper sleeper;
    private final PrintStream out;
    private final Object lock = new Object();
    private AppProcess app;
    /** The container of a running app that was started with Docker, else null. */
    private DockerApp container;
    /** The start command as it was run. */
    private List<String> startedWords = List.of();
    private boolean stopped;
    private volatile Path home;
    private volatile CopyWords copyWords;
    /** Set while an experiment runs: "database connection pool size = 50", for the Ctrl+C line. */
    private volatile String experiment;
    /** Set while a proof runs a copy: "branch fix/x", for the Ctrl+C line. */
    private volatile String proofCopy;

    public AppController(Config config, Map<String, String> inheritedEnv, AppProcess.Launcher launcher, Clock clock,
                         RetryingLlm.Sleeper sleeper, PrintStream out) {
        this.config = config;
        this.inheritedEnv = Map.copyOf(inheritedEnv);
        this.launcher = launcher;
        this.clock = clock;
        this.sleeper = sleeper;
        this.out = out;
    }

    /** The start command for a copy of the code: a command that names a built jar must run the copy's own jar. */
    public interface CopyWords {
        List<String> in(Path copy) throws IOException;
    }

    /** {@code home}: the app's folder when DevBuddy runs elsewhere; {@code copyWords}: null when the command fits every folder. */
    public AppController from(Path home, CopyWords copyWords) {
        this.home = home;
        this.copyWords = copyWords;
        return this;
    }

    public Path log() {
        return config.log();
    }

    /** The placeholders the command uses ("pool_size"). */
    public List<String> placeholders() {
        return CommandWords.placeholders(config.words());
    }

    /**
     * Starts the app (stopping a running one first) and waits until it is ready. The wait holds no
     * lock, so Ctrl+C ({@link #shutdown()}) can stop the app while it is starting.
     */
    public Started start(Start s) {
        Instant t0 = clock.instant();
        AppProcess started;
        Path dir = s.dir() == null ? home : s.dir();
        List<String> command = config.words();
        if (s.dir() != null && copyWords != null) { // outside the lock: a build takes a while
            try {
                command = copyWords.in(s.dir());
            } catch (IOException e) {
                return new Started(false, e.getMessage(), Duration.between(t0, clock.instant()));
            }
        }
        long from; // the log holds every start of the chat: only what this start writes can make it ready
        synchronized (lock) {
            if (stopped) return new Started(false, "the chat is ending", Duration.ZERO);
            stopApp();
            List<String> words;
            try {
                words = CommandWords.fill(CommandWords.leaveOut(command, s.leaveOut()), s.placeholders());
                if (dir != null) words = CommandWords.resolveIn(words, dir);
            } catch (CommandWords.CommandException e) {
                return new Started(false, e.getMessage(), Duration.ZERO);
            }
            from = ReadyCheck.size(config.log());
            try {
                startedWords = words;
                app = launcher.start(words, AppEnv.forApp(inheritedEnv, s.env()), config.log(), dir);
            } catch (IOException | RuntimeException e) {
                return new Started(false, "the --app-start command could not be run (" + e.getClass().getSimpleName() + ")",
                        Duration.between(t0, clock.instant()));
            }
            started = app;
        }
        ReadyCheck.Outcome o = ReadyCheck.await(started, config.readyUrl(), config.need2xx(), config.readyLog(), config.log(), from,
                config.readyTimeout(), clock, sleeper);
        Duration took = Duration.between(t0, clock.instant());
        if (o == ReadyCheck.Outcome.READY) {
            synchronized (lock) {
                if (app == started) container = dockerApp();
            }
        }
        return switch (o) {
            case READY -> new Started(true, null, took);
            case EXITED -> new Started(false, "the app exited while starting", took);
            case TIMED_OUT -> {
                stop();
                yield new Started(false, "the app was not ready after " + config.readyTimeout().toSeconds() + " s", took);
            }
        };
    }

    /** Stops the app (if running). True when nothing is left running. */
    public boolean stop() {
        synchronized (lock) {
            return stopApp();
        }
    }

    private boolean stopApp() {
        if (app == null) return true;
        DockerApp its = container != null ? container : dockerApp();
        container = null;
        if (its != null) its.stop(AppEnv.forApp(inheritedEnv, Map.of()));
        boolean ok = !app.isAlive() || app.stop(Thresholds.APP_STOP_GRACE);
        app = null;
        return ok;
    }

    private DockerApp dockerApp() {
        if (!app.isAlive() || app.pid() < 0) return null;
        return ProcessHandle.of(app.pid()).map(p -> DockerApp.of(startedWords, p, java.net.URI.create(config.readyUrl()).getPort(), AppEnv.forApp(inheritedEnv, Map.of()))).orElse(null);
    }

    /** The running app's process id, or -1. */
    public long pid() {
        synchronized (lock) {
            return app != null && app.isAlive() ? app.pid() : -1;
        }
    }

    public boolean running() {
        synchronized (lock) {
            return app != null && app.isAlive();
        }
    }

    /**
     * Why {@code s} could not start the app (its command cannot be built: a placeholder that cannot be filled
     * or left out), or null. Nothing is stopped or started.
     */
    public String problem(Start s) {
        try {
            CommandWords.fill(CommandWords.leaveOut(config.words(), s.leaveOut()), s.placeholders());
            return null;
        } catch (CommandWords.CommandException e) {
            return e.getMessage();
        }
    }

    /** Marks a proof's copy as running ({@code what}, e.g. "a copy of branch fix/x"), or null when done. */
    public void proofCopy(String what) {
        this.proofCopy = what;
    }

    /** Marks an experiment as running ({@code what}, e.g. "database connection pool size = 50"), or null when done. */
    public void experiment(String what) {
        this.experiment = what;
    }

    /**
     * The end of the chat, normal or Ctrl+C: stops the app and says so (with the experiment's value
     * when one was running: it is not restored, the chat that owns the app is ending).
     */
    public void shutdown() {
        boolean was;
        boolean ok;
        synchronized (lock) {
            if (stopped) return;
            was = running();
            stopped = true;
            ok = stop();
        }
        if (!was) return;
        String e = experiment;
        String copy = proofCopy;
        if (copy != null) {
            out.println("Stopped your app; it was running " + copy + " for the proof. Your folder was not changed.");
        } else if (e != null) {
            out.println("Stopped your app; it was running with " + e + " for the experiment. Nothing was changed on disk.");
        } else {
            out.println(ok ? "Stopped your app." : "DevBuddy could not stop every process of your app; check your task manager.");
        }
        out.flush();
    }
}
