package com.proofix.runner.angio;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.proofix.runner.graph.store.DyeAim;
import com.proofix.runner.graph.store.GraphStore;
import com.proofix.runner.graph.store.RunStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * {@code angio map}: reads one run folder ({@code load-summary.json} + {@code traces.jsonl}),
 * matches its spans to the graph ({@link SpanMatcher}), measures them ({@link RunMetrics}) and
 * stores the result beside the graph ({@link RunStore}).
 *
 * <p>Only folders the angiogram made are accepted: a measure run folder directly in
 * {@link AngioPaths#runs()}, or a level folder ({@code users-NNN}) of a step-up in
 * {@link AngioPaths#stepups()}; no part of the way there may be a symbolic link or junction.
 * The run id is the folder name (a step-up level: step-up folder name + "-" + level folder name).
 */
public final class RunMapper {
    private RunMapper() {}

    static final long MAX_SUMMARY_BYTES = 1024 * 1024;
    private static final Pattern RUN_FOLDER = Pattern.compile("\\d{8}-\\d{6}-[0-9a-f]{6}");
    private static final Pattern LEVEL_FOLDER = Pattern.compile("users-\\d{3}");
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Where a run folder sits: its id and kind ("measure" or "stepup-level"). */
    public record Located(Path folder, String id, String kind) {}

    /** The stored run and the metrics it came from (the unmatched breakdown and counts for the console). */
    public record Mapped(RunStore.RunData run, RunMetrics.Result metrics, String method, String path) {}

    public static Mapped map(Path graph, Path runFolder, AngioPaths paths)
            throws AngioException, GraphStore.GraphStoreException, DyeAim.AimException {
        return map(graph, locate(runFolder, paths));
    }

    static Mapped map(Path graph, Located at) throws AngioException, GraphStore.GraphStoreException, DyeAim.AimException {
        JsonNode s = summary(at.folder().resolve("load-summary.json"));
        String[] ep = s.path("endpoint").asText("").trim().split("\\s+");
        if (ep.length != 2 || !ep[1].startsWith("/")) throw new AngioException("load-summary.json has no endpoint");
        Instant started;
        try {
            started = Instant.parse(s.path("startedAt").asText(""));
        } catch (DateTimeParseException e) {
            throw new AngioException("load-summary.json has no valid start time");
        }
        SpanMatcher.Catalog catalog = RunStore.catalog(graph, ep[0], ep[1]);
        long since = started.getEpochSecond() * 1_000_000_000L + started.getNano();
        RunMetrics.Result m = RunMetrics.measure(regular(at.folder().resolve("traces.jsonl")), catalog, since);
        if (m.tracedRequests() == 0) throw new AngioException("the run has no traced requests of " + ep[0] + " " + ep[1] + "; nothing to map");
        RunStore.RunData run = build(at, s, catalog.endpoint().key(), started, m);
        RunStore.write(graph, run);
        return new Mapped(run, m, catalog.endpoint().method(), catalog.endpoint().path());
    }

    static RunStore.RunData build(Located at, JsonNode s, String endpointKey, Instant started, RunMetrics.Result m) {
        double n = m.tracedRequests();
        List<RunStore.Measured> measured = new ArrayList<>();
        List<RunStore.Observed> observed = new ArrayList<>();
        List<RunStore.Pooled> pooled = new ArrayList<>();
        for (RunMetrics.NodeStat x : m.nodes().values()) {
            if (x.target() == SpanMatcher.Target.METHOD) {
                measured.add(new RunStore.Measured(x.key(), round(x.spans() / n), ms(x.totalNanos() / n), ms(x.selfNanos() / n),
                        round(m.share(x.selfNanos())), x.spans(), x.byName()));
            } else if (x.target() == SpanMatcher.Target.POOL) {
                pooled.add(new RunStore.Pooled(x.key(), round(x.spans() / n), ms(x.totalNanos() / n), ms(x.selfNanos() / n),
                        round(m.share(x.selfNanos())), x.spans()));
            } else {
                observed.add(new RunStore.Observed(x.key(), round(x.spans() / n), ms(x.selfNanos() / n), round(m.share(x.selfNanos()))));
            }
        }
        Map<String, Double> byKind = new TreeMap<>();
        m.unmatchedSelfNanosByKind().forEach((k, v) -> byKind.put(k, round(m.share(v))));
        JsonNode lat = s.path("latencyMs");
        return new RunStore.RunData(at.id(), at.kind(), endpointKey, s.path("users").asLong(0), s.path("durationSeconds").asDouble(0),
                started.toString(), s.path("trace").path("sampleRatio").asDouble(0), m.tracedRequests(), s.path("requests").asLong(0),
                lat.path("avg").asDouble(0), lat.path("p95").asDouble(0), s.path("errors").asLong(0),
                s.path("agentVersion").asText(""), ms(m.endpointSelfNanos() / n), round(m.share(m.endpointSelfNanos())),
                measured, observed, round(m.share(m.unmatchedSelfNanos())), byKind, pooled, poolSize(s), poolSource(s),
                s.path("rateLimited").isIntegralNumber() ? Long.valueOf(s.path("rateLimited").asLong()) : null);
    }

    /** The pool size the start script set, only when load-summary.json says it was an override. */
    static Long poolSize(JsonNode s) {
        JsonNode v = s.path("app").path("poolSize");
        return LiveSettings.POOL_OVERRIDE.equals(poolSource(s)) && v.isIntegralNumber() && v.asLong() >= 1
                && v.asLong() <= LiveSettings.MAX_POOL ? v.asLong() : null;
    }

    /** One of the fixed LiveSettings values; anything else (or a run from before 2B-1b-3) is "unknown". */
    static String poolSource(JsonNode s) {
        String v = s.path("app").path("poolSizeSource").asText("");
        return v.equals(LiveSettings.POOL_OVERRIDE) || v.equals(LiveSettings.POOL_NOT_OVERRIDDEN) ? v : LiveSettings.POOL_UNKNOWN;
    }

    /** Accepts only a run folder the angiogram made; see the class comment. */
    public static Located locate(Path runFolder, AngioPaths paths) throws AngioException {
        Path f = runFolder.toAbsolutePath().normalize();
        Path runs = paths.runs().toAbsolutePath().normalize();
        Path stepups = paths.stepups().toAbsolutePath().normalize();
        Path parent = f.getParent();
        String name = f.getFileName() == null ? "" : f.getFileName().toString();
        Located at;
        Path base;
        if (parent != null && parent.equals(runs) && RUN_FOLDER.matcher(name).matches()) {
            at = new Located(f, name, "measure");
            base = runs;
        } else if (parent != null && parent.getParent() != null && parent.getParent().equals(stepups)
                && RUN_FOLDER.matcher(parent.getFileName().toString()).matches() && LEVEL_FOLDER.matcher(name).matches()) {
            at = new Located(f, parent.getFileName() + "-" + name, "stepup-level");
            base = stepups;
        } else {
            throw new AngioException("--run must be a run folder in " + runs + " or a level folder (users-NNN) of a step-up in " + stepups);
        }
        noLinks(base, f);
        return at;
    }

    /** No symbolic link or junction from the data folder's angio dir down to the run folder. */
    private static void noLinks(Path base, Path folder) throws AngioException {
        try {
            for (Path p = folder; p != null && p.startsWith(base); p = p.getParent()) {
                if (Files.isSymbolicLink(p) || !Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                    throw new AngioException("the run folder (or a folder above it) is missing or a link");
                }
            }
            if (!folder.toRealPath().equals(base.toRealPath().resolve(base.relativize(folder)))) {
                throw new AngioException("the run folder is reached through a link or junction");
            }
        } catch (IOException e) {
            throw new AngioException("the run folder could not be read");
        }
    }

    private static Path regular(Path f) throws AngioException {
        if (Files.isSymbolicLink(f) || !Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) {
            throw new AngioException(f.getFileName() + " is missing from the run folder");
        }
        return f;
    }

    private static JsonNode summary(Path f) throws AngioException {
        regular(f);
        try {
            if (Files.size(f) > MAX_SUMMARY_BYTES) throw new AngioException("load-summary.json is larger than 1 MB");
            return JSON.readTree(f.toFile());
        } catch (IOException e) {
            throw new AngioException("load-summary.json could not be read");
        }
    }

    private static double ms(double nanos) {
        return Math.round(nanos / 1e3) / 1e3;
    }

    private static double round(double v) {
        return Math.round(v * 1e4) / 1e4;
    }
}
