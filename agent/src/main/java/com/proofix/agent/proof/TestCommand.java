package com.proofix.agent.proof;

import com.proofix.agent.app.AppEnv;
import com.proofix.agent.app.AppProcess;
import com.proofix.agent.app.CommandWords;
import com.proofix.agent.app.RealAppLauncher;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Runs the person's own test command ({@code --test-cmd}) in one copy: split into words like
 * {@code --app-start} (no shell), in the copy's folder, with the same filtered environment as the app
 * ({@link AppEnv}: no KEY, SECRET, TOKEN or PASSWORD variables), its output to a log file, and ended
 * with its whole process tree at the time limit. The model never chooses or types this command; its
 * text is never printed or saved. Per-test results come from the JUnit reports ({@link JUnitReports}), and for
 * pytest, Django and Go from {@link TestReports};
 * without reports only the exit code counts, and the result says so.
 */
public final class TestCommand {

    /** How one run went. {@code tests} is null without reports. */
    public record Result(boolean started, boolean timedOut, Integer exitCode, Map<String, JUnitReports.Status> tests,
                         Duration took, String why) {
        public Result {
            tests = tests == null ? null : Map.copyOf(tests);
        }

        /** True when the command ran to its end (it may have failed tests). */
        public boolean finished() {
            return started && !timedOut && exitCode != null;
        }

        public boolean fromReports() {
            return tests != null;
        }

        /** At least one test passed; without reports: the command said so. A run without any test proves nothing. */
        public boolean somePassed() {
            return finished() && (tests == null ? exitCode == 0 : count(JUnitReports.Status.PASSED) > 0);
        }

        public long count(JUnitReports.Status s) {
            return tests == null ? 0 : tests.values().stream().filter(s::equals).count();
        }

        /** "42 passed", "40 passed, 2 failed, 1 skipped", "passed (exit code 0, no test reports)", "did not finish in 600 s". */
        public String describe(Duration limit) {
            if (!started) return "could not run (" + why + ")";
            if (timedOut) return "did not finish in " + limit.toSeconds() + " s";
            if (tests == null) return (exitCode == 0 ? "passed" : "failed") + " (exit code " + exitCode + ", no test reports)";
            StringBuilder s = new StringBuilder().append(count(JUnitReports.Status.PASSED)).append(" passed");
            long f = count(JUnitReports.Status.FAILED);
            long k = count(JUnitReports.Status.SKIPPED);
            if (f > 0) s.append(", ").append(f).append(" failed");
            if (k > 0) s.append(", ").append(k).append(" skipped");
            return s.toString();
        }

        public Map<String, Object> toJson(Duration limit) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("finished", finished());
            m.put("summary", describe(limit));
            m.put("fromReports", fromReports());
            if (exitCode != null) m.put("exitCode", exitCode);
            if (tests != null) {
                m.put("passed", count(JUnitReports.Status.PASSED));
                m.put("failed", count(JUnitReports.Status.FAILED));
                m.put("skipped", count(JUnitReports.Status.SKIPPED));
            }
            m.put("seconds", took.toSeconds());
            return m;
        }
    }

    private final List<String> words;
    private final Duration limit;
    private final Map<String, String> inheritedEnv;
    private final Clock clock;

    public TestCommand(List<String> words, Duration limit, Map<String, String> inheritedEnv, Clock clock) {
        this.words = List.copyOf(words);
        this.limit = limit;
        this.inheritedEnv = Map.copyOf(inheritedEnv);
        this.clock = clock;
    }

    public Duration limit() {
        return limit;
    }

    /** Runs the command in {@code dir} (output to {@code log}) and reads the reports under {@code reportsRoot}. */
    public Result run(Path dir, Path reportsRoot, Path log) {
        Instant t0 = clock.instant();
        Process p;
        TestReports reports;
        try {
            Files.createDirectories(log.toAbsolutePath().getParent());
            reports = TestReports.of(words, log);
            ProcessBuilder b = new ProcessBuilder(CommandWords.resolveIn(reports.words(), dir));
            b.directory(dir.toFile());
            b.environment().clear();
            b.environment().putAll(AppEnv.forApp(inheritedEnv, Map.of()));
            b.redirectErrorStream(true);
            b.redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()));
            p = b.start();
            com.proofix.agent.app.FullSpeed.keep(p);
            p.getOutputStream().close();
        } catch (IOException | RuntimeException e) {
            return new Result(false, false, null, null, Duration.between(t0, clock.instant()),
                    "the --test-cmd command could not be run (" + e.getClass().getSimpleName() + ")");
        }
        AppProcess tree = RealAppLauncher.of(p);
        boolean done;
        try {
            done = p.waitFor(limit.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            done = false;
        }
        if (!done) {
            tree.stop(Duration.ofSeconds(5)); // the whole tree: a build tool's forked test JVMs too
            return new Result(true, true, null, null, Duration.between(t0, clock.instant()), null);
        }
        tree.stop(Duration.ofSeconds(5)); // anything it left running
        Map<String, JUnitReports.Status> tests = reports.read();
        return new Result(true, false, p.exitValue(), tests != null ? tests : JUnitReports.read(reportsRoot), Duration.between(t0, clock.instant()), null);
    }
}
