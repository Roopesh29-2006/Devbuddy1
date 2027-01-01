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
    /** An action that should change something, and didn't. */
    static final String SILENT = "this changed nothing, check the form";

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

    /**
     * A test that is worth it. {@code both}: tables that both change; {@code oneReads}: that one changes and the other only reads.
     * {@code parts}: what the two do, where near-copies of one action are the same; {@code relates}: a rule binds what they share together;
     * {@code sameNew}: two people add the same new thing, and a rule says that it must be unique. {@code people}: how much it is about two
     * different customers: 3 when both take what can run out, 2 for other stock, 1 for the same new thing, 0 for one customer or things of their own.
     */
    record Idea(Check check, Set<String> both, Set<String> oneReads, Rules.Harm harm, Set<String> parts, boolean relates, boolean sameNew, int people) {
        /** The same new thing comes right after money. */
        int rank() {
            return sameNew ? Math.min(harm.ordinal(), Rules.Harm.STOCK.ordinal()) : harm.ordinal();
        }
    }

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
            boolean relates = rules.relates(tables);
            boolean sameNew = a == b && !rules.unique(both).isEmpty() && rules.unique(both).stream().anyMatch(r -> sameFor(a.action(), r.key()));
            int people = both.isEmpty() ? 0 : rules.runsOut(both) ? 3 : rules.harm(both, Rules.Harm.STOCK) ? 2 : sameNew ? 1 : 0;
            tables.removeAll(both);
            List<Check> how = actions.checks(p);
            if (how.isEmpty()) how = List.of(new Check(p, true, null), new Check(p, false, null)); // the database knows better than the file
            for (Check k : how) out.add(new Idea(k, both, tables, harm, new TreeSet<>(Set.copyOf(List.of(part(a, by.values()), part(b, by.values())))), relates, sameNew && !k.same(), k.same() ? 0 : people));
        }
        out.sort(Comparator.comparing(Idea::rank).thenComparing(i -> i.both().isEmpty())); // stable: else as in the file
        return out;
    }

    /**
     * What an action does, whatever it is called: the first action with the same request, whose numbers and values may be others. Where one changes
     * more than the other, such as a right and a wrong answer, they are still the same; where each changes something else, they aren't.
     */
    private static String part(Alone a, java.util.Collection<Alone> all) {
        return all.stream().filter(x -> request(x).equals(request(a)) && (x.writes().containsAll(a.writes()) || a.writes().containsAll(x.writes()))).findFirst().orElse(a).action().name();
    }

    private static String request(Alone a) {
        return a.action().method() + " " + a.action().path().replaceAll("=[^&]*", "=").replaceAll("\\{person}|\\d+", "#");
    }

    /** True when {@code a} sends one of these columns, and the same value for both people. */
    private static boolean sameFor(Action a, List<String> columns) {
        Map<String, String> sent = new LinkedHashMap<>();
        if (a.form() != null) sent.putAll(a.form());
        if (a.json() != null) try {
            new com.fasterxml.jackson.databind.ObjectMapper().readTree(a.json()).fields().forEachRemaining(f -> sent.put(f.getKey(), f.getValue().toString()));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return false;
        }
        List<String> values = new ArrayList<>();
        for (String c : columns) sent.forEach((name, value) -> {
            if (plain(name).equals(plain(c)) || plain(name).endsWith(plain(c))) values.add(value);
        });
        return !values.isEmpty() && values.stream().noneMatch(v -> v.contains("{person}"));
    }

    private static String plain(String name) {
        return name.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9]", "");
    }

    /** One idea for each story: with one or with two customers, and with near-copies of an action, it is the same story. */
    private static List<Idea> stories(List<Idea> ideas) {
        Map<Set<String>, List<Idea>> by = new LinkedHashMap<>();
        for (Idea i : ideas) by.computeIfAbsent(i.parts(), k -> new ArrayList<>()).add(i);
        List<Idea> out = new ArrayList<>();
        for (List<Idea> same : by.values()) {
            // things that can run out are taken by two people; the rest is mostly one person's own, pressed two times
            boolean two = same.get(0).harm() == Rules.Harm.STOCK;
            out.add(same.stream().filter(Idea::sameNew).findFirst().or(() -> same.stream().filter(i -> two && !i.check().same()).findFirst()).orElse(same.get(0)));
        }
        return out;
    }

    /** The stories to test: different parts of the app first, and among these the worst harm; at least one about two different customers, when there is a useful one. */
    static List<Idea> best(List<Idea> ideas) {
        List<Idea> out = pick(stories(ideas), List.of());
        if (out.stream().anyMatch(i -> i.people() > 0)) return out;
        Set<String> used = new java.util.HashSet<>();
        out.forEach(i -> used.addAll(i.parts()));
        ideas.stream().filter(i -> i.people() > 0).min(Comparator.comparingInt((Idea i) -> -i.people()).thenComparing(i -> used.containsAll(i.parts())).thenComparingInt(Idea::rank)).ifPresent(two -> {
            if (out.size() == BEST) out.remove(BEST - 1); // comes with the next ones
            out.add(two);
        });
        return out;
    }

    /** Good stories that are left after {@code best}: both change the same, or a rule binds it, and it does harm. */
    static List<Idea> next(List<Idea> ideas, List<Idea> best) {
        if (best.size() < BEST) return List.of();
        return pick(stories(ideas).stream().filter(i -> !shown(i, best) && i.rank() < Rules.Harm.OTHER.ordinal() && (i.relates() || !i.both().isEmpty())).toList(), best);
    }

    /** True when this story is in the list, also in another way. */
    private static boolean shown(Idea i, List<Idea> list) {
        return list.stream().anyMatch(b -> b.parts().equals(i.parts()));
    }

    private static List<Idea> pick(List<Idea> from, List<Idea> before) {
        List<Idea> left = new ArrayList<>(from);
        Map<String, Integer> used = new java.util.HashMap<>();
        before.forEach(i -> i.parts().forEach(p -> used.merge(p, 1, Integer::sum)));
        List<Idea> out = new ArrayList<>();
        while (out.size() < BEST && !left.isEmpty()) {
            Idea next = left.stream().min(Comparator.comparingInt((Idea i) -> again(i, used)).thenComparingInt(Idea::rank)).orElseThrow();
            left.remove(next);
            out.add(next);
            next.parts().forEach(p -> used.merge(p, 1, Integer::sum));
        }
        return out;
    }

    /** How much of this was in a story already: 0 for a new part of the app, and for two parts that a rule binds together and that were in one story each at most. */
    private static int again(Idea i, Map<String, Integer> used) {
        boolean fresh = i.parts().stream().anyMatch(p -> !used.containsKey(p));
        if (i.parts().size() == 1) return fresh ? 0 : 2;
        if (i.relates() && i.parts().stream().allMatch(p -> used.getOrDefault(p, 0) <= 1)) return 0;
        return fresh ? 1 : 2;
    }

    /** Rules about what must be unique, for which no action lets two people add the same. */
    static String missing(List<Alone> all, Rules rules) {
        StringBuilder s = new StringBuilder();
        for (Rules.Rule r : rules.unique(all.stream().flatMap(a -> a.writes().stream()).collect(java.util.stream.Collectors.toSet()))) {
            if (all.stream().noneMatch(a -> a.worked() && rules.unique(a.writes()).stream().anyMatch(x -> x.table().equalsIgnoreCase(r.table()) && sameFor(a.action(), x.key())))) {
                s.append("No test yet for \"").append(r.name()).append("\": write an action that adds it with the same value for both people, without {person} in it\n");
            }
        }
        return s.toString();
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
        s.append("Worth a test, different parts of the app first, then the worst harm (").append(checked).append("):\n");
        List<Idea> best = best(ideas);
        for (int i = 0; i < best.size(); i++) s.append("    ").append(i + 1).append(". ").append(line(best.get(i))).append('\n');
        if (best.size() < BEST) s.append("Only ").append(best.size()).append(best.size() == 1 ? " story" : " different stories").append(". For more, correct what failed, and write actions for other parts of the app\n");
        List<Idea> next = next(ideas, best);
        if (!next.isEmpty()) s.append("Next, offered to the person after the results, NOT TESTED yet:\n");
        for (int i = 0; i < next.size(); i++) s.append("    ").append(BEST + i + 1).append(". ").append(line(next.get(i))).append('\n');
        List<Idea> listed = new ArrayList<>(best);
        listed.addAll(next);
        List<Idea> copies = ideas.stream().filter(i -> !listed.contains(i) && shown(i, listed)).toList();
        List<Idea> others = stories(ideas).stream().filter(i -> !shown(i, listed)).toList();
        if (!others.isEmpty()) s.append("Other ideas, one line for each story, NOT TESTED:\n");
        for (Idea i : others) s.append("    ").append(line(i)).append('\n');
        if (!copies.isEmpty()) s.append("The same stories in another way, NOT TESTED:\n");
        for (Idea i : copies) s.append("    ").append(line(i)).append('\n');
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
                + (i.both().isEmpty() || i.oneReads().isEmpty() ? "" : "; ") + (i.oneReads().isEmpty() ? "" : "one changes what the other reads: " + String.join(", ", i.oneReads())) + " (" + (i.sameNew() ? "two people add the same new thing, which must be unique" : i.harm().words) + ")";
    }

    private static String names(Set<String> tables) {
        return tables.isEmpty() ? "no table" : String.join(", ", tables);
    }
}
