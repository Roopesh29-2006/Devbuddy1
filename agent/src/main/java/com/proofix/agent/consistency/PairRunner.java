package com.proofix.agent.consistency;

import com.proofix.agent.consistency.Actions.Action;
import com.proofix.agent.consistency.Actions.Check;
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
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;

/**
 * Does two actions at the same moment, many times, each time from the same state of the copy's database, and lets
 * {@link Checker} judge the end state. First each order without overlap, twice, to learn what is right; once more at the
 * end, to see whether the app remembered something the database reset doesn't bring back.
 */
public final class PairRunner implements AutoCloseable {

    public static final int RUNS = 60;
    public static final int QUICK_RUNS = 20;
    /** Resets and single runs around the overlapped ones: each action alone twice, and both orders three times. */
    static final int AROUND = 10;
    /** After so many overlapped runs, a problem that came {@link #SAME} times ends the test. Without a problem all runs are needed. */
    static final int EARLY = 10;
    static final int SAME = 3;
    private static final double MOST_OFFSET_MS = 10;
    private static final long SECOND_MS = 1_100;
    private static final String APART = "each answer is possible, but not both with this data";

    /** The copy the check runs on; a seam for tests. */
    public interface Place {
        String baseUrl();

        /** Refuses rules that don't fit the copy's database. */
        void fits(Rules rules) throws ResetFailed, Unusable;

        /** What the rules see now. */
        Map<String, Reading> look(Rules rules) throws ResetFailed, Unusable;

        Saved save() throws ResetFailed;

        /** Every table: how many rows, a space, and a checksum of them. */
        Map<String, String> tables() throws ResetFailed;

        /** Every column of these tables, and in which rows a rule compares it. */
        Map<String, Map<String, Columns.Print>> columns(Rules rules, Set<String> tables) throws ResetFailed;

        /** Refuses when the copy is no longer kept away from real data. */
        default void check() throws ResetFailed {}

        /** A secret that the app gave a test customer, which a request sends back: what the app prints must not keep it. */
        default void hide(String secret) {}

        /** Ends what this place itself opened; the app goes on. */
        default void close() {}

        /** What the person should know about the resets, after the runs. */
        default List<String> notes() {
            return List.of();
        }

        /** Counts the lines the app has printed so far that say its database refused an overlap. */
        long lockedLines();

        /** Watches which tables the app reads from now on; null when that can't be seen here. */
        default Reads reads() throws ResetFailed, InterruptedException {
            return null;
        }

        /** What such a refusal is called here: {@link Answer#LOCKED} for SQLite, {@link Answer#CONFLICT} for PostgreSQL. */
        default Answer refusal() {
            return Answer.LOCKED;
        }
    }

    /** The tables that were read since it was asked for. */
    public interface Reads {
        Set<String> end() throws ResetFailed, InterruptedException;
    }

    /** A saved state of the copy's database. */
    public interface Saved extends AutoCloseable {
        void reset() throws ResetFailed;

        @Override
        void close();
    }

    /**
     * What one pair gave. {@code done}: of {@code runs}, fewer when the same problem ended it early. {@code notCovered}: why it could not be checked, else null. {@code notReliable}: why the numbers
     * can't be trusted, else null. {@code notWatched}: columns that the two change and no rule compares. {@code impossible}: rules that hold, but over values no order of the two gives. {@code together}: rules that hold one by one, but that no single order explains at once, with commas between them; {@code repaired}: the same, for runs that were wrong only until the next page was opened. {@code buckets} counts the overlapped runs only.
     */
    public record Result(String pair, String why, int runs, int done, int overlapped, Map<Bucket, Integer> buckets, Map<String, Integer> brokenRules, Map<String, Integer> impossible, Map<String, Integer> together, Map<String, Integer> repaired, List<String> brokenAnyway,
                         Answers answers, Set<String> notWatched, String notReliable, String notCovered) {
        public int count(Bucket b) {
            return buckets.getOrDefault(b, 0);
        }

        /** Every overlapped run was consistent, there is nothing to doubt, and a rule compares every column that changes. */
        public boolean clean() {
            return notWatched.isEmpty() && nothingWrong();
        }

        /** As {@link #clean}, but only for what the rules watch. */
        public boolean nothingWrong() {
            return notCovered == null && notReliable == null && overlapped > 0 && count(Bucket.CONSISTENT) == overlapped && answers.strange() == 0;
        }
    }

    /**
     * What the customers were told, in runs. {@code errors}: a server error or no answer; {@code silent}: of these, only no
     * answer. {@code strange}: an answer that neither order gives, by {@code kinds}; {@code look}: of these, a page that isn't a
     * server error and that neither order shows; {@code other}: of these, two customers whose answers are normal one by one, but not
     * both. {@code friendly}: the same for one customer, with the right data: not a problem, and not in {@code strange}; {@code saved}: of these, the data ended as an order leaves it. {@code differ}: not compared, because the same order
     * gave different answers without any overlap; then only the status and the address of the answers count.
     */
    public record Answers(int errors, int silent, int strange, int look, int other, int friendly, int saved, Map<String, Integer> kinds, boolean differ) {
        static final Answers NONE = new Answers(0, 0, 0, 0, 0, 0, 0, Map.of(), false);
    }

    /** Right before the pair: the cookies of both people, or of the one who does both, and the finished requests. */
    private record Moment(boolean same, Map<String, String> one, Map<String, String> two, HttpRequest a, HttpRequest b) {}

    /** {@code first}: right after the actions; {@code state}: after the next page was opened too, the same without one. {@code page}: the worst answer of that page, or null. */
    private record Alone(Map<String, Reading> first, Map<String, Reading> state, List<Said> said, Said page) {
        String outcomes() {
            return said.stream().map(Said::outcome).toList().toString();
        }

        String seen() {
            return said.stream().map(Said::seen).toList().toString();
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
    private final Map<String, Set<String>> changes = new java.util.HashMap<>();
    /** The rows that value rules saw before the pair. */
    private Map<String, Set<String>> known = Map.of();
    private final Set<String> everyTime = new java.util.TreeSet<>();
    private final Set<String> important = new java.util.TreeSet<>();
    private final Set<String> sideTables = new java.util.TreeSet<>();
    private final Set<String> pageChanges = new java.util.TreeSet<>();
    private final Map<String, Integer> watched = new TreeMap<>();
    private final Map<String, Set<String>> savedTwice = new TreeMap<>();
    private final Map<String, Map<String, Long>> rows = new java.util.HashMap<>();
    private final Map<String, String> inOrder = new java.util.HashMap<>();
    private final ExecutorService both = Executors.newFixedThreadPool(2);

    /** {@code first}, {@code second}: the cookies of the two logins, made before this; empty when nobody logs in. */
    public PairRunner(Place place, Actions actions, Rules rules, Map<String, String> first, Map<String, String> second, long seed)
            throws AngioException, ResetFailed, Unusable {
        this.place = place;
        this.actions = actions;
        this.rules = rules;
        this.random = new Random(seed);
        String refused = place.refusal() == Answer.CONFLICT ? Person.CONFLICT : Person.LOCKED;
        this.one = new Person(place.baseUrl(), 1, refused, place::hide);
        this.two = new Person(place.baseUrl(), 2, refused, place::hide);
        this.startOne = Map.copyOf(first);
        this.startTwo = Map.copyOf(second);
        place.fits(rules);
        this.start = place.save();
    }

    /** Goes back to the start and does what both people need before the pair; null when that failed, with the reason in {@code why}. */
    private Moment prepare(Check k, String[] why) throws ResetFailed, InterruptedException {
        start.reset();
        one.cookies(startOne);
        two.cookies(startTwo);
        Pair p = k.pair();
        List<Action> done = new ArrayList<>();
        try {
            for (int i = 0; i < 2; i++) {
                Person who = i == 0 || k.same() ? one : two;
                for (Action need : actions.before(i == 0 ? p.a() : p.b())) {
                    if (k.same() && done.contains(need)) continue; // one customer does it once
                    done.add(need);
                    Said s = who.send(who.prepare(need));
                    if (s.status() == 0 || s.status() >= 400) {
                        why[0] = "\"" + need.name() + "\", which is needed first, failed (" + status(s) + ")";
                        return null;
                    }
                }
            }
            HttpRequest a = one.prepare(p.a());
            HttpRequest b = (k.same() ? one : two).prepare(p.b());
            return new Moment(k.same(), one.cookies(), two.cookies(), k.same() ? one.fresh(a) : a, b);
        } catch (IOException e) {
            why[0] = e instanceof Person.NoToken ? e.getMessage() : "a page with a form did not open (" + e.getMessage() + ")";
            return null;
        }
    }

    private static String status(Said s) {
        return s.status() == 0 ? "no answer" : "status " + s.status();
    }

    private Alone alone(Saved from, Moment m, boolean a, boolean b, boolean aFirst) throws ResetFailed, InterruptedException, Unusable {
        return alone(from, m, a, b, aFirst, true);
    }

    private Alone alone(Saved from, Moment m, boolean a, boolean b, boolean aFirst, boolean next) throws ResetFailed, InterruptedException, Unusable {
        from.reset();
        one.cookies(m.one());
        two.cookies(m.two());
        List<Said> said = new ArrayList<>();
        Person other = m.same() ? one : two;
        Said sa = null;
        Said sb = null;
        if (a && aFirst) sa = one.send(m.a());
        if (b) sb = other.send(m.same() && sa != null ? other.fresh(m.b()) : m.b()); // the second one has what the first answer set
        if (a && !aFirst) sa = one.send(m.same() ? one.fresh(m.a()) : m.a());
        if (sa != null) said.add(sa);
        if (sb != null) said.add(sb);
        Map<String, Reading> first = look();
        Said page = next ? nextPage(m) : null;
        return new Alone(first, page == null ? first : look(), said, page);
    }

    /** Opens the next page as whoever did the pair; null when the file names none. The worst answer counts. */
    private Said nextPage(Moment m) throws InterruptedException {
        if (actions.nextPage() == null) return null;
        Said a = one.open(actions.nextPage());
        if (m.same() || broken(a)) return a;
        return two.open(actions.nextPage());
    }

    private static boolean broken(Said s) {
        return s.status() == 0 || s.status() >= 400;
    }

    /** How long a pair takes, from its actions done alone; {@code -1} when it can't be done alone. */
    public double estimateMs(Check k, int runs) throws ResetFailed, InterruptedException, Unusable {
        String[] why = {null};
        long t0 = System.nanoTime();
        Moment m = prepare(k, why);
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

    /** The tables that {@code a} changes when it is done alone; null when it can't be done. */
    public Set<String> changes(Action a) throws ResetFailed, InterruptedException, Unusable {
        if (changes.containsKey(a.name())) return changes.get(a.name());
        Set<String> out = null;
        Moment m = prepare(new Check(new Pair(a, a), true, null), new String[1]);
        if (m != null) try (Saved from = place.save()) {
            Map<String, String> before = place.tables();
            Said s = alone(from, m, true, false, true, false).said().get(0);
            if (s.status() > 0 && s.status() < 400) {
                out = new java.util.TreeSet<>();
                for (Map.Entry<String, String> t : place.tables().entrySet()) if (!t.getValue().equals(before.get(t.getKey()))) out.add(t.getKey());
            }
        }
        changes.put(a.name(), out);
        return out;
    }

    /** Does {@code a} once, by one customer and alone. */
    Tried.Alone once(Action a) throws ResetFailed, InterruptedException, Unusable {
        String[] why = {null};
        Moment m = prepare(new Check(new Pair(a, a), true, null), why);
        if (m == null) return new Tried.Alone(a, 0, why[0], Set.of(), null, List.of());
        try (Saved from = place.save()) {
            known = Map.of();
            Map<String, Reading> none = place.look(rules);
            Map<String, String> before = place.tables();
            from.reset();
            one.cookies(m.one());
            Reads reads = place.reads();
            Said s = one.send(m.a());
            Set<String> read = reads == null ? null : reads.end();
            if (broken(s)) return new Tried.Alone(a, s.status(), status(s), Set.of(), null, List.of());
            Map<String, Reading> state = place.look(rules);
            Set<String> writes = new java.util.TreeSet<>();
            Map<String, Long> more = new TreeMap<>();
            place.tables().forEach((t, sum) -> {
                if (sum.equals(before.get(t))) return;
                writes.add(t);
                if (!ConsistencyCheck.side(t)) more.put(t, rows(sum) - rows(before.get(t)));
            });
            rows.put(a.name(), more);
            // a friendly answer proves nothing: a form that refuses its fields answers with status 200 too
            if (!a.method().equals("GET") && writes.stream().allMatch(ConsistencyCheck::side)) return new Tried.Alone(a, s.status(), Tried.SILENT, Set.of(), null, List.of());
            // the same again: what is another value each time can't be compared
            var after = changed(before);
            from.reset();
            one.cookies(m.one());
            Thread.sleep(SECOND_MS); // a time in whole seconds must be able to be another one
            Said again = one.send(m.a());
            var after2 = changed(before);
            Set<String> names = new java.util.TreeSet<>(after.keySet());
            names.addAll(after2.keySet());
            from.reset();
            Columns.Changed columns = Columns.compare(place.columns(rules, names), List.of(new Columns.Twice(after, after2, s.outcome().equals(again.outcome()))), rules.ignored());
            List<String> broke = state.entrySet().stream().filter(e -> e.getValue().broken() > none.get(e.getKey()).broken()).map(Map.Entry::getKey).toList();
            return new Tried.Alone(a, s.status(), null, writes, read, broke, columns);
        }
    }

    /** The tables that {@code a} changed when {@link #once} did it, with how many rows more each had. */
    Map<String, Long> rows(Action a) {
        return rows.getOrDefault(a.name(), Map.of());
    }

    /** A checksum of what the two save one after the other, in both orders; null when it was not the same each time. */
    String inOrder(Check k) {
        return inOrder.get(k.name());
    }

    /** What the rules see in {@code state} and not in {@code none}. */
    private static String added(Map<String, Reading> state, Map<String, Reading> none) {
        StringBuilder out = new StringBuilder();
        state.forEach((rule, r) -> {
            List<String> left = new ArrayList<>(r.values());
            none.get(rule).values().forEach(left::remove);
            out.append(rule).append('=').append(left).append('\n');
        });
        return out.toString();
    }

    /** One customer did it, and then did it again: the second time added as many new rows as the first. */
    private void savedTwice(Action a, Map<String, String> before, Map<String, String> once, Map<String, String> twice) {
        Set<String> out = new java.util.TreeSet<>();
        for (String t : twice.keySet()) {
            long first = rows(once.get(t)) - rows(before.get(t));
            if (first > 0 && rows(twice.get(t)) - rows(once.get(t)) == first && !ConsistencyCheck.side(t) && !pageChanges.contains(t)) out.add(t);
        }
        if (!out.isEmpty()) savedTwice.put(a.name(), out);
    }

    private static long rows(String table) {
        return table == null ? 0 : Long.parseLong(table.substring(0, table.indexOf(' ')));
    }

    /** Actions that one customer can do two times in a row and that are saved two times, with the tables. Only the person knows whether that is right. */
    public Map<String, Set<String>> savedTwice() {
        return savedTwice;
    }

    /** Columns that no rule watches in some pair, and that look like an amount, a count, a state or an owner. */
    Set<String> important() {
        return important;
    }

    /** Columns that got another value each time the same was done alone, so far. */
    public Set<String> everyTime() {
        return everyTime;
    }

    /** Session and log tables that changed, so far. */
    public Set<String> sideTables() {
        return sideTables;
    }

    /** Tables that opening the next page alone changed, so far. */
    public Set<String> pageChanges() {
        return pageChanges;
    }

    /** The columns of the tables that are not as in {@code before}. */
    private Map<String, Map<String, Columns.Print>> changed(Map<String, String> before) throws ResetFailed {
        Set<String> tables = new java.util.TreeSet<>();
        place.tables().forEach((t, sum) -> {
            if (!sum.equals(before.get(t))) tables.add(t);
        });
        return place.columns(rules, tables);
    }

    /** The most rows, or groups of rows, every rule has watched so far. */
    public Map<String, Integer> watched() {
        return watched;
    }

    private Map<String, Reading> look() throws ResetFailed, Unusable {
        Map<String, Reading> now = place.look(rules);
        now = Rules.withoutNewKeys(now, known);
        now.forEach((rule, r) -> watched.merge(rule, r.values().size(), Math::max));
        return now;
    }

    public Result run(Check k, int runs) throws ResetFailed, InterruptedException, Unusable {
        Pair p = k.pair();
        String[] why = {null};
        Moment m = prepare(k, why);
        if (m == null) return notCovered(k, why[0]);
        try (Saved from = place.save()) {
            known = Map.of();
            known = rules.keys(place.look(rules));
            Map<String, String> tables = place.tables();
            Alone none = alone(from, m, false, false, true);
            if (none.page() != null) {
                if (broken(none.page())) return notCovered(k, "the next page, " + actions.nextPage() + ", can't be opened even alone (" + status(none.page()) + ")");
                place.tables().forEach((t, sum) -> {
                    if (!sum.equals(tables.get(t))) pageChanges.add(t);
                });
            }
            long began = System.nanoTime();
            Alone onlyA = alone(from, m, true, false, true);
            var afterA = changed(tables);
            boolean pressed = m.same() && p.a().equals(p.b()) && !p.a().method().equals("GET");
            Map<String, String> once = pressed ? place.tables() : null;
            Alone onlyB = alone(from, m, false, true, true);
            var afterB = changed(tables);
            for (Alone x : List.of(onlyA, onlyB)) {
                Said s = x.said().get(0);
                if (s.status() == 0 || s.status() >= 400) return notCovered(k, "\"" + (x == onlyA ? p.a() : p.b()).name() + "\" fails even alone (" + status(s) + ")");
            }
            Alone ab = alone(from, m, true, true, true);
            var afterAb = changed(tables);
            if (pressed) savedTwice(p.a(), tables, once, place.tables());
            Alone ba = alone(from, m, true, true, false);
            var afterBa = changed(tables);
            // a time in whole seconds must be able to be another one the second time
            Thread.sleep(Math.max(0, SECOND_MS - (System.nanoTime() - began) / 1_000_000));
            Alone onlyA2 = alone(from, m, true, false, true);
            var afterA2 = changed(tables);
            Alone onlyB2 = alone(from, m, false, true, true);
            var afterB2 = changed(tables);
            Alone ab2 = alone(from, m, true, true, true);
            var afterAb2 = changed(tables);
            Alone ba2 = alone(from, m, true, true, false);
            var afterBa2 = changed(tables);
            var after = List.of(new Columns.Twice(afterA, afterA2, onlyA.outcomes().equals(onlyA2.outcomes())), new Columns.Twice(afterB, afterB2, onlyB.outcomes().equals(onlyB2.outcomes())),
                    new Columns.Twice(afterAb, afterAb2, ab.outcomes().equals(ab2.outcomes())), new Columns.Twice(afterBa, afterBa2, ba.outcomes().equals(ba2.outcomes())));
            Set<String> names = new java.util.TreeSet<>();
            for (var twice : after) {
                names.addAll(twice.first().keySet());
                names.addAll(twice.second().keySet());
            }
            from.reset();
            Columns.Changed columns = Columns.compare(place.columns(rules, names), after, rules.ignored());
            everyTime.addAll(columns.everyTime());
            important.addAll(columns.important());
            sideTables.addAll(columns.sideTables());
            if (Stream.of(onlyA, onlyB).allMatch(x -> x.first().equals(none.first()) && x.state().equals(none.state()))) {
                return notCovered(k, "no rule sees anything change when these actions are done, or they didn't do anything", columns.notWatched());
            }
            boolean differ = !ab.seen().equals(ab2.seen()) || !ba.seen().equals(ba2.seen());
            if (!unlike(ab, ab2, ba, ba2)) inOrder.put(k.name(), PostgresReset.sha(added(new TreeMap<>(ab.state()), none.state()) + "then\n" + added(new TreeMap<>(ba.state()), none.state())));
            String notReliable = unlike(ab, ab2, ba, ba2) ? "the same order gave different results without any overlap" : null;
            Reference right = new Reference(List.of(ab.state(), ba.state()), onlyA.state(), onlyB.state(), none.state());
            Reference rightAtFirst = new Reference(List.of(ab.first(), ba.first()), onlyA.first(), onlyB.first(), none.first());
            List<String> anyway = new ArrayList<>(Checker.brokenAnyway(right));
            boolean pageBroken = Stream.of(onlyA, onlyB, ab, ba).anyMatch(x -> x.page() != null && broken(x.page()));
            if (pageBroken) anyway.add("the next page can be opened");
            if (Stream.of(ab, ba).flatMap(x -> x.said().stream()).anyMatch(s -> s.status() == 0 || s.status() >= 500)) anyway.add("no server error");
            List<List<Said>> orders = List.of(List.of(onlyA.said().get(0), ab.said().get(0), ba.said().get(0)), List.of(onlyB.said().get(0), ab.said().get(1), ba.said().get(1)));
            int errors = 0;
            int silent = 0;
            int strange = 0;
            int look = 0;
            int friendly = 0;
            int saved = 0;
            Map<String, Integer> kinds = new TreeMap<>();

            Map<Bucket, Integer> buckets = new EnumMap<>(Bucket.class);
            Map<String, Integer> broken = new TreeMap<>();
            Map<String, Integer> impossible = new TreeMap<>();
            Map<String, Integer> together = new TreeMap<>();
            Map<String, Integer> repaired = new TreeMap<>();
            int apart = 0;
            int outcomesApart = 0;
            int outcomesFriendly = 0;
            int outcomesOdd = 0;
            int overlapped = 0;
            int done = 0;
            double most = Math.min(MOST_OFFSET_MS, Math.min(onlyA.said().get(0).ms(), onlyB.said().get(0).ms()) / 2);
            for (int i = 0; i < runs; i++) {
                from.reset();
                one.cookies(m.one());
                two.cookies(m.two());
                long lockedBefore = place.lockedLines();
                done++;
                Said[] s = overlap(m, random.nextBoolean(), (long) (random.nextDouble() * most * 1e6));
                Map<String, Reading> first = look();
                if (Math.max(s[0].from(), s[1].from()) >= Math.min(s[0].to(), s[1].to())) continue;
                overlapped++;
                boolean lockedLine = (answer(s[0], orders.get(0), false) != Answer.DONE || answer(s[1], orders.get(1), false) != Answer.DONE) && waited(lockedBefore);
                Answer[] is = {answer(s[0], orders.get(0), lockedLine), answer(s[1], orders.get(1), lockedLine)};
                Said page = nextPage(m);
                Map<String, Reading> end = page == null ? first : look();
                Judged j = Checker.judge(right, end, is[0], is[1]);
                Judged before = page == null ? j : Checker.judge(rightAtFirst, first, is[0], is[1]);
                if (j.right() && !before.right()) repaired.merge(quoted(before.rules().isEmpty() ? before.together() : before.rules()), 1, Integer::sum);
                boolean error = false;
                boolean talked = false;
                boolean odd = false;
                boolean oddPage = false;
                boolean kept = false;
                for (int x = 0; x < 2; x++) {
                    if (is[x] == Answer.ERROR) {
                        error = true;
                        talked |= s[x].status() > 0;
                    }
                    String seen = s[x].seen();
                    if (is[x] == Answer.LOCKED || is[x] == Answer.CONFLICT || is[x] == Answer.LIMITED || orders.get(x).stream().anyMatch(o -> o.seen().equals(seen))) continue;
                    odd = true;
                    oddPage |= is[x] != Answer.ERROR;
                    kept |= right.both().contains(end);
                    String outcome = s[x].outcome();
                    boolean known = orders.get(x).stream().anyMatch(o -> o.outcome().equals(outcome));
                    kinds.merge(status(s[x]) + (known ? ", another page" : s[x].place().isEmpty() ? "" : " to another page"), 1, Integer::sum);
                }
                if (page != null && broken(page) && !pageBroken) {
                    odd = true;
                    if (page.status() == 0 || page.status() >= 500) {
                        error = true;
                        talked |= page.status() > 0;
                    } else oddPage = true;
                    kinds.merge("the next page: " + status(page), 1, Integer::sum);
                }
                // one order must give the data and both answers; each may fit another order
                if (j.bucket() == Bucket.CONSISTENT && !odd && !explained(right, end, s, orders, Said::seen)) {
                    if (m.same()) friendly++; // such as both clicks of a double click, led to the one order
                    else {
                        odd = true;
                        kept = right.both().contains(end);
                        apart++;
                    }
                }
                if (j.bucket() == Bucket.CONSISTENT && !explained(right, end, s, orders, Said::outcome)) {
                    boolean usual = true;
                    for (int x = 0; x < 2; x++) {
                        String outcome = s[x].outcome();
                        usual &= orders.get(x).stream().anyMatch(o -> o.outcome().equals(outcome));
                    }
                    if (!usual) outcomesOdd++;
                    else if (m.same()) outcomesFriendly++;
                    else outcomesApart++;
                }
                if (error) errors++;
                if (error && !talked) silent++;
                if (odd) strange++;
                if (oddPage) look++;
                if (kept) saved++;
                buckets.merge(j.bucket(), 1, Integer::sum);
                for (String r : j.rules()) (j.broken().contains(r) ? broken : impossible).merge(r, 1, Integer::sum);
                if (!j.together().isEmpty()) together.merge(quoted(j.together()), 1, Integer::sum);
                if (overlapped < EARLY || notReliable != null) continue;
                if (Math.max(most(broken, impossible, together), Math.max(buckets.getOrDefault(Bucket.HALF_DONE, 0), Math.max(errors, outcomesApart))) >= SAME) break;
                if (!differ && apart >= SAME) { // an unknown page is no proof of a bug, so it ends nothing
                    // only the answers: they count when an order still answers the same each time
                    if (ab.seen().equals(alone(from, m, true, true, true).seen()) && ba.seen().equals(alone(from, m, true, true, false).seen())) break;
                    differ = true;
                }
            }
            Alone ab3 = alone(from, m, true, true, true);
            Alone ba3 = alone(from, m, true, true, false);
            differ |= !ab.seen().equals(ab3.seen()) || !ba.seen().equals(ba3.seen());
            if (notReliable == null && unlike(ab, ab3, ba, ba3)) {
                notReliable = "after the runs the app answered differently than before them, without any overlap: it remembers something outside its database";
            }
            if (apart > 0) kinds.put(APART, apart);
            return new Result(k.name(), k.why(), runs, done, overlapped, buckets, broken, impossible, together, repaired, anyway,
                    differ ? new Answers(errors, silent, outcomesApart + outcomesOdd, outcomesOdd, outcomesApart, outcomesFriendly, 0, few(outcomesApart, outcomesOdd), true)
                            : new Answers(errors, silent, strange, look, apart, friendly, saved, kinds, false), columns.notWatched(), notReliable, null);
        }
    }

    /** Does one of the two orders give this data and both of these answers? */
    private static boolean explained(Reference right, Map<String, Reading> end, Said[] s, List<List<Said>> orders, java.util.function.Function<Said, String> as) {
        for (int o = 0; o < 2; o++) { // in orders, the answer to the action alone comes first
            if (right.both().get(o).equals(end) && as.apply(orders.get(0).get(o + 1)).equals(as.apply(s[0])) && as.apply(orders.get(1).get(o + 1)).equals(as.apply(s[1]))) return true;
        }
        return false;
    }

    private static Result notCovered(Check k, String why) {
        return notCovered(k, why, Set.of());
    }

    private static Result notCovered(Check k, String why, Set<String> notWatched) {
        return new Result(k.name(), k.why(), 0, 0, 0, Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), List.of(), Answers.NONE, notWatched, null, why);
    }

    private static Map<String, Integer> few(int apart, int odd) {
        Map<String, Integer> out = new TreeMap<>();
        if (apart > 0) out.put(APART, apart);
        if (odd > 0) out.put("another status or address", odd);
        return out;
    }

    @SafeVarargs
    private static int most(Map<String, Integer>... counted) {
        return Stream.of(counted).flatMap(c -> c.values().stream()).mapToInt(Integer::intValue).max().orElse(0);
    }

    private static String quoted(List<String> rules) {
        return "\"" + String.join("\", \"", rules) + "\"";
    }

    private static boolean unlike(Alone ab, Alone ab2, Alone ba, Alone ba2) {
        return !ab.state().equals(ab2.state()) || !ba.state().equals(ba2.state()) || !ab.first().equals(ab2.first()) || !ba.first().equals(ba2.first()) || !ab.outcomes().equals(ab2.outcomes()) || !ba.outcomes().equals(ba2.outcomes());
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
    private Answer answer(Said s, List<Said> orders, boolean lockedLine) {
        if (s.limited()) return Answer.LIMITED;
        if (s.outcome().equals(orders.get(0).outcome())) return Answer.DONE;
        if (s.locked() || lockedLine) return place.refusal();
        boolean usual = orders.stream().anyMatch(o -> o.outcome().equals(s.outcome())); // an error without overlap too is an ordinary bug
        return !usual && (s.status() == 0 || s.status() >= 500) ? Answer.ERROR : Answer.DECLINED;
    }

    private Said[] overlap(Moment m, boolean aFirst, long offset) throws InterruptedException {
        CyclicBarrier go = new CyclicBarrier(2);
        Future<Said> a = both.submit(() -> after(go, aFirst ? 0 : offset, one, m.a()));
        Future<Said> b = both.submit(() -> after(go, aFirst ? offset : 0, m.same() ? one : two, m.b()));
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
