package com.proofix.agent.tools;

import com.google.genai.types.Type;
import com.proofix.agent.approval.Approver;
import com.proofix.agent.budget.Budget;
import com.proofix.agent.findings.Finding;
import com.proofix.agent.findings.Findings;
import com.proofix.agent.verdict.Target;
import com.proofix.agent.verdict.Verdict;
import com.proofix.runner.angio.AngioException;
import com.proofix.runner.angio.LatencyStats;
import com.proofix.runner.angio.PlainSummary;
import com.proofix.runner.angio.StepUp;
import com.proofix.runner.angio.StepUpRun;
import com.proofix.runner.graph.store.DyeAim;
import com.proofix.runner.graph.store.GraphStore;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code run_stepup(page, levels, secondsPerLevel)}: the one action tool. In this order, all in
 * our code:
 * <ol>
 *   <li>the runner's checks ({@link StepUpRun#prepare}: levels within the caps, loopback, the page
 *       on the map) and ours ({@link #MIN_SECONDS}-{@link #MAX_SECONDS} s per level);</li>
 *   <li>the chat's {@link Budget} (5 tests, 10 minutes), before asking;</li>
 *   <li>the {@link Approver}: only a yes runs the test, a no costs nothing;</li>
 *   <li>the step-up, with progress lines and the budget checked again before every level.</li>
 * </ol>
 * The result holds per-level numbers, whether each level met the chat's {@link Target} (and the
 * verdict line our code computes), the breaking point, the run ids and what the rate limiter did;
 * no folder or path.
 */
public final class StepUpTool extends AgentTool {

    public static final int MIN_SECONDS = com.proofix.agent.Thresholds.MIN_SECONDS_PER_LEVEL;
    public static final int MAX_SECONDS = com.proofix.agent.Thresholds.MAX_SECONDS_PER_LEVEL;
    /** Warm-up before the first level, not counted (the runner's default). */
    public static final Duration WARMUP = StepUpRun.DEFAULT_WARMUP;
    /** Rough extra time per level: the wait for the last traces and the mapping. */
    static final Duration PER_LEVEL_OVERHEAD = com.proofix.agent.Thresholds.PER_LEVEL_OVERHEAD;

    private final Path graph;
    private final String baseUrl;
    private final byte[] body;
    private final Budget budget;
    private final Approver approver;
    private final StepUpExecutor executor;
    private final PrintStream progress;
    private final Target target;

    /** With the default target. */
    public StepUpTool(Path graph, String baseUrl, byte[] body, Budget budget, Approver approver, StepUpExecutor executor,
                      PrintStream progress) {
        this(graph, baseUrl, body, budget, approver, executor, progress, new Target());
    }

    public StepUpTool(Path graph, String baseUrl, byte[] body, Budget budget, Approver approver, StepUpExecutor executor,
                      PrintStream progress, Target target) {
        super("run_stepup", "Runs a step-up load test on one page of the app on this machine: each level sends that many "
                + "virtual users for secondsPerLevel seconds, and the test finds the breaking point. The person is asked "
                + "first and may say no. Each test counts toward the chat's budget of " + Budget.MAX_TESTS + " tests and "
                + Budget.MAX_TIME.toMinutes() + " minutes. Rate-limited answers (HTTP 429, or 503 with Retry-After) are "
                + "counted as rateLimited, never as errors or a breaking point. The result says per level whether the "
                + "response-time target was met (meetsTarget), gives DevBuddy's verdict, and carries DevBuddy's findings "
                + "for the highest level with traced data.");
        this.graph = graph;
        this.baseUrl = baseUrl;
        this.body = body;
        this.budget = budget;
        this.approver = approver;
        this.executor = executor;
        this.progress = progress;
        this.target = target;
    }

    @Override
    public List<Param> params() {
        return List.of(
                Param.of("page", Type.Known.STRING, "The page, for example \"POST /accounts\".", true),
                Param.list("levels", Type.Known.INTEGER, "Virtual users per level, going up, for example [10, 25, 50, 100]. "
                        + "At most " + StepUp.MAX_LEVELS + " levels, each 1 to 200.", true),
                Param.of("secondsPerLevel", Type.Known.INTEGER, "How long each level runs, " + MIN_SECONDS + " to "
                        + MAX_SECONDS + " seconds.", true));
    }

    /** Warm-up + every level + the per-level overhead. */
    public static Duration estimate(int levels, int secondsPerLevel) {
        return WARMUP.plus(Duration.ofSeconds(secondsPerLevel).plus(PER_LEVEL_OVERHEAD).multipliedBy(levels));
    }

    @Override
    protected Map<String, Object> call(Map<String, Object> args) throws ToolException {
        Names.Page page = Names.page(string(args, "page", true));
        List<Integer> levels = integers(args, "levels");
        int seconds = integer(args, "secondsPerLevel");
        if (seconds < MIN_SECONDS || seconds > MAX_SECONDS) {
            throw new ToolException("secondsPerLevel must be between " + MIN_SECONDS + " and " + MAX_SECONDS);
        }
        StepUpRun.Prepared prepared = prepare(page, levels, seconds);

        Duration estimate = estimate(levels.size(), seconds);
        String refusal = budget.refusal(estimate);
        if (refusal != null) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ran", false);
            out.put("refused", refusal);
            out.put("budget", budgetJson());
            out.put("note", "No more load tests in this chat. Report with what is known and list what is still unknown.");
            return out;
        }

        Approver.Proposal proposal = new Approver.Proposal(page.toString(), levels, seconds, estimate);
        if (!approver.approve(proposal)) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ran", false);
            out.put("approved", false);
            out.put("note", "The person said no to this test. Continue without it, or say what cannot be known without it.");
            out.put("budget", budgetJson());
            return out;
        }

        return execute(page, prepared, seconds, "", TAG_STEPUP);
    }

    /** The runner's checks for this page, levels and seconds per level (no budget, no approval). */
    private StepUpRun.Prepared prepare(Names.Page page, List<Integer> levels, int seconds) throws ToolException {
        try {
            return StepUpRun.prepare(new StepUpRun.Request(graph, baseUrl, page.method(), page.path(),
                    page.method().equals("GET") ? null : body, levels, Duration.ofSeconds(seconds), WARMUP, Duration.ZERO));
        } catch (AngioException e) {
            throw new ToolException("not run: " + e.getMessage());
        } catch (DyeAim.AimException e) {
            throw new ToolException("not run: page " + page + " is not on the code map (see list_pages)");
        } catch (GraphStore.GraphStoreException e) {
            throw new ToolException("not run: the code map could not be read (" + e.getMessage() + ")");
        }
    }

    /** Runs the step-up: it counts as one test of the budget, its measured time too. */
    private Map<String, Object> execute(Names.Page page, StepUpRun.Prepared prepared, int seconds, String prefix, String tag)
            throws ToolException {
        budget.start();
        List<Integer> skippedForBudget = new ArrayList<>();
        StepUpRun.Result result;
        try {
            result = executor.run(prepared, new Progress(page, skippedForBudget, prefix, tag, seconds));
        } catch (AngioException e) {
            throw new ToolException("the test stopped: " + e.getMessage());
        } catch (IOException e) {
            throw new ToolException("the test could not save its results");
        } finally {
            budget.finish();
        }
        return resultJson(page, seconds, result, skippedForBudget);
    }

    /** The app's base URL (loopback) this tool tests. */
    public String baseUrl() {
        return baseUrl;
    }

    /** The body sent to every page that is not a GET (or null). */
    public byte[] body() {
        return body;
    }

    /** The runner's checks for a step-up of {@code page} (no budget, no approval, nothing runs). */
    public void check(String page, List<Integer> levels, int seconds) throws ToolException {
        if (seconds < MIN_SECONDS || seconds > MAX_SECONDS) {
            throw new ToolException("secondsPerLevel must be between " + MIN_SECONDS + " and " + MAX_SECONDS);
        }
        prepare(Names.page(page), levels, seconds);
    }

    /**
     * For {@code run_experiment}: the same step-up (the runner's checks, one test of the budget), without
     * asking (the experiment asked), its progress lines starting with {@code prefix}.
     */
    public Map<String, Object> runFor(String page, List<Integer> levels, int seconds, String prefix) throws ToolException {
        return runFor(page, levels, seconds, prefix, TAG_STEPUP);
    }

    /** The same; {@code tag} says to the page what ran the test ({@value #TAG_STEPUP}, "experiment", "before", "after"). */
    public Map<String, Object> runFor(String page, List<Integer> levels, int seconds, String prefix, String tag) throws ToolException {
        Names.Page p = Names.page(page);
        return execute(p, prepare(p, levels, seconds), seconds, prefix, tag);
    }

    /** What ran a test, for the page: the chat's own step-up. */
    public static final String TAG_STEPUP = "stepup";

    private volatile com.proofix.agent.ui.UiEvents events;

    /** The DevBuddy page (or null): gets a {@code progress} event as each level starts and a {@code level} event as it ends. */
    public void events(com.proofix.agent.ui.UiEvents e) {
        this.events = e;
    }

    private void emit(String type, Map<String, Object> fields) {
        com.proofix.agent.ui.UiEvents e = events;
        if (e != null) e.emit(type, fields);
    }

    /** The map's paths of each page (read once), and the flow panels that already show a measured level. */
    private final Map<String, Map<String, Object>> traces = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Set<String> measuredFlows = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** A proof's copies have their own flow panels; the chat's step-ups and experiments share one. */
    static String flowPanel(Names.Page page, String tag) {
        return page + "|" + (tag.equals("before") || tag.equals("after") ? tag : "main");
    }

    private Map<String, Object> trace(Names.Page page) {
        return traces.computeIfAbsent(page.toString(), k -> {
            try {
                return com.proofix.runner.graph.store.GraphQueries.ask(graph, "trace", List.of(page.method(), page.path()));
            } catch (Exception x) {
                return Map.of();
            }
        });
    }

    /** Before a panel's first measured level: the page's path from the map (grey, no numbers). */
    private void flowFromMap(Names.Page page, String tag) {
        if (events == null || measuredFlows.contains(flowPanel(page, tag))) return;
        emit("flow", com.proofix.agent.ui.FlowBuilder.fromMap(page.toString(), tag, trace(page)));
    }

    /** After a level: its flow from the run's hotspots and the map (nothing when the level was not mapped). */
    private void flowOfLevel(Names.Page page, String tag, int users, String runId) {
        if (events == null || runId == null) return;
        try {
            Map<String, Object> hot = com.proofix.runner.graph.store.RunQueries.hotspots(graph, page.method(), page.path(), runId);
            emit("flow", com.proofix.agent.ui.FlowBuilder.measured(page.toString(), tag, users, hot, trace(page)));
            measuredFlows.add(flowPanel(page, tag));
        } catch (Exception x) {
            // no flow for this level; the chart and the chat still have its numbers
        }
    }

    private Map<String, Object> budgetJson() {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("testsLeft", budget.testsLeft());
        b.put("secondsLeft", budget.timeLeft().toSeconds());
        return b;
    }

    private Map<String, Object> resultJson(Names.Page page, int seconds, StepUpRun.Result r, List<Integer> skippedForBudget) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ran", true);
        out.put("page", page.toString());
        out.put("secondsPerLevel", seconds);
        List<Map<String, Object>> levels = new ArrayList<>();
        for (int i = 0; i < r.levels().size(); i++) {
            StepUp.Level l = r.levels().get(i);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("users", l.users());
            m.put("requests", l.load().requests());
            m.put("avgMs", ms(l.load().latency().avgNanos()));
            m.put("p95Ms", ms(l.load().latency().p95Nanos()));
            m.put("errors", l.load().errors());
            if (l.load().errors() > 0) m.put("errorsByClass", errorClasses(l.load().errorsByKind()));
            m.put("errorShare", Math.round(l.errorShare() * 10_000) / 10_000.0);
            m.put("rateLimited", l.load().rateLimited());
            if (l.trace() != null && l.trace().tracedRequests() > 0) m.put("dbCallsPerRequest", Math.round(l.trace().dbCallsAvg() * 10) / 10.0);
            m.put("runId", r.runIds().get(i));
            if (r.runIds().get(i) == null) m.put("notOnTheMap", r.notMapped().get(i));
            levels.add(m);
        }
        int t = target.p95Ms();
        Map<String, Object> tj = new LinkedHashMap<>();
        tj.put("p95Ms", t);
        out.put("target", tj);
        out.put("levels", Verdict.annotate(levels, t));
        out.put("meetsTargetUpToUsers", Verdict.upToUsers(levels, t));
        out.put("verdict", Verdict.line(levels, t));
        if (r.breakingPoint() == null) {
            out.put("breakingPoint", null);
            String slower = StepUp.gotSlower(r.levels());
            if (slower != null) out.put("gotSlower", slower);
        } else {
            Map<String, Object> bp = new LinkedHashMap<>();
            bp.put("users", r.breakingPoint().users());
            bp.put("reason", r.breakingPoint().reason());
            out.put("breakingPoint", bp);
        }
        if (r.earlyStop() != null) {
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("afterUsers", r.earlyStop().afterUsers());
            s.put("reason", r.earlyStop().reason());
            s.put("notRun", r.earlyStop().notRun());
            out.put("stoppedEarly", s);
        }
        if (!skippedForBudget.isEmpty()) {
            out.put("notRunTimeBudget", skippedForBudget);
            out.put("budgetNote", "the " + Budget.MAX_TIME.toMinutes() + "-minute testing budget ran out before these levels");
        }
        Integer limitedAt = StepUp.rateLimitedFrom(r.levels());
        if (limitedAt != null) {
            Map<String, Object> rl = new LinkedHashMap<>();
            rl.put("atUsers", limitedAt);
            rl.put("note", "the app's rate limiter kicked in from " + limitedAt + " users: its protection working, not the app "
                    + "breaking. Say so, and list \"tested with the rate limiter on\" under the report's limits.");
            out.put("rateLimiterSeen", rl);
        }
        out.put("runIds", r.runIds().stream().filter(java.util.Objects::nonNull).toList());
        for (int i = r.runIds().size() - 1; i >= 0; i--) { // the findings of the highest level with traced data
            String id = r.runIds().get(i);
            if (id == null) continue;
            java.util.Optional<List<Finding>> f = Findings.forRun(graph, page.toString(), id);
            if (f.isPresent()) {
                out.put("findings", Finding.json(f.get()));
                out.put("findingsFromRunId", id);
                break;
            }
        }
        out.put("budget", budgetJson());
        return out;
    }

    static double ms(long nanos) {
        return Math.round(nanos / 1e5) / 10.0;
    }

    /** Progress lines in the chat, and the time budget before each level. */
    private final class Progress implements StepUpRun.Listener {
        private final Names.Page page;
        private final List<Integer> skippedForBudget;
        private final String prefix;
        private final String tag;
        private final int seconds;
        /** In page mode: the running level and the warm-up are lines the page updates in place. */
        private final com.proofix.agent.ui.UiLines lines = progress instanceof com.proofix.agent.ui.UiLines u ? u : null;
        private String warming;

        Progress(Names.Page page, List<Integer> skippedForBudget, String prefix, String tag, int seconds) {
            this.page = page;
            this.skippedForBudget = skippedForBudget;
            this.prefix = prefix;
            this.tag = tag;
            this.seconds = seconds;
        }

        /** "Testing 50 users..." with the run's prefix: the console's text before the level's result. */
        private String testing(int users) {
            return prefix + "Testing " + users(users) + "...";
        }

        private String key(int users) {
            return tag + "-" + users;
        }

        private Map<String, Object> base(String state, int users) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("page", page.toString());
            m.put("tag", tag);
            m.put("state", state);
            m.put("users", users);
            m.put("seconds", seconds);
            return m;
        }

        @Override
        public void warmup(int users, Duration d) {
            String text = prefix + "Warming up " + page + " with " + users(users) + " for " + PlainSummary.duration(d) + " (not counted)...";
            if (lines != null) {
                warming = text;
                lines.live(tag + "-warmup", text);
            } else {
                progress.println(text);
            }
            Map<String, Object> m = base("warmup", users);
            m.put("seconds", d.toSeconds());
            emit("progress", m);
            flowFromMap(page, tag);
        }

        @Override
        public boolean beforeLevel(int users, Duration d) {
            if (warming != null) { // the warm-up is over
                lines.done(tag + "-warmup", warming, null);
                warming = null;
            }
            if (!budget.fits(d)) {
                if (skippedForBudget.isEmpty()) {
                    progress.println(prefix + "Stopping: the " + Budget.MAX_TIME.toMinutes() + "-minute testing budget would run out.");
                }
                skippedForBudget.add(users);
                return false;
            }
            if (lines != null) {
                lines.live(key(users), testing(users));
            } else {
                progress.print(testing(users) + " ");
                progress.flush();
            }
            emit("progress", base("running", users));
            return true;
        }

        /** The level's numbers so far (about once a second), to the page: the running point of the chart. */
        @Override
        public void second(com.proofix.runner.angio.LoadGenerator.Snapshot s) {
            if (events == null) return;
            if (lines != null) lines.live(key(s.users()), testing(s.users()) + " " + s.elapsedMillis() / 1000 + " of " + seconds + " s");
            Map<String, Object> m = base("live", s.users());
            m.put("elapsedSeconds", s.elapsedMillis() / 1000);
            m.put("requests", s.requests());
            m.put("errors", s.errors());
            m.put("rateLimited", s.rateLimited());
            m.put("avgMs", Math.round(s.avgMs() * 10) / 10.0);
            m.put("p50Ms", Math.round(s.p50Ms()));
            m.put("p95Ms", Math.round(s.p95Ms()));
            m.put("p99Ms", Math.round(s.p99Ms()));
            m.put("p95Approximate", true); // from 5%-wide buckets; the level's final p95 is exact
            emit("progress", m);
        }

        @Override
        public void levelDone(StepUp.Level l, String folder, String runId, String mapReason) {
            if (lines != null) lines.done(key(l.users()), testing(l.users()) + " " + line(l), l.users());
            else progress.println(line(l));
            Map<String, Object> m = base("done", l.users());
            m.remove("state");
            m.put("requests", l.load().requests());
            m.put("avgMs", ms(l.load().latency().avgNanos()));
            m.put("p50Ms", ms(l.load().latency().p50Nanos()));
            m.put("p95Ms", ms(l.load().latency().p95Nanos()));
            m.put("p99Ms", ms(l.load().latency().p99Nanos()));
            m.put("errors", l.load().errors());
            if (l.load().errors() > 0) m.put("errorsByClass", errorClasses(l.load().errorsByKind()));
            m.put("errorShare", Math.round(l.errorShare() * 10_000) / 10_000.0);
            m.put("rateLimited", l.load().rateLimited());
            m.put("runId", runId);
            m.put("session", ChatRuns.session(runId));
            m.put("meetsTarget", Verdict.meets(m, target.p95Ms()));
            emit("level", m);
            flowOfLevel(page, tag, l.users(), runId);
        }
    }

    /**
     * The runner's error kinds ("404", "500", "timeout", "io-error") by class: "4xx", "5xx", "timeout",
     * "io-error". Every answer that is not 2xx is an error (the runner's rule), except 429 and a 503 with
     * Retry-After, which are rate-limited and never in here.
     */
    public static Map<String, Long> errorClasses(Map<String, Long> byKind) {
        Map<String, Long> out = new java.util.TreeMap<>();
        if (byKind == null) return out;
        for (Map.Entry<String, Long> e : byKind.entrySet()) {
            String k = e.getKey();
            String c = k != null && k.matches("[1-5]\\d\\d") ? k.charAt(0) + "xx" : String.valueOf(k);
            out.merge(c, e.getValue() == null ? 0L : e.getValue(), Long::sum);
        }
        return out;
    }

    /** "4xx 250, 5xx 3" (empty when there is nothing to split). */
    public static String errorSplit(Map<?, ?> byClass) {
        if (byClass == null || byClass.isEmpty()) return "";
        StringBuilder s = new StringBuilder();
        for (Map.Entry<?, ?> e : byClass.entrySet()) {
            if (s.length() > 0) s.append(", ");
            s.append(e.getKey()).append(' ').append(e.getValue());
        }
        return s.toString();
    }

    /** "done: avg 305 ms, 0 errors", "done: avg 12 ms, 250 errors (4xx 250)" (+ ", 812 rate-limited"). */
    static String line(StepUp.Level l) {
        if (l.load().requests() == 0) return "done: no request finished";
        if (l.allRateLimited()) return "done: every request was rate-limited (" + l.load().rateLimited() + ")";
        LatencyStats lat = l.load().latency();
        StringBuilder s = new StringBuilder("done: avg ").append(PlainSummary.time(lat.avgNanos())).append(", ")
                .append(l.load().errors()).append(l.load().errors() == 1 ? " error" : " errors");
        if (l.load().errors() > 0) {
            String split = errorSplit(errorClasses(l.load().errorsByKind()));
            if (!split.isEmpty()) s.append(" (").append(split).append(')');
        }
        if (l.load().rateLimited() > 0) s.append(", ").append(l.load().rateLimited()).append(" rate-limited");
        return s.toString();
    }

    private static String users(int n) {
        return n + (n == 1 ? " user" : " users");
    }
}
