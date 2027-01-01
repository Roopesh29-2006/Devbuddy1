package com.proofix.agent.consistency;

import com.proofix.runner.angio.AngioException;
import com.proofix.agent.approval.Approver;
import com.proofix.agent.consistency.Actions.Action;
import com.proofix.agent.consistency.DatabaseReset.ResetFailed;
import com.proofix.agent.consistency.Remembered.Normal;
import com.proofix.agent.consistency.Rules.Unusable;

import java.io.IOException;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Does every action once, alone: what doesn't work alone can't be tested, and a rule that breaks alone is no matter of timing. What each reads and writes shows which can clash. */
final class ConsistencyTry {
    private ConsistencyTry() {}

    /** Only the person knows. */
    record IsNormal(String rule, String action) implements Approver.Ask {
        @Override
        public Map<String, Object> about() {
            return Map.of("kind", "normal");
        }

        @Override
        public String question() {
            return "The rule \"" + rule + "\" is broken after one customer does \"" + action + "\" alone, with nobody else there. Is this normal in your app? "
                    + "If you say yes, DevBuddy doesn't count it as a problem, and every report still names it. [y/n] ";
        }

        @Override
        public String yes() {
            return "Yes, this is normal";
        }
    }

    static int run(PairRunner.Place place, Actions actions, Rules rules, Map<String, String> cookies, Approver approver, Remembered remembered, PrintStream out)
            throws AngioException, ResetFailed, Unusable, InterruptedException, IOException {
        try (PairRunner runner = new PairRunner(place, actions, rules, cookies, Map.of(), 1)) {
            List<Tried.Alone> all = new ArrayList<>();
            Map<String, Integer> left = new LinkedHashMap<>();
            for (Action a : actions.all()) {
                if (a.onlyPrepares()) continue; // done with those that need it
                Tried.Alone x;
                if (remembered.givenUp(a.name())) x = new Tried.Alone(a, 0, "it failed " + (Remembered.CORRECTIONS + 1) + " times, each time in another way it was written", java.util.Set.of(), null, List.of());
                else {
                    x = runner.once(a);
                    place.check();
                    if (x.worked()) remembered.worked(a.name());
                    else remembered.failed(a.name(), actions.definition(a));
                }
                all.add(x);
                left.put(a.name(), Math.max(0, Remembered.CORRECTIONS - remembered.corrections(a.name())));
            }
            // why an action fails may be one before it, which was refused without an error
            List<String> silent = new ArrayList<>();
            for (Action a : actions.all()) {
                if (!a.onlyPrepares() || a.method().equals("GET") || all.stream().noneMatch(x -> !x.worked() && actions.before(x.action()).contains(a))) continue;
                if (Tried.SILENT.equals(runner.once(a).failed())) silent.add(a.name());
            }
            List<String> normal = new ArrayList<>();
            for (Tried.Alone a : all) for (String rule : a.broke()) {
                Normal n = Remembered.rule(actions, rules, rule, a.action());
                if (!remembered.isNormal(n) && approver.approve(new IsNormal(rule, a.action().name()))) remembered.normal(n);
                if (remembered.isNormal(n)) normal.add(n.words());
            }
            out.println();
            List<Tried.Idea> ideas = new ArrayList<>(Tried.ideas(actions, rules, all));
            List<String> skipped = ideas.stream().filter(i -> remembered.isNormal(Remembered.test(actions, i.check()))).map(i -> i.check().name()).toList();
            ideas.removeIf(i -> skipped.contains(i.check().name()));
            out.print(Tried.text(all, left, normal, ideas, skipped));
            for (String s : silent) out.print("\"" + s + "\" comes first for others, and alone " + Tried.SILENT + "\n");
            out.print(Tried.missing(all, rules));
            if (all.stream().anyMatch(Tried.Alone::worked)) out.print(Tried.blind(all, rules.ignored()));
            List<Tried.Idea> offered = new ArrayList<>(Tried.best(ideas));
            offered.addAll(Tried.next(ideas, Tried.best(ideas)));
            for (Tried.Idea i : offered) { // for the question before the tests
                double ms = runner.estimateMs(i.check(), PairRunner.RUNS);
                if (ms > 0) out.print("Takes at most about " + Math.max(1, Math.round(ms / 1000)) + " s: " + i.check().name() + "\n");
            }
            return all.stream().allMatch(Tried.Alone::worked) ? ConsistencyCheck.CLEAN : ConsistencyCheck.NOT_CLEAN;
        } finally {
            place.close();
        }
    }
}
