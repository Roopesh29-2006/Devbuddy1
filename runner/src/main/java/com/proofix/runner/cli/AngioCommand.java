package com.proofix.runner.cli;

import com.proofix.runner.angio.AgentConfig;
import com.proofix.runner.angio.AngioException;
import com.proofix.runner.angio.AngioPaths;
import com.proofix.runner.angio.LiveSettings;
import com.proofix.runner.angio.LoadGenerator;
import com.proofix.runner.angio.Measurement;
import com.proofix.runner.angio.OtelAgent;
import com.proofix.runner.angio.PlainSummary;
import com.proofix.runner.angio.RunMapper;
import com.proofix.runner.angio.StepUp;
import com.proofix.runner.angio.StepUpRun;
import com.proofix.runner.graph.store.DyeAim;
import com.proofix.runner.graph.store.GraphQueries;
import com.proofix.runner.graph.store.GraphStore;
import com.proofix.runner.graph.store.RunQueries;
import com.proofix.runner.graph.store.RunStore;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@code angio aim|measure|stepup|verify-agent}: the angiogram's measuring step.
 * <ul>
 *   <li>{@code aim --graph g.rl --endpoint "POST /checkout"} writes the agent config (method
 *   include list from the graph, traces to the live trace file) into the data folder and prints
 *   the include setting.</li>
 *   <li>{@code measure --graph g.rl --endpoint "POST /checkout" --base-url http://localhost:8080
 *   --users 50 --duration 60s [--ramp-up 10s] [--body JSON | --body-file f]} sends the load,
 *   waits for the trace file to settle, and saves {@code load-summary.json} and the new trace
 *   lines in a fresh run folder.</li>
 *   <li>{@code stepup --graph g.rl --endpoint "POST /checkout" --base-url http://localhost:8080
 *   --levels 10,25,50,100,200 --duration 30s [--warmup 10s] [--ramp-up 5s] [--body | --body-file]}
 *   runs a warm-up once, then a measure at each level in order (same rules and caps), saves one
 *   folder per level and {@code stepup-summary.json}, and prints the breaking point.</li>
 *   <li>{@code map --graph g.rl --run <run folder>} puts a measure run (or a step-up level
 *   folder) onto the graph as a Run node beside the code graph and prints where the time went.
 *   {@code stepup} maps every level the same way by itself.</li>
 *   <li>{@code verify-agent [jar]} checks the agent jar against the pins.</li>
 * </ul>
 * Writes run folders only below the DevBuddy data folder; no process is started. The graph:
 * {@code scan} creates it; {@code map} and {@code stepup} write to it (a temp copy next to it,
 * then an atomic replace; if the replace fails, for example because another program has the
 * file open on Windows, the command fails with a clear message and the original is untouched);
 * {@code aim}, {@code measure} and {@code ask} only read it. Existing code-graph nodes and edges
 * are never changed. Exit codes: 0 ok, 2 usage, 3 graph unreadable, 4 output (or graph)
 * unwritable, 5 refused (loopback rule, caps, agent check, unknown endpoint, run folder outside
 * the data folder), 1 unexpected failure.
 */
final class AngioCommand {
    private AngioCommand() {}

    static final int GRAPH_UNREADABLE = 3;
    static final int REFUSED = 5;

    static final String USAGE =
            "usage: devbuddy-runner angio aim --graph <g.rl> --endpoint \"<METHOD> <PATH>\"\n"
                    + "       devbuddy-runner angio measure --graph <g.rl> --endpoint \"<METHOD> <PATH>\" --base-url <url>"
                    + " --users N --duration 60s [--ramp-up 10s] [--body <json> | --body-file <file>]\n"
                    + "       devbuddy-runner angio stepup --graph <g.rl> --endpoint \"<METHOD> <PATH>\" --base-url <url>"
                    + " --levels 10,25,50,100,200 --duration 30s [--warmup 10s] [--ramp-up 5s]"
                    + " [--body <json> | --body-file <file>]\n"
                    + "       devbuddy-runner angio map --graph <g.rl> --run <run folder>\n"
                    + "       devbuddy-runner angio verify-agent [<agent.jar>]";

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
                case "stepup" -> stepup(options(args), p, out, err);
                case "map" -> map(options(args), p, out, err);
                case "verify-agent" -> verifyAgent(args, p, out, err);
                default -> throw new Usage("unknown angio command");
            };
        } catch (Usage e) {
            err.println("error: " + e.getMessage());
            err.println(USAGE);
            return Cli.USAGE_ERROR;
        } catch (DyeAim.AimException | AngioException | GraphQueries.QuestionException e) {
            err.println("error: " + e.getMessage());
            return REFUSED;
        } catch (RunStore.WriteException e) {
            err.println("error: " + e.getMessage());
            return Cli.OUTPUT_UNWRITABLE;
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
        only(o, "graph", "endpoint", "sample");
        String[] ep = endpoint(o);
        double ratio = o.containsKey("sample") ? AgentConfig.checkSample(ratio(o.get("sample"))) : AgentConfig.SAMPLE_RATIO;
        DyeAim.Aim aim = DyeAim.aim(Path.of(need(o, "graph")), ep[0], ep[1]);
        String yaml = AgentConfig.yaml(aim, p.liveTraces(), ratio);
        Files.createDirectories(p.live());
        Measurement.writeAtomically(p.agentConfig(), yaml.getBytes(StandardCharsets.UTF_8));
        Measurement.writeAtomically(p.live().resolve(LiveSettings.AGENT_SETTINGS),
                LiveSettings.agentSettingsJson(ratio).getBytes(StandardCharsets.UTF_8));
        Measurement.writeAtomically(p.live().resolve("include.txt"), (aim.includeSetting() + "\n").getBytes(StandardCharsets.UTF_8));
        out.println(aim.includeSetting());
        err.println("aim: " + aim.methodCount() + " method(s) in " + aim.methodsByClass().size() + " class(es) for "
                + aim.method() + " " + aim.path() + (aim.depthLimitReached() ? " (depth limit reached; some calls not dyed)" : ""));
        if (!aim.skippedAccessors().isEmpty()) {
            err.println("aim: " + aim.skippedAccessors().size() + " plain accessor(s) not dyed: "
                    + String.join(", ", aim.skippedAccessors()));
        }
        err.println("aim: sample ratio " + ratio + " (" + PlainSummary.ratio(ratio) + " of requests traced)");
        err.println("aim: agent config " + p.agentConfig());
        return Cli.OK;
    }

    // --- map --------------------------------------------------------------------------------

    private static int map(Map<String, String> o, AngioPaths p, PrintStream out, PrintStream err)
            throws Usage, DyeAim.AimException, GraphStore.GraphStoreException, AngioException, GraphQueries.QuestionException {
        only(o, "graph", "run");
        Path graph = Path.of(need(o, "graph"));
        RunMapper.Mapped r = RunMapper.map(graph, Path.of(need(o, "run")), p);
        Map<String, Object> hot = RunQueries.hotspots(graph, r.method(), r.path(), r.run().id());
        out.println(hot.get("summary"));
        err.println(mapLine(r));
        return Cli.OK;
    }

    /** The console line after a mapping: what was stored and the unmatched spans by kind (counts). */
    static String mapLine(RunMapper.Mapped r) {
        StringBuilder s = new StringBuilder("map: run ").append(r.run().id()).append(" (").append(r.run().kind()).append(") on ")
                .append(r.method()).append(' ').append(r.path()).append(": ").append(r.run().measured().size()).append(" method(s), ")
                .append(r.run().observed().size()).append(" datastore(s) measured");
        List<String> kinds = new ArrayList<>();
        r.metrics().unmatchedSpansByKind().forEach((k, v) -> kinds.add(k + " " + v));
        s.append("; unmatched spans by kind: ").append(kinds.isEmpty() ? "none" : String.join(", ", kinds));
        if (r.metrics().orphanSpans() > 0) s.append(" (").append(r.metrics().orphanSpans()).append(" without a parent in the request)");
        if (r.metrics().badLines() > 0) s.append("; ").append(r.metrics().badLines()).append(" unreadable trace line(s) skipped");
        if (r.metrics().untrackedSpans() > 0) s.append("; ").append(r.metrics().untrackedSpans()).append(" span(s) over the memory bound skipped");
        return s.toString();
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
        StepUpRun.noPathVariables(ep[1]);
        byte[] body = body(o);
        int users = intValue(need(o, "users"), "--users");
        Duration duration = duration(need(o, "duration"), "--duration");
        Duration ramp = o.containsKey("ramp-up") ? duration(o.get("ramp-up"), "--ramp-up") : Duration.ZERO;
        LoadGenerator.Spec spec = new LoadGenerator.Spec(need(o, "base-url"), ep[0], ep[1], body, users, duration, ramp);
        LoadGenerator.validate(spec); // loopback rule and caps before anything else
        DyeAim.Aim aim = DyeAim.aim(Path.of(need(o, "graph")), ep[0], ep[1]); // the endpoint must be in the graph

        Files.createDirectories(p.runs());
        err.println("measure: " + users + " user(s) for " + PlainSummary.duration(duration) + " against "
                + aim.method() + " " + aim.path() + " ...");
        LiveSettings.Runtime rt = runtime(p, err, "measure");
        Measurement.Measured r = Measurement.measureLevel(spec, aim, p.liveTraces(), rt,
                started -> Measurement.newRunDir(p.runs(), started));
        out.println(r.summary());
        err.println("measure: run folder " + r.dir());
        return Cli.OK;
    }

    // --- stepup -----------------------------------------------------------------------------

    static final Duration DEFAULT_WARMUP = StepUpRun.DEFAULT_WARMUP;

    private static int stepup(Map<String, String> o, AngioPaths p, PrintStream out, PrintStream err)
            throws Usage, DyeAim.AimException, GraphStore.GraphStoreException, AngioException, IOException {
        only(o, "graph", "endpoint", "base-url", "levels", "duration", "warmup", "ramp-up", "body", "body-file");
        String[] ep = endpoint(o);
        StepUpRun.noPathVariables(ep[1]);
        byte[] body = body(o);
        List<Integer> levels = levels(need(o, "levels"));
        Duration duration = duration(need(o, "duration"), "--duration");
        Duration warmup = o.containsKey("warmup") ? duration(o.get("warmup"), "--warmup") : DEFAULT_WARMUP;
        Duration ramp = o.containsKey("ramp-up") ? duration(o.get("ramp-up"), "--ramp-up") : Duration.ZERO;
        String base = need(o, "base-url");

        // every rule is checked before any request is sent
        StepUpRun.Prepared prepared = StepUpRun.prepare(new StepUpRun.Request(Path.of(need(o, "graph")), base, ep[0], ep[1],
                body, levels, duration, warmup, ramp));
        DyeAim.Aim aim = prepared.aim();

        LiveSettings.Runtime rt = runtime(p, err, "stepup");
        StepUpRun.Result r = StepUpRun.run(prepared, p, rt, new StepUpRun.Listener() {
            @Override
            public void warmup(int users, Duration d) {
                err.println("stepup: warm-up, " + users + " user(s) for " + PlainSummary.duration(d) + " (not counted) ...");
            }

            @Override
            public boolean beforeLevel(int users, Duration d) {
                err.println("stepup: " + users + " user(s) for " + PlainSummary.duration(d) + " against "
                        + aim.method() + " " + aim.path() + " ...");
                return true;
            }

            @Override
            public void levelDone(StepUp.Level level, String folder, String runId, String reason) {
                err.println("stepup: " + folder + (reason == null ? " mapped onto the graph" : " not mapped: " + reason));
            }
        });
        out.println(r.text());
        err.println("stepup: folder " + r.folder());
        return Cli.OK;
    }

    /** Reads what the app was started with and prints its warnings. */
    private static LiveSettings.Runtime runtime(AngioPaths p, PrintStream err, String cmd) {
        LiveSettings.Runtime rt = LiveSettings.read(p.live());
        for (String w : rt.warnings()) err.println(cmd + ": warning: " + w);
        err.println(cmd + ": sample ratio " + rt.sampleRatio() + " (" + rt.sampleSource() + "), pool size "
                + (rt.poolSize() == null ? rt.poolSizeSource() : rt.poolSize() + " (" + rt.poolSizeSource() + ")"));
        return rt;
    }

    private static double ratio(String v) throws Usage {
        try {
            if (!v.matches("\\d{0,3}(\\.\\d{1,6})?") || v.isEmpty() || v.equals(".")) throw new NumberFormatException();
            return Double.parseDouble(v);
        } catch (NumberFormatException e) {
            throw new Usage("--sample must be a decimal number like 0.1");
        }
    }

    /** "10,25,50": whole numbers only; the caps are checked by {@link StepUp#checkLevels}. */
    static List<Integer> levels(String v) throws Usage {
        List<Integer> out = new ArrayList<>();
        for (String part : v.split(",", -1)) {
            String t = part.trim();
            if (!t.matches("\\d{1,6}")) throw new Usage("--levels must be whole numbers separated by commas, like 10,25,50");
            out.add(Integer.parseInt(t));
        }
        return out;
    }

    private static byte[] body(Map<String, String> o) throws Usage, AngioException {
        if (o.containsKey("body") && o.containsKey("body-file")) throw new Usage("use --body or --body-file, not both");
        return o.containsKey("body") ? o.get("body").getBytes(StandardCharsets.UTF_8)
                : o.containsKey("body-file") ? bodyFile(Path.of(o.get("body-file"))) : null;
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
}
