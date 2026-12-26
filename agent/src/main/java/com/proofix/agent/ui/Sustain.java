package com.proofix.agent.ui;

import com.proofix.runner.angio.AngioException;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * "Can this app sustain 10,000 users?", answered by measuring only: warm the app up until it stops getting faster, send
 * the traffic those users make at a fixed rate (a slow app can't lower it), and measure twice. Can, can't, or not known;
 * two measurements that disagree are never made into an answer.
 */
final class Sustain {

    enum Answer { CAN, CANNOT, NOT_KNOWN }

    /** One measured rate; {@code worst}: the main kind of failure or null; {@code cpu}: the whole computer's, 0 to 1, below 0 unknown. */
    record Step(double rate, double answered, double p95Ms, double errorShare, String worst, boolean testLimited, double cpu) {}

    record Warm(double rps, double errorShare) {}

    /** Sends the traffic; tests script it. */
    interface Load {
        /** Some seconds of users who never wait: only to warm up. */
        Warm warm() throws AngioException;

        Step at(double rate, Duration time) throws AngioException;

        void rest();
    }

    /** {@code safeRate}: the highest rate that went well, 0: none did. {@code firstRps} and {@code warmRps}: how much warming up mattered. */
    record Result(Answer answer, String headline, String reason, List<Step> steps, double safeRate, double firstRps, double warmRps) {}

    static final double MAX_RATE = 5_000;
    static final double LEAST_RATE = 5;
    static final Duration SHORT = Duration.ofSeconds(8);
    static final Duration LONG = Duration.ofSeconds(15);
    static final double FAILED = 0.01;
    private static final double KEPT_UP = 0.9;
    private static final int WARM_ROUNDS = 15;
    private static final int STEADY_ROUNDS = 4;
    private static final int PASSES = 2;
    private static final double STILL_FASTER = 1.1;
    private static final double FULL = 0.95;

    private final Load load;
    private final int targetMs;
    private final List<Step> steps = new ArrayList<>();
    private double first;
    private double best;

    Sustain(Load load, int targetMs) {
        this.load = load;
        this.targetMs = targetMs;
    }

    static double rateFor(long users) {
        return Math.max(LEAST_RATE, (double) users / Capacity.SECONDS_BETWEEN_CLICKS);
    }

    static long usersFor(double rate) {
        return Math.round(rate * Capacity.SECONDS_BETWEEN_CLICKS);
    }

    /** {@code instead}: how to start the app for production when it runs in development mode, else null. */
    Result run(long users, String instead) throws AngioException {
        String who = number(users) + (users == 1 ? " user" : " users");
        double errors = warmUp(WARM_ROUNDS);
        if (errors > 0.5) {
            return new Result(Answer.NOT_KNOWN, "NOT KNOWN whether it sustains " + who + ".", "Most requests to this page failed before the test began. Open the page yourself first, or choose another one.",
                    List.of(), 0, first, best);
        }
        double need = rateFor(users);
        double top = Math.min(need, MAX_RATE);
        double good = 0;
        boolean differ = false;
        Step worst = null;
        for (int pass = 0; pass < PASSES; pass++) {
            double bad = 0;
            for (double rate : top >= 40 ? List.of(top / 4, top / 2, top) : List.of(top)) {
                if (rate <= good) continue;
                boolean last = rate == top;
                Step one = step(rate, last ? LONG : SHORT);
                if (ok(one) && !last) {
                    good = rate;
                    continue;
                }
                if (!ok(one)) recover();
                Step two = step(rate, last ? LONG : SHORT);
                worst = ok(two) ? one : two;
                if (ok(two) && (!last || ok(one))) good = rate;
                else if (ok(one) || ok(two)) differ = true;
                else bad = rate;
                if (differ || bad > 0) break;
            }
            if (differ || bad == 0) break;
            double failed = bad;
            for (int i = 0; i < 2 && bad - good > LEAST_RATE; i++) { // roughly where it ends
                recover();
                double middle = (good + bad) / 2;
                if (ok(step(middle, SHORT))) good = middle;
                else bad = middle;
            }
            recover();
            if (!ok(step(failed, SHORT))) break; // it still fails: this is its limit, not a slow beginning
            if (failed < top) good = failed;
            differ = pass == PASSES - 1;
        }
        Step end = steps.get(steps.size() - 1);
        String needs = who + " make about " + number(Math.max(1, (double) users / Capacity.SECONDS_BETWEEN_CLICKS)) + (users < 2 * Capacity.SECONDS_BETWEEN_CLICKS ? " request" : " requests") + " per second"
                + (users < LEAST_RATE * Capacity.SECONDS_BETWEEN_CLICKS ? "; DevBuddy sent " + number(LEAST_RATE) + "." : ".");
        if (good >= need) {
            Step before = steps.get(steps.size() - 2);
            double slowest = Math.max(end.p95Ms(), before.p95Ms());
            double cpu = Math.max(end.cpu(), before.cpu());
            boolean full = cpu >= FULL;
            boolean edge = full || slowest > targetMs / 2.0;
            return result(Answer.CAN, "CAN SUSTAIN " + who + (edge ? ", but only just" : "") + ", for this page on this computer.", needs
                    + " It answered them twice in a row: the slowest 5% took " + ms(slowest) + " (your target is " + number(targetMs) + " ms)."
                    + (!edge ? "" : full ? " The computer's processor was " + Math.round(cpu * 100) + "% busy, so there is no room for a busier moment." : " That is close to your target, so there is little room for a busier moment."),
                    good, first, best);
        }
        if (good >= MAX_RATE) {
            return result(Answer.NOT_KNOWN, "NOT KNOWN whether it sustains " + who + ".", needs + " DevBuddy sends at most " + number(MAX_RATE) + ", and the app sustained that: about "
                    + number(usersFor(good)) + " users.", good, first, best);
        }
        if (differ) {
            return result(Answer.NOT_KNOWN, "NOT KNOWN whether it sustains " + who + ".", needs + " DevBuddy measured twice: one time it went well, the other time " + why(worst)
                    + ". It is near the limit, or something else on this computer was busy. Close other programs and ask again.", good, first, best);
        }
        String managed = good > 0 ? " It sustained about " + number(good) + " per second, which is about " + number(usersFor(good)) + " users." : "";
        String broke = " At " + number(worst.rate()) + " per second " + why(worst) + ".";
        if (instead != null) {
            return result(Answer.NOT_KNOWN, "NOT KNOWN whether it sustains " + who + ": your app runs in development mode.", "Development mode can be many times slower than production." + managed + " " + instead
                    + ", and ask again.", good, first, best);
        }
        if (worst.testLimited()) {
            return result(Answer.NOT_KNOWN, "NOT KNOWN whether it sustains " + who + ".", needs + managed + " Beyond that this computer couldn't send the traffic on time, because it runs the app and the test together.",
                    good, first, best);
        }
        return result(Answer.CANNOT, "CAN'T SUSTAIN " + who + ", for this page on this computer.", needs + managed + broke
                + (worst.cpu() >= FULL ? " The computer's processor was " + Math.round(worst.cpu() * 100) + "% busy, so it ran out of computing power." : ""), good, first, best);
    }

    /** Users who never wait, until the app has stopped getting faster; the share of failures at the end. */
    private double warmUp(int most) throws AngioException {
        double errors = 1;
        int steady = 0;
        for (int i = 0; i < most && steady < STEADY_ROUNDS; i++) {
            Warm w = load.warm();
            errors = w.errorShare();
            if (first == 0) first = w.rps();
            steady = w.rps() > best * STILL_FASTER ? 0 : steady + 1;
            best = Math.max(best, w.rps());
        }
        return errors;
    }

    /** After a failure: the app finishes what waits, and gets the chance to speed up further. */
    private void recover() throws AngioException {
        load.rest();
        warmUp(WARM_ROUNDS / 5);
    }

    private Result result(Answer a, String headline, String reason, double good, double first, double warm) {
        return new Result(a, headline, reason, List.copyOf(steps), good, first, warm);
    }

    private Step step(double rate, Duration time) throws AngioException {
        Step s = load.at(rate, time);
        steps.add(s);
        return s;
    }

    private boolean ok(Step s) {
        return s.errorShare() < FAILED && s.p95Ms() <= targetMs && s.answered() >= KEPT_UP * s.rate();
    }

    boolean went(Step s) {
        return ok(s);
    }

    private String why(Step s) {
        if (s.errorShare() >= FAILED) {
            return percent(s.errorShare()) + " of the requests failed" + (s.worst() == null ? "" : " (" + s.worst() + ")");
        }
        if (s.p95Ms() > targetMs) return "the slowest 5% took " + ms(s.p95Ms()) + ", over your target of " + number(targetMs) + " ms";
        return "it answered only " + number(s.answered()) + " per second";
    }

    /** The measurements, one line each, for whoever wants them. */
    String details(Result r) {
        StringBuilder b = new StringBuilder();
        b.append("Assumed: each user clicks about every ").append(Capacity.SECONDS_BETWEEN_CLICKS).append(" seconds.\n");
        if (r.warmRps() > 0) {
            b.append("Warm-up (not counted): from ").append(number(r.firstRps())).append(" to ").append(number(r.warmRps())).append(" requests per second.\n");
        }
        for (Step s : r.steps()) {
            b.append(number(s.rate())).append(" requests per second (about ").append(number(usersFor(s.rate()))).append(" users): slowest 5% ").append(ms(s.p95Ms())).append(", ")
                    .append(percent(s.errorShare())).append(" failed, answered ").append(number(s.answered())).append(" per second")
                    .append(s.cpu() < 0 ? "" : ", processor " + Math.round(s.cpu() * 100) + "% busy").append(ok(s) ? " - went well" : " - too much").append(".\n");
        }
        return b.append("This was a short test of one page with the data in your database now. It doesn't show what happens after hours, or on a real server.").toString();
    }

    private static String percent(double share) {
        double p = share * 100;
        return p == 0 ? "0%" : p < 1 ? String.format(Locale.ROOT, "%.1f%%", Math.max(0.1, p)) : Math.round(p) + "%";
    }

    private static String ms(double v) {
        return v >= 1000 ? String.format(Locale.ROOT, "%.1f seconds", v / 1000) : v < 10 ? String.format(Locale.ROOT, "%.1f ms", v) : Math.round(v) + " ms";
    }

    static String number(double v) {
        return String.format(Locale.ROOT, "%,.0f", v);
    }
}
