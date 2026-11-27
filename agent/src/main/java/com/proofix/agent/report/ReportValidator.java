package com.proofix.agent.report;

import com.proofix.agent.Thresholds;
import com.proofix.agent.evidence.Ledger;
import com.proofix.agent.evidence.NumberCheck;
import com.proofix.agent.findings.Finding;
import com.proofix.agent.findings.Findings;
import com.proofix.agent.tools.ChatRuns;
import com.proofix.agent.tools.Names;
import com.proofix.agent.tools.ToolException;
import com.proofix.agent.verdict.StepUps;
import com.proofix.agent.verdict.Target;
import com.proofix.agent.verdict.Verdict;
import com.proofix.runner.graph.store.GraphQueries;
import com.proofix.runner.graph.store.GraphStore;
import com.proofix.runner.graph.store.RunQueries;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Checks a report before it is shown (the evidence guard). Shape problems (the rules of each shape)
 * are {@code problems}. Each claim is checked on its own; a claim fails ({@link Issue}) when:
 * <ul>
 *   <li>an evidence reference does not exist (the run, the metric on that run or on that node in
 *       that run, the map node);</li>
 *   <li>a reference's {@code value} does not match the stored measurement (ms within max(1%, 1 ms),
 *       a share within 1% or as a percent within 0.5 points, a count within max(1%, 0.5));</li>
 *   <li>a number written in its text is not backed by this chat's measurements, the cited runs or
 *       their findings ({@link NumberCheck}; numbers the person typed do not count here);</li>
 *   <li>(healthy shape) a reason without a measured number.</li>
 * </ul>
 * Our code also sets, without asking the model: rootCause "measured" stays only when it cites
 * the evidence of a finding with role "possible cause" (else it becomes "hypothesis" and the report
 * says so); the proposed fix is {@value Report.Claim#UNTESTED}; "tested with the rate limiter on" is
 * added to the limits when a cited run was rate-limited. A healthy report while the page missed the
 * target is a problem: the code's verdict decides "can handle", not the model.
 *
 * <p><b>Fresh tests only</b> (with {@link ChatRuns}, as in every real chat): a claim citing a run that
 * this chat did not make fails ("from an earlier chat: history only"), and so does a claim citing runs
 * of more than one test session, unless the sessions are the baseline and experiment of one
 * experiment ({@link #setSessionPairs}). Only this chat's cited runs add numbers to the ledger.
 * Without {@link ChatRuns} (unit tests of the other rules, chat --check) these rules are off.
 */
public final class ReportValidator {

    public static final String RATE_LIMIT_LIMIT = "tested with the rate limiter on";
    public static final String DOWNGRADED = "DevBuddy changed this from measured to hypothesis: no 'possible cause' finding supports it.";
    static final Pattern NEVER_IN_A_VERDICT = Pattern.compile("(?i)\\b(perfect|perfectly|flawless|guaranteed?|bulletproof)\\b");

    /** One failing claim: where it is and why. */
    public record Issue(String where, String reason) {
        public String message() {
            return where + ": " + reason;
        }
    }

    /**
     * {@code problems}: shape or rule problems; {@code issues}: failing claims; {@code notes}: what
     * our code changed; {@code downgraded}: rootCause was changed to hypothesis.
     */
    public record Result(Report report, List<String> problems, List<Issue> issues, List<String> notes, boolean downgraded) {
        public boolean ok() {
            return problems.isEmpty() && issues.isEmpty();
        }

        /** Every problem and failing claim, for the model. */
        public List<String> messages() {
            List<String> all = new ArrayList<>(problems);
            for (Issue i : issues) all.add(i.message());
            return all;
        }

        /** The places of the failing claims. */
        public Set<String> failingClaims() {
            Set<String> w = new LinkedHashSet<>();
            for (Issue i : issues) w.add(i.where());
            return w;
        }
    }

    private final Path graph;
    private final Ledger ledger;
    private final StepUps stepUps;
    private final Target target;
    private final ChatRuns chatRuns;
    /** Pairs of sessions one claim may compare (an experiment's baseline and experiment). */
    private volatile java.util.function.Predicate<Set<String>> sessionPairs = s -> false;

    /** Without a chat (no measurements, the default target): for chat --check and tests of the shape rules. */
    public ReportValidator(Path graph) {
        this(graph, new Ledger(), new StepUps(), new Target());
    }

    /** Without the fresh-test rules (unit tests of the other rules). */
    public ReportValidator(Path graph, Ledger ledger, StepUps stepUps, Target target) {
        this(graph, ledger, stepUps, target, null);
    }

    /** {@code chatRuns}: the runs this chat made; every other run is history (null: not checked). */
    public ReportValidator(Path graph, Ledger ledger, StepUps stepUps, Target target, ChatRuns chatRuns) {
        this.graph = graph;
        this.ledger = ledger;
        this.stepUps = stepUps;
        this.target = target;
        this.chatRuns = chatRuns;
    }

    /** Which sets of sessions one claim may compare (the baseline and experiment of one experiment). */
    public void setSessionPairs(java.util.function.Predicate<Set<String>> allowed) {
        this.sessionPairs = allowed == null ? s -> false : allowed;
    }

    /** The refusal when a report comes before any step-up of its page in this chat. */
    public static final String FRESH_FIRST = "Run a fresh step-up first (run_stepup); saved runs from earlier chats are history only.";

    /** True when the fresh-test rules apply and no step-up of {@code page} ran in this chat. */
    public boolean needsFreshStepUp(String page) {
        if (chatRuns == null) return false;
        String p = normal(page);
        return p == null || stepUps.levels(p) == null;
    }

    private boolean ours(String runId) {
        return chatRuns == null || chatRuns.fromThisChat(runId);
    }

    /** The code's verdict line for the report's page (never written by the model). */
    public String verdictLine(String page) {
        String p = normal(page);
        return p == null ? Verdict.none(String.valueOf(page), target.p95Ms()) : stepUps.verdict(p, target.p95Ms());
    }

    /** True when the latest step-up of the page in this chat missed the target somewhere. */
    public boolean targetMissed(String page) {
        String p = normal(page);
        List<Map<?, ?>> levels = p == null ? null : stepUps.levels(p);
        return levels != null && Verdict.missed(levels, target.p95Ms());
    }

    private static String normal(String page) {
        try {
            return page == null ? null : Names.page(page).toString();
        } catch (ToolException e) {
            return null;
        }
    }

    public Result check(Map<String, Object> args) throws ToolException {
        List<String> problems = new ArrayList<>();
        Report report = Report.parse(args, problems);
        List<String> notes = new ArrayList<>();
        if (report.page() != null) {
            try {
                Names.page(report.page());
            } catch (ToolException e) {
                problems.add("page: " + e.getMessage());
            }
        }
        if (!report.isProblem() && report.verdict() != null && report.verdict().text() != null
                && NEVER_IN_A_VERDICT.matcher(report.verdict().text()).find()) {
            problems.add("the verdict must not claim perfection: say what held up and up to what load (e.g. \"No problem found up to 100 users\")");
        }
        if (Report.HEALTHY.equals(report.shape()) && targetMissed(report.page())) {
            problems.add("the measurements miss the response-time target (" + verdictLine(report.page())
                    + "): use shape \"problem\"");
        }

        // the cited runs: their stored answers, numbers and findings
        Runs runs = new Runs();
        Ledger numbers = ledger.withoutTyped();
        numbers.add("targetP95Ms", target.p95Ms());
        Map<String, List<Finding>> findings = new LinkedHashMap<>();
        Set<String> nodes = new LinkedHashSet<>();
        for (Report.Claim c : report.claims()) {
            for (Report.Ref r : c.evidence()) {
                if (!r.isRunMetric()) {
                    nodes.add(r.node());
                    continue;
                }
                Map<String, Object> answer = ours(r.runId()) ? runs.get(r.runId()) : null; // history adds no evidence
                if (answer != null && !findings.containsKey(r.runId())) {
                    List<Finding> f = Findings.from(answer);
                    findings.put(r.runId(), f);
                    // a cited run's numbers back this report, and (shown in it) later replies of this chat
                    for (Ledger l : List.of(numbers, ledger)) {
                        l.addToolResult(Map.of("run", answer.get("run"), "endpointSelf", answer.get("endpointSelf"),
                                "hotspots", answer.get("hotspots")));
                        for (Finding x : f) l.addToolResult(x.numbers());
                    }
                }
            }
        }
        Set<String> existing;
        try {
            existing = GraphQueries.existingKeys(graph, nodes);
        } catch (GraphStore.GraphStoreException e) {
            throw new ToolException("the code map could not be read (" + e.getMessage() + ")");
        }

        List<Issue> issues = new ArrayList<>();
        boolean rateLimited = false;
        for (Report.Placed p : report.placed()) {
            Report.Claim c = p.claim();
            for (Report.Ref r : c.evidence()) {
                if (!r.isRunMetric()) {
                    if (!existing.contains(r.node())) issues.add(new Issue(p.where(), "node " + r.node() + " is not on the code map"));
                    else if (r.value() != null && !NumberCheck.backed(bare(r.value()), numbers)) {
                        issues.add(new Issue(p.where(), "value " + plain(r.value()) + " of node " + r.node() + " is not a measured number"));
                    }
                    continue;
                }
                Map<String, Object> run = runs.get(r.runId());
                if (run == null) {
                    issues.add(new Issue(p.where(), "run " + r.runId() + " is not a saved run"));
                    continue;
                }
                if (!ours(r.runId())) {
                    issues.add(new Issue(p.where(), "run " + r.runId() + " is from an earlier chat (history only): cite a run "
                            + "of this chat's own step-up"));
                    continue;
                }
                if (((Map<?, ?>) run.get("run")).get("rateLimited") instanceof Number n && n.longValue() > 0) rateLimited = true;
                String why = checkMetric(run, r);
                if (why != null) {
                    issues.add(new Issue(p.where(), why));
                    continue;
                }
                if (r.value() != null) {
                    double stored = ((Number) stored(run, r)).doubleValue();
                    if (!valueMatches(r.metric(), r.value(), stored)) {
                        issues.add(new Issue(p.where(), "value " + plain(r.value()) + " of " + r.metric() + (r.node() == null ? "" : " of " + r.node())
                                + " in run " + r.runId() + " does not match the measured " + plain(stored)));
                    }
                }
            }
            if (chatRuns != null) {
                Set<String> sessions = new java.util.TreeSet<>();
                for (Report.Ref r : c.evidence()) if (r.isRunMetric()) sessions.add(ChatRuns.session(r.runId()));
                if (sessions.size() > 1 && !sessionPairs.test(sessions)) {
                    issues.add(new Issue(p.where(), "compares runs from different test sessions (" + String.join(", ", sessions)
                            + "): compare levels only within one step-up"));
                }
            }
            if (p.section().equals("whyItHoldsUp") && c.evidence().stream().noneMatch(Report.Ref::isRunMetric)) {
                issues.add(new Issue(p.where(), "needs a measured number (a runId + metric reference)"));
            }
            List<String> unbacked = NumberCheck.unbacked(c.text(), numbers);
            if (!unbacked.isEmpty()) {
                issues.add(new Issue(p.where(), "numbers not backed by the measurements: " + String.join(", ", unbacked)));
            }
        }

        if (rateLimited && report.limits().stream().noneMatch(l -> l.toLowerCase(Locale.ROOT).contains(RATE_LIMIT_LIMIT))) {
            List<String> limits = new ArrayList<>(report.limits());
            limits.add(RATE_LIMIT_LIMIT);
            report = report.withLimits(limits);
            notes.add("added \"" + RATE_LIMIT_LIMIT + "\" to the limits (a cited run was rate-limited)");
        }
        boolean downgraded = false;
        Report.Claim rc = report.rootCause();
        if (report.isProblem() && rc != null && "measured".equals(rc.status()) && !citesPossibleCause(rc, findings)) {
            report = report.withRootCause(rc.withStatus("hypothesis"));
            notes.add("rootCause: " + DOWNGRADED + " A wait for a connection is a symptom; cite the evidence of a 'possible cause' finding to call a cause measured.");
            downgraded = true;
        }
        if (report.isProblem() && report.proposedFix() != null) {
            report = report.withProposedFix(report.proposedFix().withStatus(Report.Claim.UNTESTED));
        }
        return new Result(report, List.copyOf(problems), List.copyOf(issues), List.copyOf(notes), downgraded);
    }

    /** True when the claim cites a run + metric + node that a possible-cause finding of that run rests on. */
    static boolean citesPossibleCause(Report.Claim c, Map<String, List<Finding>> findings) {
        for (Report.Ref r : c.evidence()) {
            if (!r.isRunMetric()) continue;
            for (Finding f : findings.getOrDefault(r.runId(), List.of())) {
                if (!f.isPossibleCause()) continue;
                for (Finding.Evidence e : f.evidence()) {
                    if (e.runId().equals(r.runId()) && e.metric().equals(r.metric()) && java.util.Objects.equals(e.node(), r.node())) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** A reference value against the stored one: ms max(1%, 1 ms); share 1% or as percent 0.5 points; count max(1%, 0.5). */
    static boolean valueMatches(String metric, double v, double stored) {
        double rel = Thresholds.RELATIVE_TOLERANCE * Math.abs(stored);
        String m = metric.toLowerCase(Locale.ROOT);
        if (m.contains("share")) {
            return Math.abs(v - stored) <= rel + 1e-9 || Math.abs(v - stored * 100) <= Math.max(rel * 100, Thresholds.PERCENT_POINTS_TOLERANCE) + 1e-9;
        }
        if (metric.endsWith("Ms") || metric.contains("MsPer")) return Math.abs(v - stored) <= Math.max(rel, Thresholds.MS_TOLERANCE) + 1e-9;
        return Math.abs(v - stored) <= Math.max(rel, Thresholds.COUNT_VALUE_TOLERANCE) + 1e-9;
    }

    private static NumberCheck.Written bare(double v) {
        return new NumberCheck.Written(plain(v), v, NumberCheck.Unit.NONE, 0);
    }

    static String plain(double v) {
        return v == Math.rint(v) && Math.abs(v) < 1e15 ? Long.toString((long) v) : Double.toString(v);
    }

    private static String checkMetric(Map<String, Object> answer, Report.Ref r) {
        String where = "run " + r.runId() + " metric " + r.metric();
        if (r.node() == null) {
            if (!Report.RUN_METRICS.contains(r.metric())) {
                return Report.NODE_METRICS.contains(r.metric())
                        ? where + " belongs to a step, database or pool: give its node too"
                        : where + " is not a known metric";
            }
            return stored(answer, r) == null ? where + " was not recorded in that run" : null;
        }
        if (!Report.NODE_METRICS.contains(r.metric())) {
            return Report.RUN_METRICS.contains(r.metric())
                    ? where + " belongs to the whole run: leave the node out"
                    : where + " is not a known metric";
        }
        String pageKey = "Endpoint:" + answer.get("endpoint");
        if (r.node().equals(pageKey)) {
            return stored(answer, r) == null ? where + " is not recorded for the page itself (only selfShare and selfMsPerRequest)" : null;
        }
        for (Object o : (List<?>) answer.get("hotspots")) {
            Map<?, ?> h = (Map<?, ?>) o;
            if (r.node().equals(h.get("key"))) {
                return h.get(r.metric()) == null ? where + " is not recorded for " + r.node() : null;
            }
        }
        return "node " + r.node() + " was not measured in run " + r.runId();
    }

    /** The stored number a (known, existing) reference points at, or null. */
    private static Object stored(Map<String, Object> answer, Report.Ref r) {
        Map<?, ?> run = (Map<?, ?>) answer.get("run");
        if (r.node() == null) {
            Object v = run.get(r.metric());
            return v instanceof Number ? v : null;
        }
        if (r.node().equals("Endpoint:" + answer.get("endpoint"))) {
            Object v = ((Map<?, ?>) answer.get("endpointSelf")).get(r.metric());
            return v instanceof Number ? v : null;
        }
        for (Object o : (List<?>) answer.get("hotspots")) {
            Map<?, ?> h = (Map<?, ?>) o;
            if (r.node().equals(h.get("key"))) return h.get(r.metric()) instanceof Number n ? n : null;
        }
        return null;
    }

    /** Each cited run's hotspots answer, read once. */
    private final class Runs {
        private Map<String, String> endpointById;
        private final Map<String, Map<String, Object>> answers = new HashMap<>();

        Map<String, Object> get(String id) throws ToolException {
            try {
                if (endpointById == null) {
                    endpointById = new HashMap<>();
                    for (Object o : (List<?>) RunQueries.runs(graph).get("runs")) {
                        Map<?, ?> r = (Map<?, ?>) o;
                        endpointById.put((String) r.get("id"), (String) r.get("endpoint"));
                    }
                }
                String endpoint = endpointById.get(id);
                if (endpoint == null) return null;
                if (!answers.containsKey(id)) {
                    Names.Page p = Names.page(endpoint);
                    answers.put(id, RunQueries.hotspots(graph, p.method(), p.path(), id));
                }
                return answers.get(id);
            } catch (GraphStore.GraphStoreException e) {
                throw new ToolException("the saved runs could not be read (" + e.getMessage() + ")");
            } catch (GraphQueries.QuestionException e) {
                return null;
            }
        }
    }
}
