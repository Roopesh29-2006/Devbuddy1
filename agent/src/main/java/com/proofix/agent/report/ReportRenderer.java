package com.proofix.agent.report;

import com.proofix.agent.tools.Names;

import java.util.List;
import java.util.Locale;

/**
 * Renders a checked report as plain text. Our code renders it, not the model. Readers see
 * readable names ("CheckoutService.checkout", "Postgres"), never raw node keys; the keys stay in
 * the report's JSON evidence references. An unverified report says so at the top.
 */
public final class ReportRenderer {
    private ReportRenderer() {}

    public static String render(Report r, List<String> unverified) {
        StringBuilder s = new StringBuilder();
        String rule = "=".repeat(60);
        s.append(rule).append('\n');
        s.append(r.isProblem() ? "Problem found" : "No problem found").append(" - ").append(or(r.page(), "page not given")).append('\n');
        s.append(rule).append('\n');
        if (!unverified.isEmpty()) {
            s.append("UNVERIFIED: some evidence references could not be found on the map or in the saved runs:\n");
            for (String u : unverified) s.append("  ! ").append(readable(u)).append('\n');
            s.append('\n');
        }
        if (r.isProblem()) {
            one(s, "Problem", r.problem());
            Report.Claim rc = r.rootCause();
            one(s, "Root cause" + (rc != null && rc.status() != null ? " (" + rc.status() + ")" : ""), rc);
            many(s, "Evidence", r.evidence());
            one(s, "Proposed fix", r.proposedFix());
            many(s, "Proof", r.proof());
            texts(s, "Limits of this test", r.limits());
        } else {
            one(s, "Verdict", r.verdict());
            many(s, "Why it holds up", r.whyItHoldsUp());
            many(s, "Evidence", r.evidence());
            texts(s, "Limits of this test", r.limits());
            many(s, "Watch-outs", r.watchOuts());
        }
        texts(s, "Still unknown", r.stillUnknown());
        return s.toString().stripTrailing() + "\n";
    }

    private static void one(StringBuilder s, String title, Report.Claim c) {
        s.append(title).append('\n');
        if (c == null) {
            s.append("  (not given)\n\n");
            return;
        }
        claim(s, c, "  ");
        s.append('\n');
    }

    private static void many(StringBuilder s, String title, List<Report.Claim> cs) {
        if (cs.isEmpty()) return;
        s.append(title).append('\n');
        for (Report.Claim c : cs) claim(s, c, "  - ");
        s.append('\n');
    }

    private static void texts(StringBuilder s, String title, List<String> ts) {
        if (ts.isEmpty()) return;
        s.append(title).append('\n');
        for (String t : ts) s.append("  - ").append(t).append('\n');
        s.append('\n');
    }

    private static void claim(StringBuilder s, Report.Claim c, String lead) {
        s.append(lead).append(or(c.text(), "(no text)")).append('\n');
        if (c.evidence().isEmpty()) return;
        String pad = " ".repeat(lead.length());
        StringBuilder e = new StringBuilder();
        for (Report.Ref r : c.evidence()) {
            if (e.length() > 0) e.append("; ");
            e.append(ref(r));
        }
        s.append(pad).append("[evidence: ").append(e).append("]\n");
    }

    /** "p95Ms in run 2026...-users-050", "selfShare of CheckoutService.checkout in run ...", "CheckoutService.checkout (map)". */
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
