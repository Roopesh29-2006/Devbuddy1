package com.proofix.runner.cli;

import com.proofix.runner.angio.AgentConfig;
import com.proofix.runner.angio.AngioException;
import com.proofix.runner.angio.AngioPaths;
import com.proofix.runner.angio.LoadGenerator;
import com.proofix.runner.angio.OtelAgent;
import com.proofix.runner.angio.PlainSummary;
import com.proofix.runner.angio.TraceFile;
import com.proofix.runner.facts.FactsWriter;
import com.proofix.runner.graph.store.DyeAim;
import com.proofix.runner.graph.store.GraphStore;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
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
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@code angio aim|measure|verify-agent}: the angiogram's measuring step.
 * <ul>
 *   <li>{@code aim --graph g.rl --endpoint "POST /checkout"} writes the agent config (method
 *   include list from the graph, traces to the live trace file) into the data folder and prints
 *   the include setting.</li>
 *   <li>{@code measure --graph g.rl --endpoint "POST /checkout" --base-url http://localhost:8080
 *   --users 50 --duration 60s [--ramp-up 10s] [--body JSON | --body-file f]} sends the load,
 *   waits for the trace file to settle, and saves {@code load-summary.json} and the new trace
 *   lines in a fresh run folder.</li>
 *   <li>{@code verify-agent [jar]} checks the agent jar against the pins.</li>
 * </ul>
 * Writes only below the DevBuddy data folder; the graph is opened read-only; no process is
 * started. Exit codes: 0 ok, 2 usage, 3 graph unreadable, 4 output unwritable, 5 refused
 * (loopback rule, caps, agent check, unknown endpoint), 1 unexpected failure.
 */
final class AngioCommand {
    private AngioCommand() {}

    static final int GRAPH_UNREADABLE = 3;
    static final int REFUSED = 5;

    static final String USAGE =
            "usage: devbuddy-runner angio aim --graph <g.rl> --endpoint \"<METHOD> <PATH>\"\n"
                    + "       devbuddy-runner angio measure --graph <g.rl> --endpoint \"<METHOD> <PATH>\" --base-url <url>"
                    + " --users N --duration 60s [--ramp-up 10s] [--body <json> | --body-file <file>]\n"
                    + "       devbuddy-runner angio verify-agent [<agent.jar>]";

    /** How long to wait for the agent's last export after the load stops. */
    static final Duration SETTLE_MAX = Duration.ofSeconds(15);
    static final Duration SETTLE_POLL = Duration.ofMillis(500);
    /** Size checks in a row with no growth before the trace file counts as settled. */
    static final int SETTLE_STABLE_POLLS = 3;

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final DateTimeFormatter RUN_ID = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault());
    private static final Pattern DURATION = Pattern.compile("(\\d{1,7})(ms|s|m)?");

    private static final class Usage extends Exception {
        Usage(String message) {
            super(message);
        }
    }

    static int run(String[] args, PrintStream out, PrintStream err) {
        return run(args, out, err, null);
    }

    /** {@code paths} null: from the system (tests pass a temp data folder). */
    static int run(String[] args, PrintStream out, PrintStream err, AngioPaths paths) {
        if (args.length < 2) {
            err.println(USAGE);
            return Cli.USAGE_ERROR;
        }
        try {
            AngioPaths p = paths != null ? paths : AngioPaths.fromSystem();
            return switch (args[1]) {
                case "aim" -> aim(options(args), p, out, err);
                case "measure" -> measure(options(args), p, out, err);
                case "verify-agent" -> verifyAgent(args, p, out, err);
                default -> throw new Usage("unknown angio command");
            };
        } catch (Usage e) {
            err.println("error: " + e.getMessage());
            err.println(USAGE);
            return Cli.USAGE_ERROR;
        } catch (DyeAim.AimException | AngioException e) {
            err.println("error: " + e.getMessage());
            return REFUSED;
        } catch (GraphStore.GraphStoreException e) {
            err.println("error: " + e.getMessage());
            return GRAPH_UNREADABLE;
        } catch (IOException e) {
            err.println("error: could not write to the DevBuddy data folder");
            return Cli.OUTPUT_UNWRITABLE;
        } catch (RuntimeException e) {
            err.println("error: angio failed (" + e.getClass().getSimpleName() + ")");
            return Cli.INTERNAL_ERROR;
        }
    }

    // --- aim --------------------------------------------------------------------------------

    private static int aim(Map<String, String> o, AngioPaths p, PrintStream out, PrintStream err)
            throws Usage, DyeAim.AimException, GraphStore.GraphStoreException, AngioException, IOException {
        only(o, "graph", "endpoint");
        String[] ep = endpoint(o);
        DyeAim.Aim aim = DyeAim.aim(Path.of(need(o, "graph")), ep[0], ep[1]);
        String yaml = AgentConfig.yaml(aim, p.liveTraces());
        Files.createDirectories(p.live());
        writeAtomically(p.agentConfig(), yaml.getBytes(StandardCharsets.UTF_8));
        writeAtomically(p.live().resolve("include.txt"), (aim.includeSetting() + "\n").getBytes(StandardCharsets.UTF_8));
        out.println(aim.includeSetting());
        err.println("aim: " + aim.methodCount() + " method(s) in " + aim.methodsByClass().size() + " class(es) for "
                + aim.method() + " " + aim.path() + (aim.depthLimitReached() ? " (depth limit reached; some calls not dyed)" : ""));
        if (!aim.skippedAccessors().isEmpty()) {
            err.println("aim: " + aim.skippedAccessors().size() + " plain accessor(s) not dyed: "
                    + String.join(", ", aim.skippedAccessors()));
        }
        err.println("aim: agent config " + p.agentConfig());
        return Cli.OK;
    }

    // --- verify-agent -----------------------------------------------------------------------

    private static int verifyAgent(String[] args, AngioPaths p, PrintStream out, PrintStream err)
            throws Usage, AngioException {
        if (args.length > 3) throw new Usage("verify-agent takes at most one jar path");
        Path jar = args.length == 3 ? Path.of(args[2]) : p.agentJar();
        OtelAgent.verify(jar);
        out.println(jar.toAbsolutePath().normalize());
        err.println("verify-agent: OpenTelemetry agent " + OtelAgent.VERSION + " matches the pinned SHA-256");
        return Cli.OK;
    }

    // --- measure ----------------------------------------------------------------------------

    private static int measure(Map<String, String> o, AngioPaths p, PrintStream out, PrintStream err)
            throws Usage, DyeAim.AimException, GraphStore.GraphStoreException, AngioException, IOException {
        only(o, "graph", "endpoint", "base-url", "users", "duration", "ramp-up", "body", "body-file");
        String[] ep = endpoint(o);
        if (ep[1].contains("{")) {
            throw new AngioException("endpoints with path variables ({...}) are not supported yet");
        }
        if (o.containsKey("body") && o.containsKey("body-file")) throw new Usage("use --body or --body-file, not both");
        int users = intValue(need(o, "users"), "--users");
        Duration duration = duration(need(o, "duration"), "--duration");
        Duration ramp = o.containsKey("ramp-up") ? duration(o.get("ramp-up"), "--ramp-up") : Duration.ZERO;
        byte[] body = o.containsKey("body") ? o.get("body").getBytes(StandardCharsets.UTF_8)
                : o.containsKey("body-file") ? bodyFile(Path.of(o.get("body-file"))) : null;
        LoadGenerator.Spec spec = new LoadGenerator.Spec(need(o, "base-url"), ep[0], ep[1], body, users, duration, ramp);
        LoadGenerator.validate(spec); // loopback rule and caps before anything else
        DyeAim.Aim aim = DyeAim.aim(Path.of(need(o, "graph")), ep[0], ep[1]); // the endpoint must be in the graph

        Path live = p.liveTraces();
        long offset = size(live);
        Files.createDirectories(p.runs());
        err.println("measure: " + users + " user(s) for " + PlainSummary.duration(duration) + " against "
                + aim.method() + " " + aim.path() + " ...");
        LoadGenerator.Result load = new LoadGenerator().run(spec);
        boolean traced = settle(live, offset);

        Path run = newRunDir(p.runs(), load.startedAtEpochMillis());
        Path traces = run.resolve("traces.jsonl");
        long copied = copyNewLines(live, offset, traces);
        TraceFile.Measure m = TraceFile.measure(traces, aim.method(), aim.path(), load.startedAtEpochMillis() * 1_000_000L);
        String summary = PlainSummary.of(aim.path(), users, duration, load, m, AgentConfig.SAMPLE_RATIO);
        Map<String, Object> json = summaryJson(spec, aim, load, m, traced, copied, summary);
        writeAtomically(run.resolve("load-summary.json"), FactsWriter.toBytesInOrder(json));
        out.println(summary);
        err.println("measure: run folder " + run);
        return Cli.OK;
    }

    /** With no growth at all for this long after the load, no agent is writing. */
    static final Duration SETTLE_NO_AGENT = Duration.ofSeconds(3);

    /**
     * Waits until the trace file has not grown for {@link #SETTLE_STABLE_POLLS} polls in a row,
     * at most {@link #SETTLE_MAX}; gives up after {@link #SETTLE_NO_AGENT} when it never grew.
     * Returns whether it grew past {@code offset}.
     */
    static boolean settle(Path live, long offset) {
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

    private static long size(Path f) {
        try {
            return Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS) ? Files.size(f) : 0;
        } catch (IOException e) {
            return 0;
        }
    }

    private static Path newRunDir(Path runs, long startedAtMillis) throws IOException {
        byte[] r = new byte[3];
        RANDOM.nextBytes(r);
        Path dir = runs.resolve(RUN_ID.format(Instant.ofEpochMilli(startedAtMillis)) + "-" + HexFormat.of().formatHex(r));
        return Files.createDirectory(dir);
    }

    private static Map<String, Object> summaryJson(LoadGenerator.Spec spec, DyeAim.Aim aim, LoadGenerator.Result load,
                                                   TraceFile.Measure m, boolean traced, long tracedBytes, String summary) {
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
        j.put("requestsPerSecond", round(load.requestsPerSecond()));
        j.put("latencyMs", latency(load.latency()));
        j.put("stoppedAtRequestCap", load.stoppedAtRequestCap());
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("file", "traces.jsonl");
        t.put("bytes", tracedBytes);
        t.put("traceFileGrew", traced);
        t.put("sampleRatio", AgentConfig.SAMPLE_RATIO);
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
        j.put("agentVersion", OtelAgent.VERSION);
        j.put("summary", summary);
        return j;
    }

    private static Map<String, Object> latency(com.proofix.runner.angio.LatencyStats l) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("avg", round(l.avgNanos() / 1e6));
        m.put("p50", round(l.p50Nanos() / 1e6));
        m.put("p95", round(l.p95Nanos() / 1e6));
        m.put("max", round(l.maxNanos() / 1e6));
        return m;
    }

    private static double round(double v) {
        return Math.round(v * 1000) / 1000.0;
    }

    // --- options ----------------------------------------------------------------------------

    /** {@code --name value} pairs after the subcommand; each at most once. */
    private static Map<String, String> options(String[] args) throws Usage {
        Map<String, String> o = new LinkedHashMap<>();
        for (int i = 2; i < args.length; i++) {
            String a = args[i];
            if (!a.startsWith("--") || a.length() < 3) throw new Usage("unexpected argument " + a);
            if (i + 1 >= args.length) throw new Usage(a + " needs a value");
            if (o.put(a.substring(2), args[++i]) != null) throw new Usage(a + " given twice");
        }
        return o;
    }

    private static void only(Map<String, String> o, String... allowed) throws Usage {
        for (String k : o.keySet()) {
            if (!java.util.List.of(allowed).contains(k)) throw new Usage("unknown option --" + k);
        }
    }

    private static String need(Map<String, String> o, String k) throws Usage {
        String v = o.get(k);
        if (v == null || v.isEmpty()) throw new Usage("--" + k + " is required");
        return v;
    }

    private static String[] endpoint(Map<String, String> o) throws Usage {
        String[] parts = need(o, "endpoint").trim().split("\\s+");
        if (parts.length != 2 || !parts[1].startsWith("/")) throw new Usage("--endpoint must be \"<METHOD> <PATH>\"");
        return new String[] {parts[0].toUpperCase(Locale.ROOT), parts[1]};
    }

    private static int intValue(String v, String name) throws Usage {
        try {
            return Integer.parseInt(v);
        } catch (NumberFormatException e) {
            throw new Usage(name + " must be a whole number");
        }
    }

    /** "60s", "2m", "500ms", or a bare number of seconds. */
    static Duration duration(String v, String name) throws Usage {
        Matcher mt = DURATION.matcher(v.trim().toLowerCase(Locale.ROOT));
        if (!mt.matches()) throw new Usage(name + " must look like 60s, 2m or 500ms");
        long n = Long.parseLong(mt.group(1));
        String unit = mt.group(2) == null ? "s" : mt.group(2);
        return switch (unit) {
            case "ms" -> Duration.ofMillis(n);
            case "m" -> Duration.ofMinutes(n);
            default -> Duration.ofSeconds(n);
        };
    }

    private static byte[] bodyFile(Path f) throws AngioException {
        try {
            if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) throw new AngioException("--body-file is not a regular file");
            if (Files.size(f) > 64 * 1024) throw new AngioException("--body-file is larger than 64 KB");
            return Files.readAllBytes(f);
        } catch (IOException e) {
            throw new AngioException("--body-file could not be read");
        }
    }

    private static void writeAtomically(Path target, byte[] bytes) throws IOException {
        Path tmp = target.resolveSibling("." + target.getFileName() + "." + HexFormat.of().formatHex(rand()) + ".tmp");
        try {
            Files.write(tmp, bytes, StandardOpenOption.CREATE_NEW);
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static byte[] rand() {
        byte[] b = new byte[6];
        RANDOM.nextBytes(b);
        return b;
    }
}
