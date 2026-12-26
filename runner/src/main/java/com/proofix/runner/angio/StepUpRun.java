package com.proofix.runner.angio;

import com.proofix.runner.facts.FactsWriter;
import com.proofix.runner.graph.store.DyeAim;
import com.proofix.runner.graph.store.GraphStore;
import com.proofix.runner.graph.store.RunStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The step-up test end to end (moved from {@code AngioCommand.stepup} so the CLI and the chat
 * agent run the same code): {@link #prepare} checks every rule before any request is sent;
 * {@link #run} sends the warm-up and the levels, saves one folder per level plus
 * {@code stepup-summary.json} below {@link AngioPaths#stepups()}, and maps each level onto the graph.
 *
 * <p>A {@link Listener} sees the progress and may stop before a level (the chat agent's time
 * budget); the caps of {@link StepUp} and {@link LoadGenerator} are never relaxed.
 */
public final class StepUpRun {
    private StepUpRun() {}

    public static final Duration DEFAULT_WARMUP = Duration.ofSeconds(10);

    /** What to run. {@code body} may be null; {@code rampUp} and {@code warmup} may be zero. */
    public record Request(Path graph, String baseUrl, String method, String path, byte[] body, List<Integer> levels,
                          Duration perLevel, Duration warmup, Duration rampUp) {
        public Request {
            levels = List.copyOf(levels);
        }
    }

    /** A request that passed every check; {@code warm} is null without a warm-up. */
    public record Prepared(Request request, List<LoadGenerator.Spec> specs, LoadGenerator.Spec warm, DyeAim.Aim aim) {}

    /** Progress callbacks, all optional. */
    public interface Listener {
        default void warmup(int users, Duration duration) {}

        /** Called before each level; false skips it and every later level. */
        default boolean beforeLevel(int users, Duration duration) {
            return true;
        }

        /** A level's numbers so far, about once a second while it runs (the level's final numbers come in levelDone). */
        default void second(LoadGenerator.Snapshot snapshot) {}

        /** {@code runId} is null when the level could not be mapped ({@code mapReason} says why). */
        default void levelDone(StepUp.Level level, String folder, String runId, String mapReason) {}
    }

    /**
     * {@code runIds} per measured level (null when not mapped); {@code notRunByCaller}: levels the
     * listener skipped.
     */
    public record Result(Path folder, DyeAim.Aim aim, List<StepUp.Level> levels, List<String> folders, List<String> runIds,
                         List<String> notMapped, StepUp.BreakingPoint breakingPoint, StepUp.EarlyStop earlyStop,
                         List<Integer> notRunByCaller, String text) {}

    /** Paths with variables ({...}) cannot be load-tested yet. */
    public static void noPathVariables(String path) throws AngioException {
        if (path.contains("{")) {
            throw new AngioException("endpoints with path variables ({...}) are not supported yet");
        }
    }

    /** Every rule is checked before any request is sent: caps, loopback, total time, and the endpoint must be in the graph. */
    public static Prepared prepare(Request r) throws AngioException, DyeAim.AimException, GraphStore.GraphStoreException {
        noPathVariables(r.path());
        StepUp.checkLevels(r.levels());
        List<LoadGenerator.Spec> specs = new ArrayList<>();
        for (int users : r.levels()) {
            LoadGenerator.Spec s = new LoadGenerator.Spec(r.baseUrl(), r.method(), r.path(), r.body(), users, r.perLevel(), r.rampUp());
            LoadGenerator.validate(s);
            specs.add(s);
        }
        LoadGenerator.Spec warm = null;
        if (!r.warmup().isZero()) {
            Duration warmRamp = r.rampUp().compareTo(r.warmup()) > 0 ? r.warmup() : r.rampUp();
            warm = new LoadGenerator.Spec(r.baseUrl(), r.method(), r.path(), r.body(), r.levels().get(0), r.warmup(), warmRamp);
            LoadGenerator.validate(warm);
        }
        StepUp.checkTotal(r.levels().size(), r.perLevel(), r.warmup());
        DyeAim.Aim aim = DyeAim.aim(r.graph(), r.method(), r.path()); // the endpoint must be in the graph
        return new Prepared(r, List.copyOf(specs), warm, aim);
    }

    public static Result run(Prepared p, AngioPaths paths, LiveSettings.Runtime rt, Listener listener)
            throws AngioException, IOException {
        Request r = p.request();
        Path live = paths.liveTraces();
        Files.createDirectories(paths.stepups());
        Path parent = Measurement.newRunDir(paths.stepups(), System.currentTimeMillis());
        LoadGenerator.Result warmResult = null;
        if (p.warm() != null) {
            listener.warmup(r.levels().get(0), r.warmup());
            long offset = Measurement.size(live);
            warmResult = new LoadGenerator().run(p.warm());
            Measurement.settle(live, offset); // so the warm-up's last traces do not land in the first level
        }

        List<StepUp.Level> measured = new ArrayList<>();
        List<String> folders = new ArrayList<>();
        List<String> runIds = new ArrayList<>();
        List<String> notMapped = new ArrayList<>(); // per level: null = mapped, else the fixed reason
        List<Integer> skipped = new ArrayList<>();
        StepUp.EarlyStop stop = null;
        for (int i = 0; i < p.specs().size(); i++) {
            LoadGenerator.Spec s = p.specs().get(i);
            if (!listener.beforeLevel(s.users(), r.perLevel())) {
                for (int j = i; j < p.specs().size(); j++) skipped.add(p.specs().get(j).users());
                break;
            }
            String folder = String.format(Locale.ROOT, "users-%03d", s.users());
            Measurement.Measured m = Measurement.measureLevel(s, p.aim(), live, rt,
                    started -> Files.createDirectory(parent.resolve(folder)), listener::second);
            measured.add(m.level());
            folders.add(folder);
            String reason = mapLevel(r.graph(), m.dir(), paths);
            notMapped.add(reason);
            String runId = reason == null ? parent.getFileName() + "-" + folder : null;
            runIds.add(runId);
            listener.levelDone(m.level(), folder, runId, reason);
            stop = StepUp.earlyStop(measured, r.levels());
            if (stop != null) break;
        }

        StepUp.BreakingPoint bp = StepUp.breakingPoint(measured);
        String text = StepUp.text(p.aim().path(), r.perLevel(), measured, bp, stop);
        Map<String, Object> json = stepupJson(r, p.aim(), warmResult, measured, folders, notMapped, bp, stop, text);
        Measurement.writeAtomically(parent.resolve("stepup-summary.json"), FactsWriter.toBytesInOrder(json));
        return new Result(parent, p.aim(), List.copyOf(measured), List.copyOf(folders), java.util.Collections.unmodifiableList(runIds),
                java.util.Collections.unmodifiableList(notMapped), bp, stop, List.copyOf(skipped), text);
    }

    private static Map<String, Object> stepupJson(Request r, DyeAim.Aim aim, LoadGenerator.Result warm,
                                                  List<StepUp.Level> measured, List<String> folders, List<String> notMapped,
                                                  StepUp.BreakingPoint bp, StepUp.EarlyStop stop, String text) {
        List<Integer> levels = r.levels();
        Map<String, Object> j = new LinkedHashMap<>();
        j.put("schemaVersion", 1);
        j.put("endpoint", aim.method() + " " + aim.path());
        j.put("baseUrl", r.baseUrl());
        j.put("fullSpeed", Measurement.fullSpeed.get());
        j.put("levelsPlanned", levels);
        j.put("durationSecondsPerLevel", r.perLevel().toMillis() / 1000.0);
        j.put("rampUpSeconds", r.rampUp().toMillis() / 1000.0);
        Map<String, Object> w = new LinkedHashMap<>();
        w.put("seconds", r.warmup().toMillis() / 1000.0);
        w.put("users", warm == null ? 0 : levels.get(0));
        w.put("requests", warm == null ? 0 : warm.requests());
        w.put("errors", warm == null ? 0 : warm.errors());
        w.put("rateLimited", warm == null ? 0 : warm.rateLimited());
        j.put("warmup", w);
        List<Object> ls = new ArrayList<>();
        for (int i = 0; i < measured.size(); i++) {
            StepUp.Level l = measured.get(i);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("users", l.users());
            m.put("folder", folders.get(i));
            m.put("requests", l.load().requests());
            m.put("errors", l.load().errors());
            m.put("errorShare", Measurement.round(l.errorShare()));
            m.put("rateLimited", l.load().rateLimited());
            m.put("requestsPerSecond", Measurement.round(l.load().requestsPerSecond()));
            m.put("latencyMs", Measurement.latency(l.load().latency()));
            m.put("tracedRequests", l.trace().tracedRequests());
            m.put("dbCallsPerRequestAvg", Measurement.round(l.trace().dbCallsAvg()));
            m.put("stoppedAtRequestCap", l.load().stoppedAtRequestCap());
            m.put("mapped", notMapped.get(i) == null);
            m.put("mapReason", notMapped.get(i));
            ls.add(m);
        }
        j.put("levels", ls);
        Map<String, Object> rule = new LinkedHashMap<>();
        rule.put("p95MoreThanFirstLevelTimes", Slowdown.FACTOR);
        rule.put("p95RiseAtLeastMs", Slowdown.USERS_MIN_RISE_MS);
        rule.put("errorShareAtLeast", StepUp.ERROR_SHARE);
        rule.put("stopWhenErrorShareAbove", StepUp.STOP_ERROR_SHARE);
        j.put("rule", rule);
        j.put("rateLimitedFromUsers", StepUp.rateLimitedFrom(measured));
        if (bp == null) {
            j.put("breakingPoint", null);
        } else {
            Map<String, Object> b = new LinkedHashMap<>();
            b.put("users", bp.users());
            b.put("reason", bp.reason());
            j.put("breakingPoint", b);
        }
        if (stop == null) {
            j.put("stoppedEarly", null);
        } else {
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("afterUsers", stop.afterUsers());
            s.put("reason", stop.reason());
            s.put("notRun", stop.notRun());
            j.put("stoppedEarly", s);
        }
        j.put("agentVersion", OtelAgent.VERSION);
        j.put("summary", text);
        return j;
    }

    /**
     * Maps one step-up level onto the graph. A failure never stops the step-up: it returns a
     * fixed reason (no graph content, no path) and the level is recorded as {@code mapped: false}.
     */
    static String mapLevel(Path graph, Path levelDir, AngioPaths p) {
        try {
            RunMapper.map(graph, levelDir, p);
            return null;
        } catch (RunStore.WriteException e) {
            return "the graph file could not be replaced (another program may have it open)";
        } catch (GraphStore.GraphStoreException e) {
            return "the graph could not be read";
        } catch (DyeAim.AimException e) {
            return "the endpoint is not in the graph";
        } catch (AngioException e) {
            return e.getMessage().contains("no traced requests") ? "the level has no traced requests" : "the level's run folder could not be read";
        } catch (RuntimeException e) {
            return "mapping failed unexpectedly";
        }
    }
}
