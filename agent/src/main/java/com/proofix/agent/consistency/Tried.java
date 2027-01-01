package com.proofix.agent.consistency;

import com.proofix.agent.consistency.Actions.Action;
import com.proofix.agent.consistency.Actions.Check;
import com.proofix.agent.consistency.Actions.Pair;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** What came out of trying every action once, alone, and which pairs can clash by that. Only names and status codes. */
final class Tried {
    private Tried() {}

    /** So many become tests; the others are named, not forgotten. */
    static final int BEST = 5;

    /**
     * One action. {@code failed}: why it didn't work, or null. {@code writes}: tables; {@code reads}: tables, or null when that
     * can't be seen. {@code broke}: rules that are broken after it, and were not before. {@code columns}: what it changes and no rule watches.
     */
    record Alone(Action action, int status, String failed, Set<String> writes, Set<String> reads, List<String> broke, Columns.Changed columns) {
        Alone(Action action, int status, String failed, Set<String> writes, Set<String> reads, List<String> broke) {
            this(action, status, failed, writes, reads, broke, Columns.Changed.NOTHING);
        }

        boolean worked() {
            return failed == null;
        }
    }

    /** A test that is worth it. {@code both}: tables that both change; {@code oneReads}: that one changes and the other only reads. */
    record Idea(Check check, Set<String> both, Set<String> oneReads, Rules.Harm harm) {}

    /** The ideas, the worst harm first; {@code all} in the order of the file. */
    static List<Idea> ideas(Actions actions, Rules rules, List<Alone> all) {
        Map<String, Alone> by = new LinkedHashMap<>();
        for (Alone a : all) if (a.worked()) by.put(a.action().name(), a);
        List<Idea> out = new ArrayList<>();
        for (Pair p : actions.every()) {
            Alone a = by.get(p.a().name());
            Alone b = by.get(p.b().name());
            if (a == null || b == null) continue;
            Set<String> tables = meet(a, b);
            tables.addAll(meet(b, a));
            tables.removeIf(ConsistencyCheck::side);
            if (tables.isEmpty()) continue;
            Set<String> both = new TreeSet<>(a.writes());
            both.retainAll(b.writes());
            both.retainAll(tables);
            Rules.Harm harm = rules.harm(tables);
            tables.removeAll(both);
            List<Check> how = actions.checks(p);
            if (how.isEmpty()) how = List.of(new Check(p, true, null), new Check(p, false, null)); // the database knows better than the file
            for (Check k : how) out.add(new Idea(k, both, tables, harm));
        }
        out.sort(Comparator.comparing(Idea::harm).thenComparing(i -> i.both().isEmpty())); // stable: else as in the file
        return out;
    }

    /** What {@code a} writes and {@code b} reads or writes. */
    private static Set<String> meet(Alone a, Alone b) {
        Set<String> out = new TreeSet<>(a.writes());
        Set<String> other = new TreeSet<>(b.writes());
        if (b.reads() != null) other.addAll(b.reads());
        out.retainAll(other);
        return out;
    }

    /** {@code normal}: rules with an action that the person called normal, as "rule" with "action"; {@code left}: corrections that are left, by action. {@code skipped}: tests that the person called normal. */
    static String text(List<Alone> all, Map<String, Integer> left, List<String> normal, List<Idea> ideas, List<String> skipped) {
        StringBuilder s = new StringBuilder("Every action alone:\n");
        for (Alone a : all) {
            s.append("    ").append(a.action().name()).append(": ");
            if (a.worked()) {
                s.append("answered with status ").append(a.status()).append(", changes ").append(names(a.writes())).append("; reads ").append(a.reads() == null ? "not known" : names(a.reads())).append('\n');
            } else {
                int n = left.getOrDefault(a.action().name(), 0);
                s.append(n > 0 ? "failed: " : "COULDN'T RUN: ").append(a.failed()).append(n > 0 ? "; " + n + (n == 1 ? " correction is" : " corrections are") + " left" : "; no corrections are left").append('\n');
            }
        }
        for (Alone a : all) for (String r : a.broke()) {
            String what = "\"" + r + "\" with \"" + a.action().name() + "\"";
            s.append("The rule \"").append(r).append("\" is broken after \"").append(a.action().name()).append("\" alone, without any overlap: ")
                    .append(normal.contains(what) ? "HIDDEN from the problems, because you said this is normal" : "an ordinary bug, or a wrong rule").append(".\n");
        }
        List<Alone> worked = all.stream().filter(Alone::worked).toList();
        List<String> not = all.stream().filter(a -> !a.worked()).map(a -> a.action().name()).toList();
        String checked = worked.size() + " of " + all.size() + " actions checked" + (not.isEmpty() ? "" : "; not checked: " + String.join(", ", not));
        if (!skipped.isEmpty()) s.append("HIDDEN, not offered as a test, because you said this is normal: ").append(String.join("; ", skipped)).append(".\n");
        if (ideas.isEmpty() && !skipped.isEmpty()) return s.append("No other clash found among the ").append(checked).append(".\n").toString();
        if (ideas.isEmpty()) return s.append(worked.isEmpty() ? "No action worked, so nothing is known about clashes" : "No clash found among the " + checked).append(".\n").toString();
        s.append("Worth a test, the worst harm first (").append(checked).append("):\n");
        for (int i = 0; i < Math.min(BEST, ideas.size()); i++) s.append("    ").append(i + 1).append(". ").append(line(ideas.get(i))).append('\n');
        if (ideas.size() > BEST) s.append("Other ideas, NOT TESTED:\n");
        for (int i = BEST; i < ideas.size(); i++) s.append("    ").append(line(ideas.get(i))).append('\n');
        return s.toString();
    }

    /** What the actions changed and no rule watches. */
    static String blind(List<Alone> all, List<String> ignored) {
        Set<String> not = new TreeSet<>();
        Set<String> important = new TreeSet<>();
        Set<String> every = new TreeSet<>();
        for (Alone a : all) {
            not.addAll(a.columns().notWatched());
            important.addAll(a.columns().important());
            every.addAll(a.columns().everyTime());
        }
        Set<String> technical = new TreeSet<>(not);
        technical.removeAll(important);
        return "Changed by these actions, but watched by no rule:\n    looks important: " + Columns.grouped(important) + "\n    looks technical: " + Columns.grouped(technical)
                + "\n    another value every time, so it can't be compared: " + Columns.grouped(every) + "\nFields: " + Columns.line(not, important, ignored) + "\n";
    }

    private static String line(Idea i) {
        return i.check().name() + ": " + (i.both().isEmpty() ? "" : "both change " + String.join(", ", i.both()))
                + (i.both().isEmpty() || i.oneReads().isEmpty() ? "" : "; ") + (i.oneReads().isEmpty() ? "" : "one changes what the other reads: " + String.join(", ", i.oneReads())) + " (" + i.harm().words + ")";
    }

    private static String names(Set<String> tables) {
        return tables.isEmpty() ? "no table" : String.join(", ", tables);
    }
}
