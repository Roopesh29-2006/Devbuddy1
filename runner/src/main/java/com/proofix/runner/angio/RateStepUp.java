package com.proofix.runner.angio;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * A rate step-up: levels are request rates (per second) that double from {@code startRate}, with the target rate
 * itself as a level, never above the rate cap. It stops when the target rate was measured, when the knee was found
 * and one level past it was measured, when a level hit the error stop rule, or before a level that would not fit
 * in the total time cap. A short warm-up at the start rate runs first and is not counted.
 *
 * <p><b>Knee</b> (the first level where the app stops keeping up; levels limited by the test machine never count):
 * the slowest 5% rose too much over the first level's ({@link Slowdown#breaks}), or throughput rose less than
 * {@value #MIN_GAIN} while the sent rate rose at least {@value #MIN_RATE_RISE}, or more than
 * {@value #ERROR_SHARE} of the answers were errors.
 *
 * <p><b>A busy test machine never makes a breaking point.</b> A level that looks like failing counts as the app's
 * only when the generator kept up (not {@link RateLoadGenerator.Health#limited() limited}) and its failures are on
 * the app's side (5xx, timeouts after sending) rather than this machine's (connections refused, reset, out of
 * ports). Otherwise the test machine was overloaded and the run is inconclusive. A level that looks like the
 * breaking point is re-run once after a cool-down; if the two runs differ by more than {@value #RECHECK_DIFF} in
 * the slowest 5% or the error share, the run is inconclusive too ({@link Recheck}).
 */
public final class RateStepUp {
    private RateStepUp() {}

    public static final double MIN_GAIN = 0.10;
    public static final double MIN_RATE_RISE = 0.50;
    public static final double ERROR_SHARE = 0.01;
    /** A level counts as having reached the target rate when it sent at least this share of it. */
    public static final double REACHED_SHARE = 0.95;
    public static final Duration DEFAULT_WARMUP = Duration.ofSeconds(10);
    /** Two runs of a level disagree when the slowest 5% or the error share differ by more than this share. */
    public static final double RECHECK_DIFF = 0.30;
    /** Slowest-5% differences below this are timer noise, not disagreement. */
    public static final double RECHECK_NOISE_MS = 10;
    public static final Duration DEFAULT_COOL_DOWN = Duration.ofSeconds(10);

    /** After the target is met with no breaking point, levels go on up to this many times the target (within the caps). */
    public static final double DEFAULT_HEADROOM = 2.0;

    /**
     * {@code coolDown}: the pause before a level is re-run. {@code headroom}: how far past the target to step once it is
     * met with no breaking point (a multiple of the target; 1 or less: not at all).
     */
    public record Plan(int startRate, int targetRate, int maxRate, Duration perLevel, Duration maxTotal, Duration warmup,
                       Duration coolDown, double headroom) {
        public Plan(int startRate, int targetRate, int maxRate, Duration perLevel, Duration maxTotal, Duration warmup) {
            this(startRate, targetRate, maxRate, perLevel, maxTotal, warmup, DEFAULT_COOL_DOWN, DEFAULT_HEADROOM);
        }

        public Plan(int startRate, int targetRate, int maxRate, Duration perLevel, Duration maxTotal, Duration warmup, Duration coolDown) {
            this(startRate, targetRate, maxRate, perLevel, maxTotal, warmup, coolDown, DEFAULT_HEADROOM);
        }
    }

    /** The headroom rates past the target: 1.5x and {@code factor}x, within {@code cap}, each above the last. */
    public static List<Integer> headroomRates(int target, double factor, int cap) {
        List<Integer> out = new ArrayList<>();
        if (factor <= 1) return out;
        for (double f : new double[] {Math.min(1.5, factor), factor}) {
            int x = (int) Math.min(cap, Math.round(target * f));
            if (x > target && (out.isEmpty() || x > out.get(out.size() - 1))) out.add(x);
        }
        return out;
    }

    public enum HeadroomKind { FINE, SLOWS, MACHINE, NOT_RUN }

    /**
     * What happened past the target: {@code fromIndex} is the first headroom level in the levels (MEASURED like the
     * rest); {@code rate} the last rate it was still fine at (FINE), started slowing at (SLOWS), or the machine
     * limited (MACHINE); {@code text} in plain words.
     */
    public record Headroom(int fromIndex, HeadroomKind kind, double rate, String text) {}

    /** {@code index} into the levels. */
    public record Knee(int index, double rate, String reason) {}

    /**
     * The re-run of the level that looked like the breaking point. {@code again}: the re-run (null when it did not fit
     * in the time cap). {@code confirmed}: both runs were the app's and agree. {@code machine}: the test machine was
     * overloaded in either run. {@code why}: plain words, with both runs' numbers.
     */
    public record Recheck(int index, double rate, RateLoadGenerator.LevelResult again, boolean confirmed, boolean machine, String why) {}

    /**
     * {@code stoppedBecause}: why no further level ran (plain words). {@code targetMeasured}: a level at the target
     * rate ran and sent at least {@value #REACHED_SHARE} of it without being limited by the test machine.
     * {@code notRun}: the planned rates that were not run. {@code recheck}: null when no level looked like the
     * breaking point.
     */
    public record Outcome(List<RateLoadGenerator.LevelResult> levels, Knee knee, String stoppedBecause, boolean targetMeasured,
                          List<Integer> notRun, Duration took, Recheck recheck, Headroom headroom) {
        public Outcome(List<RateLoadGenerator.LevelResult> levels, Knee knee, String stoppedBecause, boolean targetMeasured,
                       List<Integer> notRun, Duration took) {
            this(levels, knee, stoppedBecause, targetMeasured, notRun, took, null, null);
        }

        public Outcome(List<RateLoadGenerator.LevelResult> levels, Knee knee, String stoppedBecause, boolean targetMeasured,
                       List<Integer> notRun, Duration took, Recheck recheck) {
            this(levels, knee, stoppedBecause, targetMeasured, notRun, took, recheck, null);
        }

        /** Whether level {@code i} is a headroom level (past the target). */
        public boolean isHeadroom(int i) {
            return headroom != null && headroom.kind() != HeadroomKind.NOT_RUN && i >= headroom.fromIndex();
        }

        /** Neither a yes nor a no can be given: the test machine was overloaded, or a re-run did not confirm the breaking point. */
        public boolean inconclusive() {
            return recheck != null && !recheck.confirmed();
        }
    }

    public interface Listener {
        default void levelStarts(int index, double rate, Duration duration) {}

        default void second(double rate, long elapsedMillis, long answered, long errors, double p95Ms) {}

        default void levelDone(int index, RateLoadGenerator.LevelResult r) {}

        default void rechecking(int index, double rate, Duration coolDown) {}

        default void recheckDone(int index, RateLoadGenerator.LevelResult r) {}

        default void headroomStarts(int targetRate, int upTo) {}
    }

    /** One level's run; the real one is {@link RateLoadGenerator#run}, tests script it. */
    public interface Sender {
        RateLoadGenerator.LevelResult run(List<RateLoadGenerator.Page> pages, RateLoadGenerator.LevelSpec spec,
                                          RateLoadGenerator.Caps caps, RateLoadGenerator.Progress progress) throws AngioException;
    }

    /** The level looks like the app failing: it fell over, more than {@value #ERROR_SHARE} failed, or the stop rule ended it. */
    public static boolean looksFailing(RateLoadGenerator.LevelResult l) {
        return l.collapsed() || l.errorShare() > ERROR_SHARE || l.stopReason() != null;
    }

    /** Why this machine, not the app, may explain the level (null: the generator kept up and the app's side failed). */
    public static String machineWhy(RateLoadGenerator.LevelResult l) {
        if (l.health().limited()) return l.health().why();
        long machine = l.machineSideErrors();
        if (machine > 0 && machine >= l.serverSideErrors()) {
            return machine + " requests failed to connect on this machine (refused, reset or out of ports), against "
                    + l.serverSideErrors() + " failures on the app's side";
        }
        return null;
    }

    /** A failing-looking level that this machine may explain: inconclusive, never the app's breaking point. */
    public static String machineOverloaded(RateLoadGenerator.LevelResult l) {
        String why = looksFailing(l) ? machineWhy(l) : null;
        return why == null ? null : "the test machine was overloaded (" + why + ")";
    }

    /** The two runs' differences above {@value #RECHECK_DIFF} (null: they agree). */
    static String disagreement(RateLoadGenerator.LevelResult a, RateLoadGenerator.LevelResult b) {
        List<String> d = new ArrayList<>();
        double pa = a.p95Nanos() / 1e6;
        double pb = b.p95Nanos() / 1e6;
        if (Math.abs(pa - pb) >= RECHECK_NOISE_MS && apart(pa, pb)) d.add("the slowest 5% took " + ms(a.p95Nanos()) + " then " + ms(b.p95Nanos()));
        if (Math.max(a.errorShare(), b.errorShare()) > ERROR_SHARE && apart(a.errorShare(), b.errorShare())) {
            d.add(String.format(Locale.ROOT, "errors were %.1f%% then %.1f%%", 100 * a.errorShare(), 100 * b.errorShare()));
        }
        return d.isEmpty() ? null : String.join(" and ", d);
    }

    static boolean apart(double x, double y) {
        double m = Math.max(Math.abs(x), Math.abs(y));
        return m > 0 && Math.abs(x - y) / m > RECHECK_DIFF;
    }

    static String both(RateLoadGenerator.LevelResult a, RateLoadGenerator.LevelResult b) {
        return String.format(Locale.ROOT, "the slowest 5%% took %s then %s, errors %.1f%% then %.1f%%",
                ms(a.p95Nanos()), ms(b.p95Nanos()), 100 * a.errorShare(), 100 * b.errorShare());
    }

    /** Judges a level and its re-run. */
    public static Recheck recheck(int index, double rate, RateLoadGenerator.LevelResult first, RateLoadGenerator.LevelResult again) {
        String m1 = machineWhy(first);
        String m2 = machineWhy(again);
        if (m1 != null || m2 != null) {
            List<String> w = new ArrayList<>();
            if (m1 != null) w.add("first run: " + m1);
            if (m2 != null) w.add("re-run: " + m2);
            return new Recheck(index, rate, again, false, true, "the test machine was overloaded (" + String.join("; ", w) + "); "
                    + both(first, again));
        }
        String d = disagreement(first, again);
        if (d != null) return new Recheck(index, rate, again, false, false, "two runs of this level disagree by more than "
                + Math.round(RECHECK_DIFF * 100) + "%: " + d);
        return new Recheck(index, rate, again, true, false, "a re-run after a cool-down agreed: " + both(first, again));
    }

    /** The planned rates: start, doubling, with the target rate (capped) as a level and as the last one. */
    public static List<Integer> ladder(int start, int target, int maxRate) {
        int goal = Math.min(target, maxRate);
        List<Integer> out = new ArrayList<>();
        int r = Math.max(1, Math.min(start, goal));
        while (r < goal) {
            out.add(r);
            r = r * 2;
        }
        out.add(goal);
        return out;
    }

    public static Knee knee(List<RateLoadGenerator.LevelResult> levels) {
        RateLoadGenerator.LevelResult base = null;
        RateLoadGenerator.LevelResult prev = null;
        for (int i = 0; i < levels.size(); i++) {
            RateLoadGenerator.LevelResult l = levels.get(i);
            if (l.health().limited() || machineWhy(l) != null) continue;
            List<String> why = new ArrayList<>();
            if (base == null) {
                base = l;
            } else if (Slowdown.breaks(base.p95Nanos(), l.p95Nanos())) {
                why.add("the slowest 5% went from " + ms(base.p95Nanos()) + " to " + ms(l.p95Nanos()));
            }
            if (prev != null && l.sentRate() >= (1 + MIN_RATE_RISE) * prev.sentRate()
                    && l.throughput() < (1 + MIN_GAIN) * prev.throughput()) {
                why.add(String.format(Locale.ROOT, "throughput stopped rising (%.0f/s to %.0f/s while %.0f/s were sent)",
                        prev.throughput(), l.throughput(), l.sentRate()));
            }
            if (l.errorShare() > ERROR_SHARE) {
                why.add(String.format(Locale.ROOT, "errors reached %.1f%% of answers", 100 * l.errorShare()));
            }
            if (l.collapsed() && why.isEmpty()) {
                why.add(String.format(Locale.ROOT, "only %.0f of %.0f requests per second were answered in time", l.throughput(), l.sentRate()));
            }
            if (!why.isEmpty()) return new Knee(i, l.offeredRate(), String.join(" and ", why));
            prev = l;
        }
        return null;
    }

    /**
     * The note for an app whose slowest 5% rose, but too little for a knee ({@link Slowdown#onlySlower}), at the slowest
     * such level. Null when there is none, or when there is a knee. Levels limited by the test machine never count.
     */
    public static String gotSlower(List<RateLoadGenerator.LevelResult> levels) {
        if (knee(levels) != null) return null;
        RateLoadGenerator.LevelResult base = null;
        RateLoadGenerator.LevelResult worst = null;
        for (RateLoadGenerator.LevelResult l : levels) {
            if (machineWhy(l) != null) continue;
            if (base == null) {
                base = l;
            } else if (Slowdown.onlySlower(base.p95Nanos(), l.p95Nanos()) && (worst == null || l.p95Nanos() > worst.p95Nanos())) {
                worst = l;
            }
        }
        return worst == null ? null : Slowdown.note(String.format(Locale.ROOT, "%,.0f requests per second", worst.offeredRate()),
                base.p95Nanos(), worst.p95Nanos(), RateStepUp::ms);
    }

    /** Total time a level costs: its duration plus the drain allowance. */
    static Duration cost(Duration perLevel) {
        return perLevel.plus(Duration.ofSeconds(2));
    }

    public static Outcome run(RateLoadGenerator gen, List<RateLoadGenerator.Page> pages, Plan plan, RateLoadGenerator.Caps caps,
                              Listener listener) throws AngioException {
        return run((Sender) gen::run, pages, plan, caps, listener);
    }

    public static Outcome run(Sender gen, List<RateLoadGenerator.Page> pages, Plan plan, RateLoadGenerator.Caps caps,
                              Listener listener) throws AngioException {
        Listener l = listener == null ? new Listener() {} : listener;
        long t0 = System.nanoTime();
        List<Integer> ladder = ladder(plan.startRate(), plan.targetRate(), Math.min(plan.maxRate(), caps.maxRate()));
        Duration used = Duration.ZERO;
        if (!plan.warmup().isZero()) {
            gen.run(pages, new RateLoadGenerator.LevelSpec(ladder.get(0), plan.warmup()), caps, null);
            used = used.plus(plan.warmup());
        }
        List<RateLoadGenerator.LevelResult> levels = new ArrayList<>();
        Knee knee = null;
        Recheck recheck = null;
        String stopped = null;
        boolean reached = false;
        int i = 0;
        for (; i < ladder.size(); i++) {
            int rate = ladder.get(i);
            if (used.plus(cost(plan.perLevel())).compareTo(plan.maxTotal()) > 0) {
                stopped = "the next level would pass the time cap of " + plan.maxTotal().toMinutes() + " minutes";
                break;
            }
            l.levelStarts(i, rate, plan.perLevel());
            RateLoadGenerator.LevelResult r = gen.run(pages, new RateLoadGenerator.LevelSpec(rate, plan.perLevel()), caps, l::second);
            used = used.plus(cost(plan.perLevel()));
            levels.add(r);
            l.levelDone(i, r);
            Knee k = knee(levels);
            String machine = machineOverloaded(r);
            if (recheck == null && (knee == null && k != null || machine != null)) {
                // looks like the breaking point: run it once more before believing it
                Duration need = plan.coolDown().plus(cost(plan.perLevel()));
                if (used.plus(need).compareTo(plan.maxTotal()) > 0) {
                    recheck = new Recheck(i, rate, null, false, machine != null, (machine != null ? machine + "; " : "")
                            + "no time was left within the time cap to re-run this level and confirm it");
                } else {
                    l.rechecking(i, rate, plan.coolDown());
                    pause(plan.coolDown());
                    RateLoadGenerator.LevelResult again = gen.run(pages, new RateLoadGenerator.LevelSpec(rate, plan.perLevel()), caps, null);
                    used = used.plus(need);
                    l.recheckDone(i, again);
                    recheck = recheck(i, rate, r, again);
                }
                if (!recheck.confirmed()) {
                    stopped = recheck.machine() ? "the test machine was overloaded, so this level is inconclusive"
                            : "a re-run did not confirm the breaking point, so this level is inconclusive";
                    i++;
                    break;
                }
            }
            if (knee == null && k != null) knee = k;
            if (r.stopReason() != null) {
                stopped = "the stop rule: " + r.stopReason();
                i++;
                break;
            }
            boolean atTarget = rate >= plan.targetRate() || i == ladder.size() - 1;
            if (rate >= plan.targetRate() && !r.health().limited() && machine == null && r.sentRate() >= REACHED_SHARE * rate) reached = true;
            if (atTarget) {
                stopped = rate >= plan.targetRate() ? "the target rate was run"
                        : "the rate cap of " + Math.min(plan.maxRate(), caps.maxRate()) + " per second was reached";
                i++;
                break;
            }
            if (knee != null && levels.size() - 1 > knee.index()) {
                stopped = "the breaking point was found and one level past it was measured";
                i++;
                break;
            }
        }
        List<Integer> notRun = new ArrayList<>(ladder.subList(Math.min(i, ladder.size()), ladder.size()));
        Headroom headroom = null;
        if (reached && knee == null && (recheck == null || recheck.confirmed()) && plan.headroom() > 1) {
            int cap = Math.min(plan.maxRate(), caps.maxRate());
            List<Integer> rates = headroomRates(plan.targetRate(), plan.headroom(), cap);
            int from = levels.size();
            if (rates.isEmpty()) {
                headroom = new Headroom(from, HeadroomKind.NOT_RUN, plan.targetRate(), String.format(Locale.ROOT,
                        "not measured: the rate cap of %,d per second leaves no room above the target (load.maxRequestsPerSecond)", cap));
            } else {
                l.headroomStarts(plan.targetRate(), rates.get(rates.size() - 1));
                double fineAt = -1;
                for (int rate : rates) {
                    if (used.plus(cost(plan.perLevel())).compareTo(plan.maxTotal()) > 0) {
                        headroom = fineAt > 0
                                ? new Headroom(from, HeadroomKind.FINE, fineAt, String.format(Locale.ROOT,
                                "still fine at %,.0f requests per second (%.1fx the target); the time cap left no room to go higher", fineAt, fineAt / plan.targetRate()))
                                : new Headroom(from, HeadroomKind.NOT_RUN, plan.targetRate(), "not measured: the time cap left no room past the target");
                        break;
                    }
                    int idx = levels.size();
                    l.levelStarts(idx, rate, plan.perLevel());
                    RateLoadGenerator.LevelResult r = gen.run(pages, new RateLoadGenerator.LevelSpec(rate, plan.perLevel()), caps, l::second);
                    used = used.plus(cost(plan.perLevel()));
                    levels.add(r);
                    l.levelDone(idx, r);
                    String machine = r.health().limited() ? r.health().why() : machineOverloaded(r);
                    if (machine != null) {
                        headroom = new Headroom(from, HeadroomKind.MACHINE, rate, String.format(Locale.ROOT,
                                "not measured above %,.0f requests per second: at %,d per second the test machine could not keep up (%s); "
                                        + "remote mode (the app on another machine) gives better numbers",
                                fineAt > 0 ? fineAt : plan.targetRate(), rate, machine));
                        break;
                    }
                    Knee k = knee(levels);
                    if (k != null) {
                        headroom = new Headroom(from, HeadroomKind.SLOWS, rate, String.format(Locale.ROOT,
                                "starts slowing at %,d requests per second (%.1fx the target): %s", rate, (double) rate / plan.targetRate(), k.reason()));
                        break;
                    }
                    fineAt = rate;
                }
                if (headroom == null) {
                    boolean capped = fineAt < Math.round(plan.targetRate() * plan.headroom());
                    headroom = new Headroom(from, HeadroomKind.FINE, fineAt, String.format(Locale.ROOT,
                            "still fine at %,.0f requests per second (%.1fx the target)%s", fineAt, fineAt / plan.targetRate(),
                            capped ? String.format(Locale.ROOT, "; the rate cap of %,d per second stopped it there", cap) : ""));
                }
            }
        }
        return new Outcome(List.copyOf(levels), knee, stopped, reached, List.copyOf(notRun),
                Duration.ofNanos(System.nanoTime() - t0), recheck, headroom);
    }

    private static void pause(Duration d) throws AngioException {
        if (d.isZero() || d.isNegative()) return;
        try {
            Thread.sleep(d.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AngioException("the test was interrupted");
        }
    }

    static String ms(long nanos) {
        double m = nanos / 1e6;
        return m >= 100 ? String.format(Locale.ROOT, "%.0f ms", m) : String.format(Locale.ROOT, "%.1f ms", m);
    }
}
