package com.proofix.agent.budget;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * The per-chat test budget, enforced in code: at most {@link #MAX_TESTS} load tests and
 * {@link #MAX_TIME} of testing. Time is measured with the injected clock (tests use a fake one;
 * nothing ever waits on it). A declined test costs nothing.
 */
public final class Budget {

    public static final int MAX_TESTS = com.proofix.agent.Thresholds.MAX_TESTS_PER_CHAT;
    public static final Duration MAX_TIME = com.proofix.agent.Thresholds.MAX_TEST_TIME_PER_CHAT;

    private final int maxTests;
    private final Duration maxTime;
    private final Clock clock;
    private int testsUsed;
    private Duration timeUsed;
    private Instant testStartedAt;

    public Budget(Clock clock) {
        this(clock, 0, Duration.ZERO);
    }

    /** A resumed chat keeps what it already used. */
    public Budget(Clock clock, int testsUsed, Duration timeUsed) {
        this(clock, testsUsed, timeUsed, MAX_TESTS, MAX_TIME);
    }

    /** Work with its own limits, such as opening many pages; a chat's limits are the constants. */
    public static Budget of(Clock clock, int tests, Duration time) {
        return new Budget(clock, 0, Duration.ZERO, tests, time);
    }

    private Budget(Clock clock, int testsUsed, Duration timeUsed, int maxTests, Duration maxTime) {
        this.maxTests = maxTests;
        this.maxTime = maxTime;
        this.clock = clock;
        this.testsUsed = Math.max(0, testsUsed);
        this.timeUsed = timeUsed.isNegative() ? Duration.ZERO : timeUsed;
    }

    public synchronized int testsUsed() {
        return testsUsed;
    }

    public synchronized Duration timeUsed() {
        return timeUsed.plus(runningFor());
    }

    public synchronized int testsLeft() {
        return Math.max(0, maxTests - testsUsed);
    }

    public synchronized Duration timeLeft() {
        Duration left = maxTime.minus(timeUsed());
        return left.isNegative() ? Duration.ZERO : left;
    }

    public synchronized boolean exhausted() {
        return testsLeft() == 0 || timeLeft().isZero();
    }

    /** Why a test estimated to take {@code estimate} may not start, or null when it fits. */
    public synchronized String refusal(Duration estimate) {
        if (testsLeft() == 0) return "the budget of " + maxTests + " load tests per chat is used up";
        if (timeLeft().isZero()) return "the budget of " + maxTime.toMinutes() + " minutes of testing per chat is used up";
        if (estimate.compareTo(timeLeft()) > 0) {
            return "this test would take about " + seconds(estimate) + " s but only " + seconds(timeLeft())
                    + " s of the " + maxTime.toMinutes() + "-minute testing budget are left";
        }
        return null;
    }

    /**
     * Why {@code tests} load tests, estimated to take {@code estimate} together, may not start, or null when
     * they fit (a fix proof runs two).
     */
    public synchronized String refusal(int tests, Duration estimate) {
        if (tests > 1 && testsLeft() > 0 && testsLeft() < tests) {
            return "this needs " + tests + " load tests but only " + testsLeft() + " of the " + maxTests
                    + " tests per chat " + (testsLeft() == 1 ? "is" : "are") + " left";
        }
        return refusal(estimate);
    }

    /** Counts the test and starts its clock. */
    public synchronized void start() {
        if (testStartedAt != null) throw new IllegalStateException("a test is already running");
        testsUsed++;
        testStartedAt = clock.instant();
    }

    /** True when {@code next} more testing still fits in the time budget (checked before each level). */
    public synchronized boolean fits(Duration next) {
        return timeUsed().plus(next).compareTo(maxTime) <= 0;
    }

    /** Stops the running test's clock and adds its time. */
    public synchronized void finish() {
        timeUsed = timeUsed.plus(runningFor());
        testStartedAt = null;
    }

    private Duration runningFor() {
        if (testStartedAt == null) return Duration.ZERO;
        Duration d = Duration.between(testStartedAt, clock.instant());
        return d.isNegative() ? Duration.ZERO : d;
    }

    static long seconds(Duration d) {
        return (d.toMillis() + 999) / 1000;
    }
}
