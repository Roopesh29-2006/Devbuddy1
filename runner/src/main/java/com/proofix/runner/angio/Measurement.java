package com.proofix.runner.angio;

import com.proofix.runner.facts.FactsWriter;
import com.proofix.runner.graph.store.DyeAim;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.channels.FileChannel;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One measured load run (moved unchanged from {@code AngioCommand} so {@code measure},
 * {@code stepup} and the chat agent share it): send the load, wait for the trace file to settle,
 * copy the new trace lines and write {@code load-summary.json} into the run folder.
 */
public final class Measurement {
    private Measurement() {}

    /** How long to wait for the agent's last export after the load stops. */
    static final Duration SETTLE_MAX = Duration.ofSeconds(15);
    static final Duration SETTLE_POLL = Duration.ofMillis(500);
    /** Size checks in a row with no growth before the trace file counts as settled. */
    static final int SETTLE_STABLE_POLLS = 3;
    /** With no growth at all for this long after the load, no agent is writing. */
    static final Duration SETTLE_NO_AGENT = Duration.ofSeconds(3);

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final DateTimeFormatter RUN_ID = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault());

    /** Whether Windows was asked not to slow the programs down, for the saved runs; DevBuddy says so, the runner alone never asks. */
    public static volatile java.util.function.Supplier<String> fullSpeed = () -> "off";

    /** Creates the folder a measured level is saved in, once its start time is known. */
    public interface LevelDir {
        Path create(long startedAtEpochMillis) throws IOException;
    }

    public record Measured(Path dir, StepUp.Level level, String summary) {}

    /**
     * One measure: send the load, wait for the trace file to settle, copy the new trace lines and
     * write {@code load-summary.json} into the folder {@code dirFor} creates. The spec is validated.
     */
    public static Measured measureLevel(LoadGenerator.Spec spec, DyeAim.Aim aim, Path live, LiveSettings.Runtime rt,
                                        LevelDir dirFor)
            throws AngioException, IOException {
        return measureLevel(spec, aim, live, rt, dirFor, null);
    }

    /** The same, with the load generator's numbers so far about once a second ({@code progress}, or null). */
    public static Measured measureLevel(LoadGenerator.Spec spec, DyeAim.Aim aim, Path live, LiveSettings.Runtime rt,
                                        LevelDir dirFor, LoadGenerator.Progress progress)
            throws AngioException, IOException {
        long offset = size(live);
        LoadGenerator.Result load = new LoadGenerator().run(spec, progress);
        boolean traced = settle(live, offset);

        Path run = dirFor.create(load.startedAtEpochMillis());
        Path traces = run.resolve("traces.jsonl");
        long copied = copyNewLines(live, offset, traces);
        TraceFile.Measure m = TraceFile.measure(traces, aim.method(), aim.path(), load.startedAtEpochMillis() * 1_000_000L);
        String summary = PlainSummary.of(aim.path(), spec.users(), spec.duration(), load, m, rt.sampleRatio());
        Map<String, Object> json = summaryJson(spec, aim, load, m, traced, copied, summary, rt);
        writeAtomically(run.resolve("load-summary.json"), FactsWriter.toBytesInOrder(json));
        return new Measured(run, new StepUp.Level(spec.users(), load, m), summary);
    }

    /** A new run folder named after the start time plus 6 random hex digits. */
    public static Path newRunDir(Path runs, long startedAtMillis) throws IOException {
        byte[] r = new byte[3];
        RANDOM.nextBytes(r);
        Path dir = runs.resolve(RUN_ID.format(Instant.ofEpochMilli(startedAtMillis)) + "-" + HexFormat.of().formatHex(r));
        return Files.createDirectory(dir);
    }

    /**
     * Waits until the trace file has not grown for {@link #SETTLE_STABLE_POLLS} polls in a row,
     * at most {@link #SETTLE_MAX}; gives up after {@link #SETTLE_NO_AGENT} when it never grew.
     * Returns whether it grew past {@code offset}.
     */
    public static boolean settle(Path live, long offset) {
        long start = System.nanoTime();
        long last = size(live);
        int stable = 0;
        while (System.nanoTime() - start < SETTLE_MAX.toNanos()) {
            try {
                Thread.sleep(SETTLE_POLL);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            long now = size(live);
            stable = now == last ? stable + 1 : 0;
            last = now;
            boolean grew = now > offset;
            if (grew && stable >= SETTLE_STABLE_POLLS) break;
            if (!grew && System.nanoTime() - start >= SETTLE_NO_AGENT.toNanos()) break;
        }
        return size(live) > offset;
    }

    /**
     * Copies the bytes the run added (from {@code offset} to the last complete line) to
     * {@code target}. When the file is now shorter (the app restarted), copies it from the start.
     */
    static long copyNewLines(Path live, long offset, Path target) throws IOException {
        long size = size(live);
        long from = size < offset ? 0 : offset;
        if (!Files.isRegularFile(live, LinkOption.NOFOLLOW_LINKS) || size <= from) {
            Files.write(target, new byte[0], StandardOpenOption.CREATE_NEW);
            return 0;
        }
        try (FileChannel in = FileChannel.open(live, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
             OutputStream o = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW)) {
            long end = lastNewline(in, from, size);
            if (end <= from) return 0;
            in.position(from);
            InputStream s = java.nio.channels.Channels.newInputStream(in);
            byte[] buf = new byte[1 << 16];
            long left = end - from;
            while (left > 0) {
                int n = s.read(buf, 0, (int) Math.min(buf.length, left));
                if (n < 0) break;
                o.write(buf, 0, n);
                left -= n;
            }
            return end - from - left;
        }
    }

    /** Position just after the last '\n' in [from, size), or from when there is none. */
    private static long lastNewline(FileChannel in, long from, long size) throws IOException {
        java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(1 << 16);
        long pos = size;
        while (pos > from) {
            long start = Math.max(from, pos - b.capacity());
            b.clear().limit((int) (pos - start));
            in.read(b, start);
            for (int i = b.position() - 1; i >= 0; i--) {
                if (b.get(i) == '\n') return start + i + 1;
            }
            pos = start;
        }
        return from;
    }

    public static long size(Path f) {
        try {
            return Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS) ? Files.size(f) : 0;
        } catch (IOException e) {
            return 0;
        }
    }

    private static Map<String, Object> summaryJson(LoadGenerator.Spec spec, DyeAim.Aim aim, LoadGenerator.Result load,
                                                   TraceFile.Measure m, boolean traced, long tracedBytes, String summary,
                                                   LiveSettings.Runtime rt) {
        Map<String, Object> j = new LinkedHashMap<>();
        j.put("schemaVersion", 1);
        j.put("endpoint", aim.method() + " " + aim.path());
        j.put("baseUrl", spec.baseUrl());
        j.put("users", spec.users());
        j.put("durationSeconds", spec.duration().toMillis() / 1000.0);
        j.put("rampUpSeconds", spec.rampUp().toMillis() / 1000.0);
        j.put("startedAt", Instant.ofEpochMilli(load.startedAtEpochMillis()).toString());
        j.put("elapsedSeconds", round(load.elapsedNanos() / 1e9));
        j.put("requests", load.requests());
        j.put("successes", load.successes());
        j.put("errors", load.errors());
        j.put("errorsByKind", load.errorsByKind());
        j.put("rateLimited", load.rateLimited());
        j.put("rateLimitedByKind", load.rateLimitedByKind());
        j.put("requestsPerSecond", round(load.requestsPerSecond()));
        j.put("latencyMs", latency(load.latency()));
        j.put("stoppedAtRequestCap", load.stoppedAtRequestCap());
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("file", "traces.jsonl");
        t.put("bytes", tracedBytes);
        t.put("traceFileGrew", traced);
        t.put("sampleRatio", rt.sampleRatio());
        t.put("sampleRatioSource", rt.sampleSource());
        t.put("tracedRequests", m.tracedRequests());
        Map<String, Object> db = new LinkedHashMap<>();
        db.put("avg", round(m.dbCallsAvg()));
        db.put("min", m.dbCallsMin());
        db.put("max", m.dbCallsMax());
        t.put("dbCallsPerRequest", db);
        t.put("serverLatencyMs", latency(m.serverLatency()));
        t.put("badLines", m.badLines());
        t.put("untrackedDbSpans", m.untrackedSpans());
        j.put("trace", t);
        j.put("dyedMethods", aim.methodCount());
        Map<String, Object> app = new LinkedHashMap<>();
        app.put("db", rt.db());
        app.put("poolSize", rt.poolSize());
        app.put("poolSizeSource", rt.poolSizeSource());
        j.put("app", app);
        j.put("agentVersion", OtelAgent.VERSION);
        j.put("fullSpeed", fullSpeed.get());
        j.put("summary", summary);
        return j;
    }

    static Map<String, Object> latency(LatencyStats l) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("avg", round(l.avgNanos() / 1e6));
        m.put("p50", round(l.p50Nanos() / 1e6));
        m.put("p95", round(l.p95Nanos() / 1e6));
        m.put("max", round(l.maxNanos() / 1e6));
        return m;
    }

    static double round(double v) {
        return Math.round(v * 1000) / 1000.0;
    }

    /** Writes a temp file next to {@code target}, then moves it over the target atomically. */
    public static void writeAtomically(Path target, byte[] bytes) throws IOException {
        byte[] b = new byte[6];
        RANDOM.nextBytes(b);
        Path tmp = target.resolveSibling("." + target.getFileName() + "." + HexFormat.of().formatHex(b) + ".tmp");
        try {
            Files.write(tmp, bytes, StandardOpenOption.CREATE_NEW);
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
