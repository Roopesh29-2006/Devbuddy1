package com.proofix.agent.report;

import com.proofix.agent.text.ForPeople;
import com.proofix.agent.tools.Names;

import java.util.List;
import java.util.Locale;

/**
 * Renders a checked report as plain text. Our code renders it, not the model. Readers see
 * readable names ("OrderService.place", "Postgres"), never raw node keys; the keys stay in
 * the report's JSON evidence references.
 *
 * <p>Our code also writes, never the model: the heading (when the page missed the response-time
 * target it reads "Target not met", whatever shape the model chose), the verdict against the target
 * at the top of both shapes, "Removed: a claim not backed by measurements." for each removed claim,
 * "Not established by the measurements." for a required section left empty, the fix's status
 * "proposed, untested", and the proof ("Not yet tested - no before/after run of a fix."). An unverified report
 * says so at the top. Numbers in the model's text are shown rounded for people ({@link ForPeople#round});
 * the evidence references keep the exact stored values.
 */
public final class ReportRenderer {
    private ReportRenderer() {}

    public static final String NOT_ESTABLISHED = "Not established by the measurements.";
    public static final String NOT_YET_TESTED = "Not yet tested - no before/after run of a fix.";
    public static final String TARGET_NOT_MET = "Target not met";

    /**
     * What our code adds: {@code verdictLine} (or null), {@code targetMissed} (the heading),
     * {@code unverified} (problems left on the last try), {@code downgraded} (rootCause changed).
     */
    public record Context(String verdictLine, boolean targetMissed, List<String> unverified, boolean downgraded,
                          List<String> experiment, String fixNote, List<String> proof) {
        public Context {
            unverified = unverified == null ? List.of() : List.copyOf(unverified);
            experiment = experiment == null ? List.of() : List.copyOf(experiment);
            proof = proof == null ? List.of() : List.copyOf(proof);
        }

        public Context(String verdictLine, boolean targetMissed, List<String> unverified, boolean downgraded,
                       List<String> experiment, String fixNote) {
            this(verdictLine, targetMissed, unverified, downgraded, experiment, fixNote, List.of());
        }

        public Context(String verdictLine, boolean targetMissed, List<String> unverified, boolean downgraded) {
            this(verdictLine, targetMissed, unverified, downgraded, List.of(), null);
        }
    }

    public static final String NO_CHECKED_REPORT = "No checked AI report this time. DevBuddy's own results:";
    public static final String NOT_SHOWN = "Root cause and fix: not shown (not checked).";
    public static final String VERDICT_HEADING = "Measured against the target (DevBuddy)";

    /**
     * DevBuddy's own results when a turn ran fresh tests but no checked report was shown: the code's
     * verdict lines and Experiment sections (never the model's text), and that the cause and fix are not shown.
     */
    public static String fallback(List<String> verdictLines, List<String> experimentLines) {
        return fallback(verdictLines, experimentLines, List.of());
    }

    /** The same, with the code-written Proof sections ({@code proofLines}, see {@link #proof}). */
    public static String fallback(List<String> verdictLines, List<String> experimentLines, List<String> proofLines) {
        StringBuilder s = new StringBuilder(NO_CHECKED_REPORT).append('\n');
        s.append(VERDICT_HEADING).append('\n');
        for (String v : verdictLines) s.append("  ").append(v).append('\n');
        experiment(s, experimentLines);
        if (experimentLines.isEmpty()) s.append('\n');
        if (!proofLines.isEmpty()) proof(s, proofLines);
        return s.append(NOT_SHOWN).append('\n').toString();
    }

    /**
     * The code-written Proof section(s): a line starting with {@value ProofVerdict#HEADING} is a heading
     * ("Proof (DevBuddy) - branch fix/x: PROVEN"), the others are indented under it. The model cannot write it.
     */
    static void proof(StringBuilder s, List<String> lines) {
        for (String l : lines) {
            if (l.startsWith(com.proofix.agent.proof.ProofVerdict.HEADING)) s.append(l).append('\n');
            else s.append("  ").append(l).append('\n');
        }
        s.append('\n');
    }

    /** The heading of the code-written Experiment section (the model cannot write it). */
    public static final String EXPERIMENT = "Experiment (DevBuddy)";

    public static String render(Report r, List<String> unverified) {
        return render(r, new Context(null, false, unverified, false));
    }

    public static String render(Report r, Context ctx) {
        StringBuilder s = new StringBuilder();
        String rule = "=".repeat(60);
        s.append(rule).append('\n');
        String heading = ctx.targetMissed() ? TARGET_NOT_MET : r.isProblem() ? "Problem found" : "No problem found";
        s.append(heading).append(" - ").append(or(r.page(), "page not given")).append('\n');
        s.append(rule).append('\n');
        if (ctx.verdictLine() != null) {
            s.append(VERDICT_HEADING).append("\n  ").append(ctx.verdictLine()).append("\n\n");
        }
        if (!ctx.unverified().isEmpty()) {
            s.append("UNVERIFIED: some evidence references could not be found on the map or in the saved runs:\n");
            for (String u : ctx.unverified()) s.append("  ! ").append(readable(u)).append('\n');
            s.append('\n');
        }
        if (r.isProblem()) {
            one(s, "Problem", r.problem());
            Report.Claim rc = r.rootCause();
            boolean shownStatus = rc != null && rc.status() != null && !rc.isRemoved();
            one(s, "Root cause" + (shownStatus ? " (" + rc.status() + ")" : ""), rc,
                    ctx.downgraded() && rc != null && !rc.isRemoved() ? "(" + ReportValidator.DOWNGRADED + ")" : null);
            many(s, "Evidence", r.evidence(), true);
            experiment(s, ctx.experiment());
            one(s, "Proposed fix (proposed, untested)", r.proposedFix(), ctx.fixNote() == null ? null : "(" + ctx.fixNote() + ")");
            if (ctx.proof().isEmpty()) s.append("Proof\n  ").append(NOT_YET_TESTED).append("\n\n");
            else proof(s, ctx.proof());
            texts(s, "Limits of this test", r.limits());
        } else {
            one(s, "Verdict", r.verdict());
            many(s, "Why it holds up", r.whyItHoldsUp(), true);
            many(s, "Evidence", r.evidence(), true);
            experiment(s, ctx.experiment());
            if (!ctx.proof().isEmpty()) proof(s, ctx.proof());
            texts(s, "Limits of this test", r.limits());
            many(s, "Watch-outs", r.watchOuts(), true);
        }
        texts(s, "Still unknown", r.stillUnknown());
        return s.toString().stripTrailing() + "\n";
    }

    private static void one(StringBuilder s, String title, Report.Claim c) {
        one(s, title, c, null);
    }

    private static void one(StringBuilder s, String title, Report.Claim c, String note) {
        s.append(title).append('\n');
        if (c == null) {
            s.append("  (not given)\n\n");
            return;
        }
        claim(s, c, "  ");
        if (c.isRemoved()) s.append("  ").append(NOT_ESTABLISHED).append('\n');
        if (note != null) s.append("  ").append(note).append('\n');
        s.append('\n');
    }

    private static void many(StringBuilder s, String title, List<Report.Claim> cs, boolean required) {
        if (cs.isEmpty() && !required) return;
        s.append(title).append('\n');
        for (Report.Claim c : cs) claim(s, c, "  - ");
        if (cs.stream().allMatch(Report.Claim::isRemoved)) s.append("  ").append(NOT_ESTABLISHED).append('\n');
        s.append('\n');
    }

    private static void experiment(StringBuilder s, List<String> lines) {
        if (lines.isEmpty()) return;
        s.append(EXPERIMENT).append('\n');
        for (String l : lines) s.append("  ").append(l).append('\n');
        s.append('\n');
    }

    private static void texts(StringBuilder s, String title, List<String> ts) {
        if (ts.isEmpty()) return;
        s.append(title).append('\n');
        for (String t : ts) s.append("  - ").append(ForPeople.round(t)).append('\n');
        s.append('\n');
    }

    private static void claim(StringBuilder s, Report.Claim c, String lead) {
        s.append(lead).append(or(ForPeople.plain(ForPeople.round(c.text())), "(no text)")).append('\n'); // checked as written, shown rounded
        if (c.evidence().isEmpty()) return;
        String pad = " ".repeat(lead.length());
        StringBuilder e = new StringBuilder();
        for (Report.Ref r : c.evidence()) {
            if (e.length() > 0) e.append("; ");
            e.append(ref(r));
        }
        s.append(pad).append("[evidence: ").append(e).append("]\n");
    }

    /** "p95Ms in run 2026...-users-050", "selfShare of OrderService.place in run ...", "OrderService.place (map)". */
    static String ref(Report.Ref r) {
        if (r.runId() == null) return Names.forKey(r.node()) + " (map)";
        StringBuilder s = new StringBuilder(r.metric());
        if (r.node() != null) s.append(" of ").append(Names.forKey(r.node()));
        if (r.value() != null) s.append(" = ").append(number(r.value()));
        return s.append(" in run ").append(r.runId()).toString();
    }

    private static String number(double v) {
        return v == Math.rint(v) && Math.abs(v) < 1e15 ? Long.toString((long) v) : String.format(Locale.ROOT, "%.3f", v)
                .replaceAll("0+$", "").replaceAll("\\.$", "");
    }

    /** The validator's messages name nodes by key; show readable names instead. */
    static String readable(String message) {
        StringBuilder out = new StringBuilder();
        for (String word : message.split(" ")) {
            if (out.length() > 0) out.append(' ');
            out.append(word.matches("(Method|Datastore|ConnectionPool|Endpoint|Setting|ExternalService):.*") ? Names.forKey(word) : word);
        }
        return out.toString();
    }

    private static String or(String s, String other) {
        return s == null ? other : s;
    }
}
