package com.proofix.runner.angio;

import java.util.function.LongFunction;

/**
 * When a rise of the slowest 5% (p95) counts as the app breaking, for the step-up test ({@link StepUp}) and the rate
 * test ({@link RateStepUp}) alike: more than {@value #FACTOR}x the first level's <b>and</b> at least
 * {@value #MIN_RISE_MS} ms above it. Without the second part a very fast page "breaks" when 16 ms becomes 38 ms.
 * From a first level of {@value #MIN_RISE_MS} ms on, only the factor matters.
 *
 * <p>A smaller rise is not hidden: it is reported as "got slower", never as a breaking point.
 */
public final class Slowdown {
    private Slowdown() {}

    public static final double FACTOR = 2.0;
    /** Chosen, not derived: above the rises seen on fast pages that were fine (14 and 22 ms), below what people notice (about 100 ms). */
    public static final long MIN_RISE_MS = 50;
    /** A rise below this is timer noise and not worth a note. */
    public static final long NOTE_MIN_RISE_MS = 10;

    /** The slowest 5% rose enough to be a breaking point. */
    public static boolean breaks(long firstP95Nanos, long p95Nanos) {
        return p95Nanos > FACTOR * firstP95Nanos && p95Nanos - firstP95Nanos >= MIN_RISE_MS * 1_000_000L;
    }

    /** More than {@value #FACTOR}x the first level's, but too small a rise to be a breaking point. */
    public static boolean onlySlower(long firstP95Nanos, long p95Nanos) {
        return p95Nanos > FACTOR * firstP95Nanos && !breaks(firstP95Nanos, p95Nanos)
                && p95Nanos - firstP95Nanos >= NOTE_MIN_RISE_MS * 1_000_000L;
    }

    /** {@code at}: the level in words, e.g. "5 users". */
    static String note(String at, long firstP95Nanos, long p95Nanos, LongFunction<String> time) {
        return "Got slower at " + at + " (slowest 5% went from " + time.apply(firstP95Nanos) + " to " + time.apply(p95Nanos)
                + ") but still fast: not a breaking point.";
    }
}
