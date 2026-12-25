package com.proofix.agent.proof;

import com.proofix.agent.Thresholds;
import com.proofix.agent.tools.StepUpTool;
import com.proofix.agent.verdict.Verdict;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * The proof's verdict, computed in code (never by the model), at the highest level both runs reached,
 * from the slowest 5% (p95):
 * <ul>
 *   <li>BROKE SOMETHING: a test that passed before fails or is missing after (or, without reports, the
 *       command passed before and fails after), the answers changed (status class or fields), or "after"
 *       had errors at a level where "before" had none;</li>
 *   <li>PROVEN: none of that, p95 improved by at least {@link Thresholds#FIX_MIN_IMPROVEMENT}, the target is
 *       met, and the tests ran;</li>
 *   <li>IMPROVED: improved by that much but the target is not met, or met without tests;</li>
 *   <li>NO REAL CHANGE: changed by less than that either way;</li>
 *   <li>WORSE: p95 got worse by at least that much.</li>
 * </ul>
 * Its lines are the report's Proof section: they name the branch or commit, never "the proposed fix".
 */
public final class ProofVerdict {
    private ProofVerdict() {}

    public enum Kind {
        PROVEN("PROVEN"), IMPROVED("IMPROVED"), NO_REAL_CHANGE("NO REAL CHANGE"), WORSE("WORSE"),
        BROKE_SOMETHING("BROKE SOMETHING"), NOT_COMPARED("NOT COMPARED");

        public final String label;

        Kind(String label) {
            this.label = label;
        }
    }

    /** The heading of the code-written Proof section. */
    public static final String HEADING = "Proof (DevBuddy)";
    static final int MAX_TESTS_NAMED = 3;

    /** Everything the verdict needs; {@code testsBefore}/{@code testsAfter} null when there is no --test-cmd. */
    public record Input(String what, String page, int targetP95Ms, List<? extends Map<?, ?>> before, List<? extends Map<?, ?>> after,
                        TestCommand.Result testsBefore, TestCommand.Result testsAfter, Duration testLimit, AnswerCheck.Diff answers,
                        String afterProblem) {
        public Input(String what, String page, int targetP95Ms, List<? extends Map<?, ?>> before, List<? extends Map<?, ?>> after,
                     TestCommand.Result testsBefore, TestCommand.Result testsAfter, Duration testLimit, AnswerCheck.Diff answers) {
            this(what, page, targetP95Ms, before, after, testsBefore, testsAfter, testLimit, answers, null);
        }
    }

    /** The verdict: its kind, the compared level, the Proof section's lines, and what broke. */
    public record Result(Kind kind, Integer users, Double beforeP95, Double afterP95, String beforeRunId, String afterRunId,
                         List<String> broke, String headline, List<String> lines) {
        public Result {
            broke = List.copyOf(broke);
            lines = List.copyOf(lines);
        }

        public Map<String, Object> toJson() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("result", kind.label);
            if (users != null) m.put("comparedAtUsers", users);
            if (beforeP95 != null) m.put("beforeP95Ms", beforeP95);
            if (afterP95 != null) m.put("afterP95Ms", afterP95);
            if (!broke.isEmpty()) m.put("broke", broke);
            m.put("summary", headline);
            m.put("lines", lines);
            return m;
        }
    }

    public static Result decide(Input in) {
        List<String> broke = new ArrayList<>();
        List<String> noSpeed = new ArrayList<>(); // why after's times are not a measure of the page's work
        if (in.afterProblem() != null) {
            broke.add(in.afterProblem());
            noSpeed.add("after did not start");
        }
        String testLine = tests(in, broke);
        if (in.answers() != null && !in.answers().same()) {
            broke.add(in.page() + " answers " + in.answers().line());
            noSpeed.add("after's answers " + in.answers().line().replaceFirst("^changed: ", "changed (") + ")");
        }
        Map<Integer, Map<?, ?>> b = byUsers(in.before());
        Map<Integer, Map<?, ?>> a = byUsers(in.after());
        Integer users = null;
        for (Integer u : b.keySet()) {
            if (!a.containsKey(u)) continue;
            long be = num(b.get(u).get("errors"));
            long ae = num(a.get(u).get("errors"));
            if (be == 0 && ae > 0) {
                String split = a.get(u).get("errorsByClass") instanceof Map<?, ?> m ? StepUpTool.errorSplit(m) : "";
                broke.add("after had " + ae + (ae == 1 ? " error" : " errors") + (split.isEmpty() ? "" : " (" + split + ")") + " at "
                        + u + " users, where before had none");
                if (noSpeed.stream().noneMatch(x -> x.startsWith("after had errors"))) {
                    noSpeed.add("after had errors" + (split.isEmpty() ? "" : " (" + split + ")") + " where before had none");
                }
            }
            if (Verdict.meets(b.get(u), in.targetP95Ms()) != null && Verdict.meets(a.get(u), in.targetP95Ms()) != null) users = u;
        }
        List<String> lines = new ArrayList<>();
        Double bp = null;
        Double ap = null;
        String bid = null;
        String aid = null;
        String p95Line;
        Kind kind;
        if (!noSpeed.isEmpty()) {
            // a failing or erroring after can be fast for the wrong reason: never a speed, never "within your target"
            p95Line = "Speed not compared: " + String.join("; ", noSpeed) + ".";
            kind = Kind.BROKE_SOMETHING;
            if (users != null) {
                bid = b.get(users).get("runId") instanceof String s ? s : null;
                aid = a.get(users).get("runId") instanceof String s ? s : null;
            }
        } else if (users == null) {
            p95Line = "No level was measured in both runs, so the times cannot be compared.";
            kind = broke.isEmpty() ? Kind.NOT_COMPARED : Kind.BROKE_SOMETHING;
        } else {
            bp = dbl(b.get(users).get("p95Ms"));
            ap = dbl(a.get(users).get("p95Ms"));
            bid = b.get(users).get("runId") instanceof String s ? s : null;
            aid = a.get(users).get("runId") instanceof String s ? s : null;
            boolean meets = Boolean.TRUE.equals(Verdict.meets(a.get(users), in.targetP95Ms()));
            double change = bp > 0 ? (ap - bp) / bp : 0;
            boolean testsRan = in.testsBefore() != null && in.testsAfter() != null && in.testsBefore().finished()
                    && in.testsAfter().finished();
            boolean testsSayOk = testsRan && in.testsAfter().somePassed();
            String against = meets ? "within your " + in.targetP95Ms() + " ms target" : "above your " + in.targetP95Ms() + " ms target";
            p95Line = "Slowest 5% at " + users + " users: " + ms(bp) + " -> " + ms(ap) + " ms (" + percent(change) + "), " + against + ".";
            if (!broke.isEmpty()) kind = Kind.BROKE_SOMETHING;
            else if (change <= -Thresholds.FIX_MIN_IMPROVEMENT) {
                kind = meets && testsSayOk ? Kind.PROVEN : Kind.IMPROVED;
                if (meets && !testsRan) p95Line += " Tests not run, so not proven.";
                else if (meets && !testsSayOk) p95Line += " No test passed, so not proven.";
            } else if (change >= Thresholds.FIX_MIN_IMPROVEMENT) kind = Kind.WORSE;
            else kind = Kind.NO_REAL_CHANGE;
        }
        String headline = HEADING + " - " + in.what() + ": " + kind.label;
        if (!broke.isEmpty()) lines.add("What broke: " + String.join("; ", broke) + ".");
        lines.add(p95Line);
        lines.add(testLine);
        lines.add(in.page() + " answers: " + (in.answers() == null ? "not checked" : in.answers().line()));
        if (noSpeed.isEmpty() && users != null && b.get(users).get("dbCallsPerRequest") instanceof Number was
                && a.get(users).get("dbCallsPerRequest") instanceof Number now && was.doubleValue() + now.doubleValue() > 0) {
            lines.add("Database calls per request: " + Math.round(was.doubleValue()) + " -> " + Math.round(now.doubleValue()) + ".");
        }
        lines.add("Runs: before " + (bid == null ? "none" : bid) + ", after " + (aid == null ? "none" : aid));
        return new Result(kind, users, bp, ap, bid, aid, broke, headline, lines);
    }

    /** The tests line, and what the tests broke. */
    private static String tests(Input in, List<String> broke) {
        TestCommand.Result tb = in.testsBefore();
        TestCommand.Result ta = in.testsAfter();
        if (tb == null || ta == null) return "Tests not run: no --test-cmd";
        String line = "Your tests: " + tb.describe(in.testLimit()) + " before, " + ta.describe(in.testLimit()) + " after.";
        if (tb.finished() && !ta.finished()) broke.add("your tests " + ta.describe(in.testLimit()) + " after the change");
        if (!tb.finished() || !ta.finished()) return line;
        if (tb.fromReports()) {
            TreeSet<String> gone = new TreeSet<>();
            for (Map.Entry<String, JUnitReports.Status> e : tb.tests().entrySet()) {
                if (e.getValue() != JUnitReports.Status.PASSED) continue;
                JUnitReports.Status now = ta.tests() == null ? null : ta.tests().get(e.getKey());
                if (now != JUnitReports.Status.PASSED) gone.add(e.getKey() + (now == null ? " (missing)" : now == JUnitReports.Status.FAILED
                        ? " (fails)" : " (skipped)"));
            }
            if (!gone.isEmpty()) {
                List<String> named = new ArrayList<>(gone).subList(0, Math.min(MAX_TESTS_NAMED, gone.size()));
                broke.add(gone.size() + (gone.size() == 1 ? " test that passed before does not pass after: " : " tests that passed before do not pass after: ")
                        + String.join(", ", named) + (gone.size() > MAX_TESTS_NAMED ? " and " + (gone.size() - MAX_TESTS_NAMED) + " more" : ""));
            }
        } else if (tb.exitCode() == 0 && ta.exitCode() != 0) {
            broke.add("your tests passed before and fail after (exit code " + ta.exitCode() + ")");
        }
        return line;
    }

    private static Map<Integer, Map<?, ?>> byUsers(List<? extends Map<?, ?>> levels) {
        Map<Integer, Map<?, ?>> m = new java.util.TreeMap<>();
        if (levels != null) for (Map<?, ?> l : levels) if (l.get("users") instanceof Number n) m.put(n.intValue(), l);
        return m;
    }

    private static long num(Object o) {
        return o instanceof Number n ? n.longValue() : 0;
    }

    private static double dbl(Object o) {
        return o instanceof Number n ? n.doubleValue() : 0;
    }

    static String ms(double v) {
        return Long.toString(Math.round(v));
    }

    /** "-78%", "+3%". */
    static String percent(double change) {
        long p = Math.round(change * 100);
        return (p > 0 ? "+" : "") + p + "%";
    }
}
