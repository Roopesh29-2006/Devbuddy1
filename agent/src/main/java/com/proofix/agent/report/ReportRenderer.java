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

    /**
     * DevBuddy's own results as structured data for the page: the same lines as {@link #fallback}, under the
     * heading {@value #NO_CHECKED_REPORT}.
     */
    public static Structured fallbackStructure(String page, List<String> verdictLines, List<String> experimentLines,
                                               List<String> proofLines) {
        List<Section> s = new java.util.ArrayList<>();
        List<Row> v = new java.util.ArrayList<>();
        for (String l : verdictLines) v.add(new Row("  ", l, null, "line"));
        s.add(new Section("verdict", VERDICT_HEADING, v));
        experiment(s, experimentLines);
        if (!proofLines.isEmpty()) proof(s, proofLines);
        s.add(new Section("notShown", null, List.of(new Row("", NOT_SHOWN, null, "note"))));
        return new Structured(NO_CHECKED_REPORT, page, null, List.of(), s);
    }

    /** The same, with the code-written Proof sections ({@code proofLines}, see {@link #proof}). */
    public static String fallback(List<String> verdictLines, List<String> experimentLines, List<String> proofLines) {
        StringBuilder s = new StringBuilder(NO_CHECKED_REPORT).append('\n');
        s.append(VERDICT_HEADING).append('\n');
        for (String v : verdictLines) s.append("  ").append(v).append('\n');
        if (!experimentLines.isEmpty()) {
            s.append(EXPERIMENT).append('\n');
            for (String l : experimentLines) s.append("  ").append(l).append('\n');
        }
        s.append('\n');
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

    /**
     * The report as structured data, exactly what {@link #render(Structured)} prints: the heading, the code's
     * verdict line, what could not be verified, and the sections in order. Each section has a title (or none,
     * for the Proof section, whose heading lines are rows) and rows: a line's lead ("  ", "  - ", or "" for a
     * Proof heading), its text, its evidence references as one readable line (or null) and its role
     * ({@code claim}, {@code removed}, {@code note}, {@code line}). The page shows this; the console prints it.
     */
    public record Structured(String heading, String page, String verdictLine, List<String> unverified, List<Section> sections) {
        public Structured {
            unverified = List.copyOf(unverified);
            sections = List.copyOf(sections);
        }

        /** With one more line at the end: how the times were measured. */
        public Structured with(String line) {
            List<Section> all = new java.util.ArrayList<>(sections);
            all.add(new Section("measured", null, List.of(new Row("", line, null, "note"))));
            return new Structured(heading, page, verdictLine, unverified, all);
        }

        public java.util.Map<String, Object> toJson() {
            java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("heading", heading);
            m.put("page", page);
            m.put("verdictLine", verdictLine);
            m.put("unverified", unverified);
            List<Object> ss = new java.util.ArrayList<>();
            for (Section s : sections) ss.add(s.toJson());
            m.put("sections", ss);
            return m;
        }
    }

    /** One section: {@code kind} names it for the page ("problem", "rootCause", "evidence", "experiment", "fix", "proof", ...). */
    public record Section(String kind, String title, List<Row> rows) {
        public Section {
            rows = List.copyOf(rows);
        }

        java.util.Map<String, Object> toJson() {
            java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("kind", kind);
            m.put("title", title);
            List<Object> is = new java.util.ArrayList<>();
            for (Row i : rows) {
                java.util.Map<String, Object> x = new java.util.LinkedHashMap<>();
                x.put("text", i.text());
                if (i.evidence() != null) x.put("evidence", i.evidence());
                x.put("role", i.role());
                if (i.lead().isEmpty()) x.put("heading", true);
                is.add(x);
            }
            m.put("rows", is);
            return m;
        }
    }

    public record Row(String lead, String text, String evidence, String role) {}

    public static String render(Report r, Context ctx) {
        return render(structure(r, ctx));
    }

    public static Structured structure(Report r, Context ctx) {
        String heading = ctx.targetMissed() ? TARGET_NOT_MET : r.isProblem() ? "Problem found" : "No problem found";
        List<Section> s = new java.util.ArrayList<>();
        if (r.isProblem()) {
            one(s, "problem", "Problem", r.problem(), null);
            Report.Claim rc = r.rootCause();
            boolean shownStatus = rc != null && rc.status() != null && !rc.isRemoved();
            one(s, "rootCause", "Root cause" + (shownStatus ? " (" + rc.status() + ")" : ""), rc,
                    ctx.downgraded() && rc != null && !rc.isRemoved() ? "(" + ReportValidator.DOWNGRADED + ")" : null);
            many(s, "evidence", "Evidence", r.evidence(), true);
            experiment(s, ctx.experiment());
            one(s, "fix", "Proposed fix (proposed, untested)", r.proposedFix(), ctx.fixNote() == null ? null : "(" + ctx.fixNote() + ")");
            if (ctx.proof().isEmpty()) s.add(new Section("proof", "Proof", List.of(new Row("  ", NOT_YET_TESTED, null, "line"))));
            else proof(s, ctx.proof());
            texts(s, "limits", "Limits of this test", r.limits());
        } else {
            one(s, "verdict", "Verdict", r.verdict(), null);
            many(s, "why", "Why it holds up", r.whyItHoldsUp(), true);
            many(s, "evidence", "Evidence", r.evidence(), true);
            experiment(s, ctx.experiment());
            if (!ctx.proof().isEmpty()) proof(s, ctx.proof());
            texts(s, "limits", "Limits of this test", r.limits());
            many(s, "watchOuts", "Watch-outs", r.watchOuts(), true);
        }
        texts(s, "unknown", "Still unknown", r.stillUnknown());
        List<String> unverified = new java.util.ArrayList<>();
        for (String u : ctx.unverified()) unverified.add(readable(u));
        return new Structured(heading, or(r.page(), "page not given"), ctx.verdictLine(), unverified, s);
    }

    /** The console text of a structured report. */
    public static String render(Structured st) {
        StringBuilder s = new StringBuilder();
        String rule = "=".repeat(60);
        s.append(rule).append('\n');
        s.append(st.heading()).append(" - ").append(st.page()).append('\n');
        s.append(rule).append('\n');
        if (st.verdictLine() != null) {
            s.append(VERDICT_HEADING).append("\n  ").append(st.verdictLine()).append("\n\n");
        }
        if (!st.unverified().isEmpty()) {
            s.append("UNVERIFIED: some evidence references could not be found on the map or in the saved runs:\n");
            for (String u : st.unverified()) s.append("  ! ").append(u).append('\n');
            s.append('\n');
        }
        for (Section sec : st.sections()) {
            if (sec.title() != null) s.append(sec.title()).append('\n');
            for (Row i : sec.rows()) {
                s.append(i.lead()).append(i.text()).append('\n');
                if (i.evidence() != null) s.append(" ".repeat(i.lead().length())).append("[evidence: ").append(i.evidence()).append("]\n");
            }
            s.append('\n');
        }
        return s.toString().stripTrailing() + "\n";
    }

    private static void one(List<Section> s, String kind, String title, Report.Claim c, String note) {
        List<Row> rows = new java.util.ArrayList<>();
        if (c == null) {
            rows.add(new Row("  ", "(not given)", null, "note"));
        } else {
            rows.add(claim(c, "  "));
            if (c.isRemoved()) rows.add(new Row("  ", NOT_ESTABLISHED, null, "note"));
            if (note != null) rows.add(new Row("  ", note, null, "note"));
        }
        s.add(new Section(kind, title, rows));
    }

    private static void many(List<Section> s, String kind, String title, List<Report.Claim> cs, boolean required) {
        if (cs.isEmpty() && !required) return;
        List<Row> rows = new java.util.ArrayList<>();
        for (Report.Claim c : cs) rows.add(claim(c, "  - "));
        if (cs.stream().allMatch(Report.Claim::isRemoved)) rows.add(new Row("  ", NOT_ESTABLISHED, null, "note"));
        s.add(new Section(kind, title, rows));
    }

    private static void experiment(List<Section> s, List<String> lines) {
        if (lines.isEmpty()) return;
        List<Row> rows = new java.util.ArrayList<>();
        for (String l : lines) rows.add(new Row("  ", l, null, "line"));
        s.add(new Section("experiment", EXPERIMENT, rows));
    }

    private static void proof(List<Section> s, List<String> lines) {
        List<Row> rows = new java.util.ArrayList<>();
        for (String l : lines) {
            rows.add(l.startsWith(com.proofix.agent.proof.ProofVerdict.HEADING) ? new Row("", l, null, "line") : new Row("  ", l, null, "line"));
        }
        s.add(new Section("proof", null, rows));
    }

    private static void texts(List<Section> s, String kind, String title, List<String> ts) {
        if (ts.isEmpty()) return;
        List<Row> rows = new java.util.ArrayList<>();
        for (String t : ts) rows.add(new Row("  - ", ForPeople.round(t), null, "line"));
        s.add(new Section(kind, title, rows));
    }

    private static Row claim(Report.Claim c, String lead) {
        String text = or(ForPeople.plain(ForPeople.round(c.text())), "(no text)"); // checked as written, shown rounded
        String evidence = null;
        if (!c.evidence().isEmpty()) {
            StringBuilder e = new StringBuilder();
            for (Report.Ref r : c.evidence()) {
                if (e.length() > 0) e.append("; ");
                e.append(ref(r));
            }
            evidence = e.toString();
        }
        return new Row(lead, text, evidence, c.isRemoved() ? "removed" : "claim");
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
