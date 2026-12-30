package com.proofix.agent.consistency;

import com.proofix.agent.consistency.Actions.Action;
import com.proofix.agent.consistency.Actions.Pair;
import com.proofix.agent.consistency.Checker.Answer;
import com.proofix.agent.consistency.Checker.Bucket;
import com.proofix.agent.consistency.Checker.Judged;
import com.proofix.agent.consistency.Checker.Reading;
import com.proofix.agent.consistency.Checker.Reference;
import com.proofix.agent.consistency.DatabaseReset.ResetFailed;
import com.proofix.agent.consistency.Person.Said;
import com.proofix.agent.consistency.Rules.Unusable;
import com.proofix.runner.angio.AngioException;

import java.io.IOException;
import java.net.http.HttpRequest;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Does two actions at the same moment, many times, each time from the same state of the copy's database, and lets
 * {@link Checker} judge the end state. First each order without overlap, twice, to learn what is right; once more at the
 * end, to see whether the app remembered something the database reset doesn't bring back.
 */
public final class PairRunner implements AutoCloseable {

    public static final int RUNS = 60;
    public static final int QUICK_RUNS = 20;
    /** Resets and single runs around the overlapped ones: each action alone, and both orders three times. */
    static final int AROUND = 8;
    private static final double MOST_OFFSET_MS = 10;

    /** The copy the check runs on; a seam for tests. */
    public interface Place {
        String baseUrl();

        /** Refuses rules that don't fit the copy's database. */
        void fits(Rules rules) throws ResetFailed, Unusable;

        /** What the rules see now. Refuses when the copy is no longer kept away from real data. */
        Map<String, Reading> look(Rules rules) throws ResetFailed, Unusable;

        Saved save() throws ResetFailed;

        /** Counts the lines the app has printed so far that say its database refused an overlap. */
        long lockedLines();

        /** What such a refusal is called here: {@link Answer#LOCKED} for SQLite, {@link Answer#CONFLICT} for PostgreSQL. */
        default Answer refusal() {
            return Answer.LOCKED;
        }
    }

    /** A saved state of the copy's database. */
    public interface Saved extends AutoCloseable {
        void reset() throws ResetFailed;

        @Override
        void close();
    }

    /**
     * What one pair gave. {@code notCovered}: why it could not be checked, else null. {@code notReliable}: why the numbers
     * can't be trusted, else null. {@code impossible}: rules that hold, but over values no order of the two gives. {@code buckets} counts the overlapped runs only.
     */
    public record Result(String pair, int runs, int overlapped, Map<Bucket, Integer> buckets, Map<String, Integer> brokenRules, Map<String, Integer> impossible, List<String> brokenAnyway,
                         String notReliable, String notCovered) {
        public int count(Bucket b) {
            return buckets.getOrDefault(b, 0);
        }

        /** Every overlapped run was consistent, and there is nothing to doubt. */
        public boolean clean() {
            return notCovered == null && notReliable == null && overlapped > 0 && count(Bucket.CONSISTENT) == overlapped;
        }
    }

    /** Both people right before the pair: their cookies and their finished requests. */
    private record Moment(Map<String, String> one, Map<String, String> two, HttpRequest a, HttpRequest b) {}

    private record Alone(Map<String, Reading> state, List<Said> said) {
        String outcomes() {
            return said.stream().map(Said::outcome).toList().toString();
        }
    }

    private final Place place;
    private final Actions actions;
    private final Rules rules;
    private final Random random;
    private final Person one;
    private final Person two;
    private final Saved start;
    private final Map<String, String> startOne;
    private final Map<String, String> startTwo;
    private final ExecutorService both = Executors.newFixedThreadPool(2);

    /** {@code first}, {@code second}: the cookies of the two logins, made before this; empty when nobody logs in. */
    public PairRunner(Place place, Actions actions, Rules rules, Map<String, String> first, Map<String, String> second, long seed)
            throws AngioException, ResetFailed, Unusable {
        this.place = place;
        this.actions = actions;
        this.rules = rules;
        this.random = new Random(seed);
        String refused = place.refusal() == Answer.CONFLICT ? Person.CONFLICT : Person.LOCKED;
        this.one = new Person(place.baseUrl(), 1, refused);
        this.two = new Person(place.baseUrl(), 2, refused);
        this.startOne = Map.copyOf(first);
        this.startTwo = Map.copyOf(second);
        place.fits(rules);
        this.start = place.save();
    }

    /** Goes back to the start and does what both people need before the pair; null when that failed, with the reason in {@code why}. */
    private Moment prepare(Pair p, String[] why) throws ResetFailed, InterruptedException {
        start.reset();
        one.cookies(startOne);
        two.cookies(startTwo);
        try {
            for (int i = 0; i < 2; i++) {
                Person who = i == 0 ? one : two;
                for (Action need : actions.before(i == 0 ? p.a() : p.b())) {
                    Said s = who.send(who.prepare(need));
                    if (s.status() == 0 || s.status() >= 400) {
                        why[0] = "\"" + need.name() + "\", which is needed first, failed (" + status(s) + ")";
                        return null;
                    }
                }
            }
            HttpRequest a = one.prepare(p.a());
            HttpRequest b = two.prepare(p.b());
            return new Moment(one.cookies(), two.cookies(), a, b);
        } catch (IOException e) {
            why[0] = "a page with a form did not open (" + e.getMessage() + ")";
            return null;
        }
    }

    private static String status(Said s) {
        return s.status() == 0 ? "no answer" : "status " + s.status();
    }

    private Alone alone(Saved from, Moment m, boolean a, boolean b, boolean aFirst) throws ResetFailed, InterruptedException, Unusable {
        from.reset();
        one.cookies(m.one());
        two.cookies(m.two());
        List<Said> said = new ArrayList<>();
        Said sa = null;
        Said sb = null;
        if (a && aFirst) sa = one.send(m.a());
        if (b) sb = two.send(m.b());
        if (a && !aFirst) sa = one.send(m.a());
        if (sa != null) said.add(sa);
        if (sb != null) said.add(sb);
        return new Alone(place.look(rules), said);
    }

    /** How long a pair takes, from its actions done alone; {@code -1} when it can't be done alone. */
    public double estimateMs(Pair p, int runs) throws ResetFailed, InterruptedException, Unusable {
        String[] why = {null};
        long t0 = System.nanoTime();
        Moment m = prepare(p, why);
        if (m == null) return -1;
        double prepared = (System.nanoTime() - t0) / 1e6;
        try (Saved from = place.save()) {
            t0 = System.nanoTime();
            Alone x = alone(from, m, true, true, true);
            double pair = (System.nanoTime() - t0) / 1e6;
            if (x.said().stream().anyMatch(s -> s.status() == 0)) return -1;
            return prepared + pair * (runs + AROUND);
        }
    }

    public Result run(Pair p, int runs) throws ResetFailed, InterruptedException, Unusable {
        String[] why = {null};
        Moment m = prepare(p, why);
        if (m == null) return notCovered(p, why[0]);
        try (Saved from = place.save()) {
            Map<String, Reading> none = place.look(rules);
            Alone onlyA = alone(from, m, true, false, true);
            Alone onlyB = alone(from, m, false, true, true);
            for (Alone x : List.of(onlyA, onlyB)) {
                Said s = x.said().get(0);
                if (s.status() == 0 || s.status() >= 400) return notCovered(p, "\"" + (x == onlyA ? p.a() : p.b()).name() + "\" fails even alone (" + status(s) + ")");
            }
            if (onlyA.state().equals(none) && onlyB.state().equals(none)) return notCovered(p, "no rule sees anything change when these actions are done, or they didn't do anything");
            Alone ab = alone(from, m, true, true, true);
            Alone ba = alone(from, m, true, true, false);
            String notReliable = unlike(ab, alone(from, m, true, true, true), ba, alone(from, m, true, true, false)) ? "the same order gave different results without any overlap" : null;
            Reference right = new Reference(List.of(ab.state(), ba.state()), onlyA.state(), onlyB.state(), none);
            List<String> anyway = Checker.brokenAnyway(right);

            Map<Bucket, Integer> buckets = new EnumMap<>(Bucket.class);
            Map<String, Integer> broken = new TreeMap<>();
            Map<String, Integer> impossible = new TreeMap<>();
            int overlapped = 0;
            double most = Math.min(MOST_OFFSET_MS, Math.min(onlyA.said().get(0).ms(), onlyB.said().get(0).ms()) / 2);
            for (int i = 0; i < runs; i++) {
                from.reset();
                one.cookies(m.one());
                two.cookies(m.two());
                long lockedBefore = place.lockedLines();
                Said[] s = overlap(m, random.nextBoolean(), (long) (random.nextDouble() * most * 1e6));
                Map<String, Reading> end = place.look(rules);
                if (Math.max(s[0].from(), s[1].from()) >= Math.min(s[0].to(), s[1].to())) continue;
                overlapped++;
                boolean lockedLine = (answer(s[0], onlyA, false) != Answer.DONE || answer(s[1], onlyB, false) != Answer.DONE) && waited(lockedBefore);
                Judged j = Checker.judge(right, end, answer(s[0], onlyA, lockedLine), answer(s[1], onlyB, lockedLine));
                buckets.merge(j.bucket(), 1, Integer::sum);
                for (String r : j.rules()) (j.broken().contains(r) ? broken : impossible).merge(r, 1, Integer::sum);
            }
            if (notReliable == null && unlike(ab, alone(from, m, true, true, true), ba, alone(from, m, true, true, false))) {
                notReliable = "after the runs the app answered differently than before them, without any overlap: it remembers something outside its database";
            }
            return new Result(p.name(), runs, overlapped, buckets, broken, impossible, anyway, notReliable, null);
        }
    }

    private static Result notCovered(Pair p, String why) {
        return new Result(p.name(), 0, 0, Map.of(), Map.of(), Map.of(), List.of(), null, why);
    }

    private static boolean unlike(Alone ab, Alone ab2, Alone ba, Alone ba2) {
        return !ab.state().equals(ab2.state()) || !ba.state().equals(ba2.state()) || !ab.outcomes().equals(ab2.outcomes()) || !ba.outcomes().equals(ba2.outcomes());
    }

    /** The app's output comes a moment after its answer. */
    private boolean waited(long before) throws InterruptedException {
        for (int i = 0; i < 10; i++) {
            if (place.lockedLines() > before) return true;
            Thread.sleep(20);
        }
        return false;
    }

    /** {@code lockedLine}: the app said in its output that the database refused; some apps then answer 200 with an error page. */
    private Answer answer(Said s, Alone alone, boolean lockedLine) {
        if (s.limited()) return Answer.LIMITED;
        if (s.outcome().equals(alone.said().get(0).outcome())) return Answer.DONE;
        if (s.locked() || lockedLine) return place.refusal();
        return s.status() == 0 || s.status() >= 500 ? Answer.ERROR : Answer.DECLINED;
    }

    private Said[] overlap(Moment m, boolean aFirst, long offset) throws InterruptedException {
        CyclicBarrier go = new CyclicBarrier(2);
        Future<Said> a = both.submit(() -> after(go, aFirst ? 0 : offset, one, m.a()));
        Future<Said> b = both.submit(() -> after(go, aFirst ? offset : 0, two, m.b()));
        try {
            return new Said[] {a.get(), b.get()};
        } catch (ExecutionException e) {
            throw new IllegalStateException(e.getCause());
        }
    }

    private static Said after(CyclicBarrier go, long wait, Person who, HttpRequest r) throws InterruptedException, BrokenBarrierException {
        go.await();
        long until = System.nanoTime() + wait;
        while (System.nanoTime() < until) Thread.onSpinWait();
        return who.send(r);
    }

    @Override
    public void close() {
        both.shutdownNow();
        start.close();
    }
}
