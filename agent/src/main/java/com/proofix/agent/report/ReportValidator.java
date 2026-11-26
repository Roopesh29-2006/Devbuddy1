package com.proofix.agent.report;

import com.proofix.agent.tools.Names;
import com.proofix.agent.tools.ToolException;
import com.proofix.runner.graph.store.GraphQueries;
import com.proofix.runner.graph.store.GraphStore;
import com.proofix.runner.graph.store.RunQueries;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Checks a report before it is shown. In this build: the rules of each shape, and that every
 * evidence reference EXISTS (the run, the metric on that run or on that node in that run, the map
 * node). The numbers themselves are not compared yet (the evidence guard, 2B-2b, uses
 * {@link Report.Ref#value}).
 *
 * <p>When a cited run was rate-limited, "tested with the rate limiter on" is added to the limits
 * if the model left it out: this does not depend on the model.
 */
public final class ReportValidator {

    public static final String RATE_LIMIT_LIMIT = "tested with the rate limiter on";
    static final Pattern NEVER_IN_A_VERDICT = Pattern.compile("(?i)\\b(perfect|perfectly|flawless|guaranteed?|bulletproof)\\b");

    /** {@code problems}: shape or rule problems; {@code unknownRefs}: references that do not exist; {@code notes}: what was added. */
    public record Result(Report report, List<String> problems, List<String> unknownRefs, List<String> notes) {
        public boolean ok() {
            return problems.isEmpty() && unknownRefs.isEmpty();
        }
    }

    private final Path graph;

    public ReportValidator(Path graph) {
        this.graph = graph;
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
        if (!report.isProblem()) {
            for (int i = 0; i < report.whyItHoldsUp().size(); i++) {
                if (report.whyItHoldsUp().get(i).evidence().stream().noneMatch(Report.Ref::isRunMetric)) {
                    problems.add("whyItHoldsUp[" + i + "] needs a measured number (a runId + metric reference)");
                }
            }
        }

        Runs runs = new Runs();
        List<String> unknown = new ArrayList<>();
        Set<String> nodes = new LinkedHashSet<>();
        for (Report.Claim c : report.claims()) {
            for (Report.Ref r : c.evidence()) {
                if (!r.isRunMetric()) nodes.add(r.node());
            }
        }
        Set<String> existing;
        try {
            existing = GraphQueries.existingKeys(graph, nodes);
        } catch (GraphStore.GraphStoreException e) {
            throw new ToolException("the code map could not be read (" + e.getMessage() + ")");
        }
        boolean rateLimited = false;
        for (Report.Claim c : report.claims()) {
            for (Report.Ref r : c.evidence()) {
                if (!r.isRunMetric()) {
                    if (!existing.contains(r.node())) unknown.add("node " + r.node() + " is not on the code map");
                    continue;
                }
                Map<String, Object> run = runs.get(r.runId());
                if (run == null) {
                    unknown.add("run " + r.runId() + " is not a saved run");
                    continue;
                }
                if (((Map<?, ?>) run.get("run")).get("rateLimited") instanceof Number n && n.longValue() > 0) rateLimited = true;
                String why = checkMetric(run, r);
                if (why != null) unknown.add(why);
            }
        }
        if (rateLimited && report.limits().stream().noneMatch(l -> l.toLowerCase(Locale.ROOT).contains(RATE_LIMIT_LIMIT))) {
            List<String> limits = new ArrayList<>(report.limits());
            limits.add(RATE_LIMIT_LIMIT);
            report = report.withLimits(limits);
            notes.add("added \"" + RATE_LIMIT_LIMIT + "\" to the limits (a cited run was rate-limited)");
        }
        return new Result(report, List.copyOf(problems), List.copyOf(unknown), List.copyOf(notes));
    }

    private static String checkMetric(Map<String, Object> answer, Report.Ref r) {
        Map<?, ?> run = (Map<?, ?>) answer.get("run");
        String where = "run " + r.runId() + " metric " + r.metric();
        if (r.node() == null) {
            if (!Report.RUN_METRICS.contains(r.metric())) {
                return Report.NODE_METRICS.contains(r.metric())
                        ? where + " belongs to a step, database or pool: give its node too"
                        : where + " is not a known metric";
            }
            Object v = "users".equals(r.metric()) ? run.get("users") : run.get(r.metric());
            return v == null ? where + " was not recorded in that run" : null;
        }
        if (!Report.NODE_METRICS.contains(r.metric())) {
            return Report.RUN_METRICS.contains(r.metric())
                    ? where + " belongs to the whole run: leave the node out"
                    : where + " is not a known metric";
        }
        String pageKey = "Endpoint:" + answer.get("endpoint");
        if (r.node().equals(pageKey)) {
            Object v = ((Map<?, ?>) answer.get("endpointSelf")).get(r.metric());
            return v == null ? where + " is not recorded for the page itself (only selfShare and selfMsPerRequest)" : null;
        }
        for (Object o : (List<?>) answer.get("hotspots")) {
            Map<?, ?> h = (Map<?, ?>) o;
            if (r.node().equals(h.get("key"))) {
                return h.get(r.metric()) == null ? where + " is not recorded for " + r.node() : null;
            }
        }
        return "node " + r.node() + " was not measured in run " + r.runId();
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
