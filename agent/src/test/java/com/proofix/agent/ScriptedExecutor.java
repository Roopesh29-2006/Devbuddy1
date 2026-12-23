package com.proofix.agent;

import com.proofix.agent.tools.StepUpExecutor;
import com.proofix.runner.angio.LatencyStats;
import com.proofix.runner.angio.LoadGenerator;
import com.proofix.runner.angio.StepUp;
import com.proofix.runner.angio.StepUpRun;
import com.proofix.runner.angio.TraceFile;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.IntFunction;

/**
 * Stands in for the runner's step-up: no load is sent. It calls the listener like the real one,
 * moves the fake clock by each level's time (plus {@code warmupTook} for the warm-up), and builds
 * each level from {@code level(users)}; the breaking point and early stop come from the runner's
 * own {@link StepUp} rules.
 */
public final class ScriptedExecutor implements StepUpExecutor {

    private final FakeClock clock;
    private final IntFunction<LoadGenerator.Result> level;
    public Duration warmupTook = Duration.ofSeconds(10);
    /** Extra clock time per level beyond its planned duration. */
    public Duration levelOverrun = Duration.ZERO;
    public final List<StepUpRun.Prepared> runs = new ArrayList<>();
    /** When true, each level sends one numbers-so-far snapshot halfway through (as the real one does every second). */
    public boolean liveSnapshots;
    /** Called after each level with (users, runId), e.g. to put a mapped run on the map. */
    public java.util.function.BiConsumer<Integer, String> onLevel = (u, id) -> { };

    public ScriptedExecutor(FakeClock clock, IntFunction<LoadGenerator.Result> level) {
        this.clock = clock;
        this.level = level;
    }

    /** A healthy app: avg 12 ms + users/10, p95 twice that, no errors. */
    public static ScriptedExecutor healthy(FakeClock clock) {
        return new ScriptedExecutor(clock, users -> result(1000L * users, 0, 0, 12 + users / 10, 25 + users / 5));
    }

    public static LoadGenerator.Result result(long answered, long errors, long rateLimited, long avgMs, long p95Ms) {
        long ms = 1_000_000L;
        return new LoadGenerator.Result(0, Duration.ofSeconds(30).toNanos(), answered + rateLimited, answered - errors, errors,
                errors == 0 ? Map.of() : Map.of("500", errors),
                new LatencyStats(answered, avgMs * ms, avgMs * ms, p95Ms * ms, 2 * p95Ms * ms, 2 * p95Ms * ms), (answered + rateLimited) / 30.0,
                false, rateLimited, rateLimited == 0 ? Map.of() : Map.of("429", rateLimited));
    }

    public int calls() {
        return runs.size();
    }

    @Override
    public StepUpRun.Result run(StepUpRun.Prepared p, StepUpRun.Listener listener) {
        runs.add(p);
        StepUpRun.Request r = p.request();
        if (p.warm() != null) {
            listener.warmup(r.levels().get(0), r.warmup());
            clock.advance(warmupTook);
        }
        String folder = String.format("20261126-2015%02d-abcdef", runs.size());
        List<StepUp.Level> measured = new ArrayList<>();
        List<String> folders = new ArrayList<>();
        List<String> ids = new ArrayList<>();
        List<String> notMapped = new ArrayList<>();
        List<Integer> skipped = new ArrayList<>();
        StepUp.EarlyStop stop = null;
        for (int i = 0; i < r.levels().size(); i++) {
            int users = r.levels().get(i);
            if (!listener.beforeLevel(users, r.perLevel())) {
                skipped.addAll(r.levels().subList(i, r.levels().size()));
                break;
            }
            LoadGenerator.Result result = level.apply(users);
            if (liveSnapshots) {
                listener.second(new LoadGenerator.Snapshot(users, r.perLevel().toMillis() / 2, result.requests() / 2, result.errors() / 2,
                        result.rateLimited() / 2, result.latency().avgNanos() / 1e6,
                        result.latency().p50Nanos() / 1e6, result.latency().p95Nanos() / 1e6, result.latency().p99Nanos() / 1e6));
            }
            clock.advance(r.perLevel().plus(levelOverrun));
            StepUp.Level l = new StepUp.Level(users, result, new TraceFile.Measure(100, 53, 53, 53,
                    new LatencyStats(0, 0, 0, 0, 0, 0), 0, 0));
            String f = String.format("users-%03d", users);
            measured.add(l);
            folders.add(f);
            ids.add(folder + "-" + f);
            notMapped.add(null);
            onLevel.accept(users, folder + "-" + f);
            listener.levelDone(l, f, folder + "-" + f, null);
            stop = StepUp.earlyStop(measured, r.levels());
            if (stop != null) break;
        }
        StepUp.BreakingPoint bp = StepUp.breakingPoint(measured);
        return new StepUpRun.Result(Path.of(folder), p.aim(), measured, folders, ids, notMapped, bp, stop, skipped,
                StepUp.text(r.path(), r.perLevel(), measured, bp, stop));
    }
}
