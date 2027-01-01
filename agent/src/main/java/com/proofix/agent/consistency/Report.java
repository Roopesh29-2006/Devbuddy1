package com.proofix.agent.consistency;

import com.proofix.agent.consistency.Checker.Bucket;
import com.proofix.agent.consistency.PairRunner.Answers;
import com.proofix.agent.consistency.PairRunner.Result;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** The result in plain words: broken pairs first, the most often broken at the top; clean ones last. Numbers and names only. */
final class Report {
    private Report() {}

    /** {@code watched}: rules with the most rows each has watched. {@code skipped}: pairs that were not run, with the reason. {@code everyTime}, {@code ignored}: columns that need no rule. {@code nextPage}: the page opened after every try, or null; {@code pageChanges}: tables that opening it alone changed. {@code normal}: {@linkplain #hidden problems} that the person called normal. */
    static String text(List<Result> all, Map<String, Integer> watched, List<String> skipped, Set<String> everyTime, List<String> ignored, Set<String> sideTables, boolean postgres, String nextPage, Set<String> pageChanges, Set<String> normal) {
        StringBuilder s = new StringBuilder();
        for (Result r : all.stream().sorted(Comparator.comparingInt(Report::order).thenComparingInt(r -> -r.count(Bucket.INCONSISTENT) - r.count(Bucket.HALF_DONE) - r.answers().errors())).toList()) {
            s.append(r.pair()).append(": ");
            if (r.notCovered() != null) {
                s.append("NOT COVERED: ").append(r.notCovered()).append(".\n");
            } else {
                String of = " of " + r.overlapped() + " runs";
                s.append(String.join(". ", headlines(r))).append(". ").append(r.overlapped()).append(" of ").append(r.done()).append(" runs overlapped.\n");
                if (r.done() < r.runs()) s.append("    stopped after ").append(r.done()).append(" of ").append(r.runs()).append(" runs, because the same problem came ").append(PairRunner.SAME).append(" times or more\n");
                r.brokenRules().forEach((rule, n) -> s.append("    broke \"").append(rule).append("\" in ").append(n).append(of).append('\n'));
                r.impossible().forEach((rule, n) -> s.append("    values of \"").append(rule).append("\" that neither order gives (a lost or an extra change) in ").append(n).append(of).append('\n'));
                r.together().forEach((rules, n) -> s.append("    each possible, but no single order gives them together: ").append(rules).append(" in ").append(n).append(of).append('\n'));
                r.repaired().forEach((rules, n) -> s.append("    repaired itself on the next page in ").append(n).append(of).append(": right after the two actions the data was one that no order gives (").append(rules).append(")\n"));
                for (Bucket b : Bucket.values()) if (r.count(b) > 0) s.append("    ").append(r.count(b)).append(": ").append(b.words).append('\n');
                Answers a = r.answers();
                if (a.strange() > 0) {
                    s.append("    an answer that neither order gives in ").append(a.strange()).append(of).append(" (")
                            .append(a.kinds().entrySet().stream().map(e -> e.getKey() + ": " + e.getValue()).collect(Collectors.joining("; "))).append(")");
                    if (a.saved() > 0) s.append("; in ").append(a.saved()).append(" of them the data was saved correctly all the same");
                    s.append('\n');
                }
                if (a.friendly() > 0) s.append("    not a problem: in ").append(a.friendly()).append(of).append(" the two answers fit no single order, but it is the same customer, the data is right, and each answer is normal by itself\n");
                if (a.differ()) s.append("    answers not compared: the same order gave different answers without any overlap\n");
                for (String rule : r.brokenAnyway()) s.append("    \"").append(rule).append("\" is also broken without any overlap: ").append(normal.contains(hidden(r.pair(), rule)) ? "HIDDEN from the problems, because you said this is normal" : "an ordinary bug").append('\n');
            }
            if (!r.notWatched().isEmpty()) s.append("    Not watched, a lost change here would not be seen: ").append(Columns.grouped(r.notWatched())).append('\n');
            if (r.why() != null) s.append("    run because ").append(r.why()).append('\n');
        }
        if (!skipped.isEmpty()) s.append("Not checked:\n");
        for (String x : skipped) s.append("    ").append(x).append('\n');
        s.append("Rules checked: ").append(watched.entrySet().stream().map(e -> e.getKey() + " (" + e.getValue() + " watched)").collect(Collectors.joining(", "))).append(".\n");
        if (nextPage != null) s.append("Next page, opened after every try before the verdict: ").append(nextPage).append(pageChanges.isEmpty() ? " (opening it alone changes no table)" : " (opening it alone changes: " + String.join(", ", pageChanges) + ")").append(".\n");
        s.append("Changes every time, so not compared: ").append(Columns.grouped(everyTime)).append(".\n");
        s.append("Ignored by the rules file: ").append(Columns.grouped(new java.util.TreeSet<>(ignored))).append(".\n");
        if (!sideTables.isEmpty()) s.append("Left out, session and log tables: ").append(String.join(", ", sideTables)).append(".\n");
        if (postgres) s.append("Checked on a private PostgreSQL server, with the app's own settings. Clean means that none of these runs went wrong, not that none ever can.\n");
        else s.append("SQLite lets one request write at a time. A refused overlap says nothing about what the app would do on a database server such as PostgreSQL.\n");
        return s.toString();
    }

    /** A rule that is broken anyway in one test. */
    static String hidden(String test, String rule) {
        return test + ": " + rule;
    }

    private static List<String> headlines(Result r) {
        List<String> out = new ArrayList<>();
        Answers a = r.answers();
        if (r.overlapped() == 0) out.add("NOT TESTED: no run overlapped");
        if (r.notReliable() != null) out.add("NOT RELIABLE: " + r.notReliable());
        else if (r.count(Bucket.INCONSISTENT) > 0) out.add("INCONSISTENT");
        if (r.count(Bucket.HALF_DONE) > 0) out.add("HALF DONE");
        if (a.errors() > 0) out.add((a.silent() == a.errors() ? "NO ANSWER in " : "SERVER ERROR in ") + a.errors() + " of " + r.overlapped() + " runs");
        if (a.look() > 0) out.add("LOOK AT THIS: a page that neither order gives in " + a.look() + " of " + r.overlapped() + " runs");
        if (a.other() > 0) out.add("ANSWER THAT NEITHER ORDER GIVES in " + a.other() + " of " + r.overlapped() + " runs");
        if (out.isEmpty()) out.add(r.clean() ? "clean"
                : r.nothingWrong() ? "NOTHING WRONG IN WHAT WAS WATCHED, " + r.notWatched().size() + (r.notWatched().size() == 1 ? " column" : " columns") + " not watched" : "NOT PROVEN SAFE");
        int repaired = r.repaired().values().stream().mapToInt(Integer::intValue).sum();
        if (repaired > 0) out.add("REPAIRED ITSELF ON THE NEXT PAGE in " + repaired + " of " + r.overlapped() + " runs");
        return out;
    }

    private static int order(Result r) {
        if (r.notCovered() != null) return 9;
        if (r.count(Bucket.INCONSISTENT) > 0 && r.notReliable() == null) return 0;
        if (r.count(Bucket.HALF_DONE) > 0) return 1;
        if (r.answers().errors() > 0) return 2;
        if (r.answers().other() > 0) return 3;
        if (r.answers().look() > 0) return 4;
        if (r.notReliable() != null) return 6;
        return r.clean() ? 8 : r.nothingWrong() ? 7 : 5;
    }
}
