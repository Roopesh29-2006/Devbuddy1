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
 * the slowest 5% is more than {@value #P95_FACTOR}x the first level's, or throughput rose less than
 * {@value #MIN_GAIN} while the sent rate rose at least {@value #MIN_RATE_RISE}, or more than
 * {@value #ERROR_SHARE} of the answers were errors.
 */
public final class RateStepUp {
    private RateStepUp() {}

    public static final double P95_FACTOR = 2.0;
    public static final double MIN_GAIN = 0.10;
    public static final double MIN_RATE_RISE = 0.50;
    public static final double ERROR_SHARE = 0.01;
    /** A level counts as having reached the target rate when it sent at least this share of it. */
    public static final double REACHED_SHARE = 0.95;
    public static final Duration DEFAULT_WARMUP = Duration.ofSeconds(10);

    public record Plan(int startRate, int targetRate, int maxRate, Duration perLevel, Duration maxTotal, Duration warmup) {}

    /** {@code index} into the levels. */
    public record Knee(int index, double rate, String reason) {}

    /**
     * {@code stoppedBecause}: why no further level ran (plain words). {@code targetMeasured}: a level at the target
     * rate ran and sent at least {@value #REACHED_SHARE} of it without being limited by the test machine.
     * {@code notRun}: the planned rates that were not run.
     */
    public record Outcome(List<RateLoadGenerator.LevelResult> levels, Knee knee, String stoppedBecause, boolean targetMeasured,
                          List<Integer> notRun, Duration took) {}

    public interface Listener {
        default void levelStarts(int index, double rate, Duration duration) {}

        default void second(double rate, long elapsedMillis, long answered, long errors, double p95Ms) {}

        default void levelDone(int index, RateLoadGenerator.LevelResult r) {}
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
            if (l.health().limited() && !l.collapsed()) continue;
            List<String> why = new ArrayList<>();
            if (base == null) {
                base = l;
            } else if (l.p95Nanos() > P95_FACTOR * base.p95Nanos()) {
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
            if (l.health().limited() && l.collapsed() && why.isEmpty()) {
                why.add(String.format(Locale.ROOT, "only %.0f of %.0f requests per second were answered in time", l.throughput(), l.sentRate()));
            }
            if (!why.isEmpty()) {
                String text = String.join(" and ", why);
                if (l.health().limited()) text += " (the test machine was also sending late, so this level's latencies are less exact)";
                return new Knee(i, l.offeredRate(), text);
            }
            prev = l;
        }
        return null;
    }

    /** Total time a level costs: its duration plus the drain allowance. */
    static Duration cost(Duration perLevel) {
        return perLevel.plus(Duration.ofSeconds(2));
    }

    public static Outcome run(RateLoadGenerator gen, List<RateLoadGenerator.Page> pages, Plan plan, RateLoadGenerator.Caps caps,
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
            if (knee == null && k != null) knee = k;
            if (r.stopReason() != null) {
                stopped = "the stop rule: " + r.stopReason();
                i++;
                break;
            }
            boolean atTarget = rate >= plan.targetRate() || i == ladder.size() - 1;
            if (rate >= plan.targetRate() && (!r.health().limited() || r.collapsed()) && r.sentRate() >= REACHED_SHARE * rate) reached = true;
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
        return new Outcome(List.copyOf(levels), knee, stopped, reached, List.copyOf(notRun),
                Duration.ofNanos(System.nanoTime() - t0));
    }

    static String ms(long nanos) {
        double m = nanos / 1e6;
        return m >= 100 ? String.format(Locale.ROOT, "%.0f ms", m) : String.format(Locale.ROOT, "%.1f ms", m);
    }
}
