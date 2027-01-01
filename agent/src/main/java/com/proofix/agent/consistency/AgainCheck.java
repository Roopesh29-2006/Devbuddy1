package com.proofix.agent.consistency;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.proofix.agent.approval.Approver;
import com.proofix.agent.consistency.Actions.Action;
import com.proofix.agent.consistency.Actions.Check;
import com.proofix.agent.consistency.Again.Verdict;
import com.proofix.agent.consistency.Again.Word;
import com.proofix.agent.consistency.Before.Did;
import com.proofix.agent.consistency.Before.Test;
import com.proofix.agent.consistency.DatabaseReset.ResetFailed;
import com.proofix.agent.consistency.PairRunner.Result;
import com.proofix.agent.consistency.Rules.Unusable;
import com.proofix.runner.angio.AngioException;

import java.io.IOException;
import java.io.PrintStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * All tests of a saved check once more, on a copy of the new code: the same actions, the same rules. First every action alone,
 * because a change that breaks the button also makes the problem go away.
 */
final class AgainCheck {
    private AgainCheck() {}

    /** One line of JSON for the program that shows the results. */
    static final String MARK = "DEVBUDDY COMPARED ";
    /** What follows is the ordinary report of the new tries, without what was before. */
    static final String DETAILS = "All details of the new tries, which don't know what was before:";

    /** The question before the tests. */
    record Proposal(int tests, Duration estimate) implements Approver.Ask {
        @Override
        public Map<String, Object> about() {
            return Map.of("kind", "tests", "seconds", estimate.toSeconds());
        }

        @Override
        public String question() {
            return "Do " + tests + (tests == 1 ? " test" : " tests") + " of the last check again in the copy? At most about " + Approver.roughly(estimate) + ". [y/n] ";
        }
    }

    /** What the person sees before the yes. */
    static Map<String, Object> shown(Before b) {
        List<Map<String, Object>> tests = new ArrayList<>();
        double ms = 0;
        for (Test t : b.tests()) {
            int runs = Again.runs(t, b.runs());
            ms += t.done() == 0 ? 60_000 : (double) t.ms() / (t.done() + PairRunner.AROUND) * (runs + PairRunner.AROUND);
            tests.add(new TreeMap<>(Map.of("name", t.name(), "before", t.outcome().words(), "runs", runs)));
        }
        // twice what was measured: another day the computer may be busy, and every action is done alone first
        long seconds = b.seconds() + 5L * b.alone().size() + Math.round(2 * ms / 1000);
        return new TreeMap<>(Map.of("date", b.date(), "commit", b.commit(), "seconds", seconds, "tests", tests));
    }

    /** All that one yes is for. */
    static List<String> covers(Before b) throws Unusable {
        Actions actions = Actions.parse(b.actions());
        Rules rules = Rules.parse(b.rules());
        PostgresSetup postgres = b.postgres() == null ? null : PostgresSetup.parse(b.postgres());
        List<String> out = new ArrayList<>();
        for (Test t : b.tests()) out.add("Test: " + t.name() + ", up to " + Again.runs(t, b.runs()) + " runs");
        for (Action a : tested(b.checks(actions))) out.add("First done alone in the copy, two times if the first one fails: " + a.name());
        for (Action a : actions.all()) out.add("\"" + a.name() + "\" is the request " + a.method() + " " + a.path());
        for (String r : rules.names()) out.add("Rule: " + r);
        for (String i : rules.ignored()) out.add("Not compared, by the rules file: " + i);
        if (actions.nextPage() != null) out.add("Page opened after every try: " + actions.nextPage());
        if (postgres != null) for (String c : postgres.commands()) out.add("Command run in the copy: " + c);
        if (postgres != null) out.add("Variables set for the copy: " + String.join(", ", new TreeSet<>(postgres.env().keySet())));
        out.add("Start command: " + (b.start().isBlank() ? "the one DevBuddy finds" : b.start()));
        return out;
    }

    private static Set<Action> tested(List<Check> checks) {
        Set<Action> out = new LinkedHashSet<>();
        for (Check k : checks) {
            out.add(k.pair().a());
            out.add(k.pair().b());
        }
        return out;
    }

    /** {@code keep}: gets the new check, and only when every test has a result that a later one can be compared with. */
    static int run(PairRunner.Place place, Before before, String commit, String date, long seconds, Approver approver, Remembered remembered, boolean lines, ConsistencyCheck.Keep keep, PrintStream out)
            throws AngioException, ResetFailed, Unusable, InterruptedException, IOException {
        Actions actions = Actions.parse(before.actions());
        Rules written = Rules.parse(before.rules());
        List<Check> checks = before.checks(actions);
        Map<String, String> gone = new TreeMap<>();
        Rules rules = fitting(place, written, gone);
        List<Verdict> all = new ArrayList<>();
        if (rules == null) {
            for (Test t : before.tests()) all.add(new Verdict(t, Word.CAN_NOT, null, List.of("No rule of the check before fits the database of the new code.")));
            place.close();
            say(all, remembered, actions, checks, lines, out);
            return ConsistencyCheck.NOT_CLEAN;
        }
        try (PairRunner runner = new PairRunner(place, actions, rules, Map.of(), Map.of(), System.nanoTime())) {
            Set<String> tables = new TreeSet<>(place.tables().keySet());
            Map<String, Did> did = new TreeMap<>();
            Map<String, String> stopped = new LinkedHashMap<>();
            Map<String, String> worse = new LinkedHashMap<>();
            for (Action a : tested(checks)) {
                Did was = before.alone().get(a.name());
                for (int i = 0; i < 2; i++) { // once more, before it is called broken
                    stopped.remove(a.name());
                    Tried.Alone x = runner.once(a);
                    place.check();
                    Did now = new Did(runner.rows(a), x.broke());
                    did.put(a.name(), now);
                    List<String> lost = was == null || !x.worked() ? List.of() : Again.lost(was, now, tables);
                    if (!x.worked()) stopped.put(a.name(), "\"" + a.name() + "\" doesn't work any more, done by one person and alone: " + (Tried.SILENT.equals(x.failed()) ? "the app answers, but saves nothing" : x.failed()) + ".");
                    else if (!lost.isEmpty()) stopped.put(a.name(), "\"" + a.name() + "\", done by one person and alone, doesn't do what it did before: " + String.join("; ", lost) + ".");
                    else break;
                }
                if (was == null || stopped.containsKey(a.name())) continue;
                List<String> broke = did.get(a.name()).broke().stream().filter(r -> !was.broke().contains(r) && !remembered.isNormal(Remembered.rule(actions, written, r, a))).toList();
                if (!broke.isEmpty()) worse.put(a.name(), "\"" + a.name() + "\" now breaks this even when one person does it alone: " + Again.quoted(broke) + ".");
            }
            List<Integer> left = new ArrayList<>();
            double ms = 0;
            for (int i = 0; i < checks.size(); i++) {
                Test t = before.tests().get(i);
                Check k = checks.get(i);
                List<String> names = k.pair().a().equals(k.pair().b()) ? List.of(t.first()) : List.of(t.first(), t.second());
                List<String> why = names.stream().filter(stopped::containsKey).map(stopped::get).toList();
                List<String> other = missing(before, names, written, gone, tables);
                List<String> bad = names.stream().filter(worse::containsKey).map(worse::get).toList();
                if (!why.isEmpty()) {
                    List<String> notes = new ArrayList<>(why);
                    notes.add("So nothing can be said about the problem itself. If your change needs the action to be done in another way, run \"check my app\" again.");
                    all.add(new Verdict(t, Word.STOPPED, null, notes));
                } else if (!other.isEmpty()) all.add(new Verdict(t, Word.CAN_NOT, null, other));
                else if (!bad.isEmpty()) all.add(new Verdict(t, t.outcome().known() ? Word.WORSE : Word.NOW, null, bad));
                else {
                    left.add(i);
                    ms += Math.max(0, runner.estimateMs(k, Again.runs(t, before.runs())));
                }
            }
            if (!left.isEmpty() && !approver.approve(new Proposal(left.size(), Duration.ofMillis(Math.max(1000, (long) ms))))) {
                out.println("Nothing was checked.");
                return ConsistencyCheck.STOPPED;
            }
            List<Result> results = new ArrayList<>();
            List<Test> tests = new ArrayList<>();
            for (int i : left) {
                Check k = checks.get(i);
                Test t = before.tests().get(i);
                long began = System.nanoTime();
                Result r = runner.run(k, Again.runs(t, before.runs()));
                Test now = Test.of(k, r, (System.nanoTime() - began) / 1_000_000, runner.inOrder(k));
                results.add(r);
                tests.add(now);
                Set<String> normal = new TreeSet<>();
                for (String rule : now.anyway()) if (rules.names().contains(rule)) for (Action a : List.of(k.pair().a(), k.pair().b())) if (remembered.isNormal(Remembered.rule(actions, written, rule, a))) normal.add(rule);
                all.add(Again.judge(gone.isEmpty() ? t : new Test(t.name(), t.first(), t.second(), t.same(), t.outcome(), t.done(), t.ms(), t.anyway(), null), now, normal));
                place.check();
                out.println("  " + results.size() + " of " + left.size() + " done: " + k.name());
            }
            say(all, remembered, actions, checks, lines, out);
            gone.forEach((rule, why) -> out.println("Rule left out, because it doesn't fit the new code: \"" + rule + "\" (" + why + ")"));
            if (!results.isEmpty()) {
                Set<String> not = new TreeSet<>();
                results.forEach(r -> not.addAll(r.notWatched()));
                out.print("Fields: " + Columns.line(not, runner.important(), rules.ignored()) + "\n");
                out.println(DETAILS);
                out.print(Report.text(results, runner.watched(), List.of(), runner.everyTime(), rules.ignored(), runner.sideTables(), place.refusal() == Checker.Answer.CONFLICT, actions.nextPage(), runner.pageChanges(), Set.of()));
                for (String note : place.notes()) out.println(note + ".");
            }
            if (gone.isEmpty() && left.size() == checks.size() && all.stream().allMatch(v -> v.word().compared())) {
                keep.keep(new Before(date, commit, before.start(), before.runs(), seconds, before.actions(), before.rules(), before.postgres(), tests, did));
            }
            return all.stream().anyMatch(v -> v.word().ordinal() < Word.NOT_FOUND.ordinal()) ? ConsistencyCheck.NOT_CLEAN : ConsistencyCheck.CLEAN;
        } finally {
            place.close();
        }
    }

    /** The rules that still fit the database; the others go into {@code gone}, with the reason. Null when none fits. */
    private static Rules fitting(PairRunner.Place place, Rules written, Map<String, String> gone) throws ResetFailed {
        Set<String> names = new TreeSet<>();
        for (String name : written.names()) {
            try {
                place.fits(written.only(Set.of(name), Set.of()));
                names.add(name);
            } catch (Unusable e) {
                gone.put(name, e.getMessage());
            }
        }
        if (names.isEmpty()) return null;
        Set<String> columns = new TreeSet<>();
        for (String c : written.ignored()) { // a column that is gone needs no ignoring
            try {
                place.fits(written.only(names, Set.of(c)));
                columns.add(c);
            } catch (Unusable e) {
                // gone
            }
        }
        return written.only(names, columns);
    }

    /** Why this test would not be the same one any more: a rule or a table that it is about doesn't fit the new code. */
    private static List<String> missing(Before before, List<String> actions, Rules written, Map<String, String> gone, Set<String> tables) {
        Set<String> changed = new TreeSet<>();
        for (String a : actions) if (before.alone().containsKey(a)) changed.addAll(before.alone().get(a).rows().keySet());
        List<String> out = new ArrayList<>();
        for (String t : changed) if (!tables.contains(t)) out.add("The new code has no table " + t + " any more, which the test is about.");
        Set<String> low = new TreeSet<>();
        for (String t : changed) low.add(t.replace("\"", "").toLowerCase(Locale.ROOT));
        gone.forEach((rule, why) -> {
            if (written.tables(rule).stream().anyMatch(low::contains)) out.add("A rule doesn't fit the new code any more: " + why + ".");
        });
        if (!out.isEmpty()) out.add("Run \"check my app\" again for a new start.");
        return out;
    }

    private static void say(List<Verdict> all, Remembered remembered, Actions actions, List<Check> checks, boolean lines, PrintStream out) {
        out.print("\n");
        for (Verdict v : all.stream().sorted(Comparator.comparing(Verdict::word)).toList()) {
            Check k = checks.stream().filter(c -> c.name().equals(v.before().name())).findFirst().orElseThrow();
            List<String> notes = new ArrayList<>(v.notes());
            if (remembered.isNormal(Remembered.test(actions, k))) notes.add("You called the result of this test normal before.");
            String now = v.after() == null ? "Not tried at the same moment." : v.after().words();
            out.print(v.words() + ": " + v.before().name() + "\n");
            out.print("    Before: " + v.before().outcome().words() + "\n");
            out.print("    Now: " + now + "\n");
            for (String n : notes) out.print("    " + n + "\n");
            if (!lines) continue;
            try {
                out.print(MARK + new ObjectMapper().writeValueAsString(new TreeMap<>(Map.of("test", v.before().name(), "word", v.words(), "problem", v.word().problem(), "before", v.before().outcome().words(), "now", now, "notes", notes))) + "\n");
            } catch (JsonProcessingException e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
