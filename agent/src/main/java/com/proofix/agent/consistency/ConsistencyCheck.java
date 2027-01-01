package com.proofix.agent.consistency;

import com.proofix.agent.approval.Approver;
import com.proofix.agent.consistency.Actions.Action;
import com.proofix.agent.consistency.Actions.Check;
import com.proofix.agent.consistency.Actions.Pair;
import com.proofix.agent.consistency.Checker.Answer;
import com.proofix.agent.consistency.DatabaseReset.ResetFailed;
import com.proofix.agent.consistency.PairRunner.Result;
import com.proofix.agent.consistency.Rules.Unusable;
import com.proofix.runner.angio.AngioException;

import java.io.PrintStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * The check of a running app: only its address and its database are used, so it works for an app in any language, however it
 * was started.
 */
final class ConsistencyCheck {
    private ConsistencyCheck() {}

    static final int CLEAN = 0;
    static final int STOPPED = 1;
    static final int NOT_CLEAN = 4;

    /** Every request may write them, so they say nothing about what two actions share. */
    private static final Set<String> SIDE_TABLES = Set.of("session", "sessions", "log", "logs", "logentry", "logentries", "auditlog");

    /** The question before the check itself. */
    record Proposal(int pairs, int runs, Duration estimate, String nextPage) implements Approver.Ask {
        @Override
        public java.util.Map<String, Object> about() {
            return java.util.Map.of("kind", "tests", "seconds", estimate.toSeconds());
        }

        @Override
        public String question() {
            return (nextPage == null ? "" : "After every try DevBuddy opens the page " + nextPage + " as the same customer, and looks at the data again. ") + "Check " + pairs + (pairs == 1 ? " pair" : " pairs") + " of actions, " + runs + " overlapped runs each, in the copy? Fewer when the same problem keeps coming. At most about " + Approver.roughly(estimate)
                    + ", measured by doing every pair once; longer when the app makes requests wait for its database. [y/n] ";
        }
    }

    /** Takes a finished check for a later one after a fix. */
    interface Keep {
        void keep(Before done) throws java.io.IOException;
    }

    /** What the tests and every action alone gave. */
    interface Ended {
        void ended(List<Before.Test> tests, Map<String, Before.Did> alone) throws java.io.IOException, Unusable;
    }

    static int run(PairRunner.Place place, Actions actions, Rules rules, int runs, Map<String, String> first, Map<String, String> second, Approver approver, Remembered remembered, PrintStream out)
            throws AngioException, ResetFailed, Unusable, InterruptedException, java.io.IOException {
        return run(place, actions, rules, runs, first, second, approver, remembered, null, out);
    }

    /** {@code first}, {@code second}: the cookies of the people who were logged in before; empty for none. {@code remembered}: what the person called normal. {@code ended}: gets the results for later, or null. */
    static int run(PairRunner.Place place, Actions actions, Rules rules, int runs, Map<String, String> first, Map<String, String> second, Approver approver, Remembered remembered, Ended ended, PrintStream out)
            throws AngioException, ResetFailed, Unusable, InterruptedException, java.io.IOException {
        try (PairRunner runner = new PairRunner(place, actions, rules, first, second, System.nanoTime())) {
            List<Check> checks = new ArrayList<>();
            List<String> skipped = new ArrayList<>();
            for (Pair p : actions.pairs()) {
                List<Check> known = actions.checks(p);
                checks.addAll(known);
                if (known.isEmpty()) hidden(p, runner, checks, skipped);
            }
            for (Check k : List.copyOf(checks)) {
                if (!remembered.isNormal(Remembered.test(actions, k))) continue;
                checks.remove(k);
                skipped.add(k.name() + ": HIDDEN, because you said this is normal");
            }
            double ms = 0;
            for (Check k : checks) ms += Math.max(0, runner.estimateMs(k, runs));
            if (!checks.isEmpty() && !approver.approve(new Proposal(checks.size(), runs, Duration.ofMillis(Math.max(1000, (long) ms)), actions.nextPage()))) {
                out.println("Nothing was checked.");
                return STOPPED;
            }
            for (Check k : actions.normal()) { // what the yes was for, too
                remembered.normal(Remembered.test(actions, k));
                skipped.add(k.name() + ": HIDDEN, because you said this is normal");
            }
            Map<String, Before.Did> alone = new java.util.TreeMap<>();
            if (ended != null) for (Check k : checks) for (Action a : List.of(k.pair().a(), k.pair().b())) { // what a later check compares with
                if (alone.containsKey(a.name())) continue;
                Tried.Alone x = runner.once(a);
                place.check();
                if (x.worked()) alone.put(a.name(), new Before.Did(runner.rows(a), x.broke()));
            }
            List<Before.Test> tests = new ArrayList<>();
            List<Result> all = new ArrayList<>();
            Set<String> normal = new TreeSet<>();
            for (Check k : checks) {
                long began = System.nanoTime();
                Result r = runner.run(k, runs);
                all.add(r);
                tests.add(Before.Test.of(k, r, (System.nanoTime() - began) / 1_000_000, runner.inOrder(k)));
                for (String rule : r.brokenAnyway()) {
                    if (!rules.names().contains(rule)) continue;
                    for (Action a : List.of(k.pair().a(), k.pair().b())) if (remembered.isNormal(Remembered.rule(actions, rules, rule, a))) normal.add(Report.hidden(k.name(), rule));
                }
                place.check();
                out.println("  " + all.size() + " of " + checks.size() + " done: " + k.name());
            }
            out.println();
            out.print(Report.text(all, runner.watched(), skipped, runner.everyTime(), rules.ignored(), runner.sideTables(), place.refusal() == Answer.CONFLICT, actions.nextPage(), runner.pageChanges(), normal));
            Set<String> not = new TreeSet<>();
            all.forEach(r -> not.addAll(r.notWatched()));
            if (!all.isEmpty()) out.print("Fields: " + Columns.line(not, runner.important(), rules.ignored()) + "\n");
            for (Map.Entry<String, Set<String>> x : runner.savedTwice().entrySet()) {
                Action a = actions.all().stream().filter(y -> y.name().equals(x.getKey())).findFirst().orElseThrow();
                out.print(remembered.isNormal(Remembered.twice(actions, a)) ? "Pressed two times: \"" + a.name() + "\" is saved two times. You said that this is right\n"
                        : "Pressed two times: \"" + a.name() + "\" is saved two times (" + String.join(", ", x.getValue()) + "), also without any overlap. A question for the person, not a bug\n");
            }
            for (String note : place.notes()) out.println(note + ".");
            if (ended != null) ended.ended(tests, alone);
            return !all.isEmpty() && all.stream().allMatch(Result::clean) ? CLEAN : NOT_CLEAN;
        } finally {
            place.close();
        }
    }

    /** The file says that the two share nothing; the database may know better. */
    private static void hidden(Pair p, PairRunner runner, List<Check> checks, List<String> skipped) throws ResetFailed, Unusable, InterruptedException {
        Set<String> a = runner.changes(p.a());
        Set<String> b = runner.changes(p.b());
        String nothing = p.name() + ": share nothing (" + touches(p.a()) + "; " + touches(p.b()) + ")";
        if (a == null || b == null) {
            skipped.add(nothing + "; what they change could not be compared, because \"" + (a == null ? p.a() : p.b()).name() + "\" fails even alone");
            return;
        }
        Set<String> both = new TreeSet<>(a);
        both.retainAll(b);
        Set<String> side = new TreeSet<>(both);
        side.removeIf(t -> !side(t));
        both.removeAll(side);
        if (both.isEmpty()) {
            skipped.add(nothing + (side.isEmpty() ? "" : "; both change only " + String.join(", ", side) + ", which was left out"));
            return;
        }
        String why = "both change the table " + String.join(", ", both) + ", although the actions file says they share nothing";
        checks.add(new Check(p, true, why));
        checks.add(new Check(p, false, why));
    }

    static boolean side(String table) {
        return Arrays.stream(table.replaceAll("([a-z])([A-Z])", "$1_$2").toLowerCase(Locale.ROOT).split("[^a-z0-9]+")).anyMatch(SIDE_TABLES::contains);
    }

    private static String touches(Action a) {
        return a.touches().isEmpty() ? "nothing" : String.join(", ", a.touches());
    }
}
