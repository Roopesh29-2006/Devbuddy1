package com.proofix.runner.angio;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The step-up test's rules, kept free of I/O so they can be tested on synthetic results: which
 * levels are allowed, when to stop early, where the breaking point is, and the plain-English text.
 *
 * <p><b>Breaking point:</b> the first level whose slowest 5% (client p95) rose too much over the
 * first level's ({@link Slowdown#breaks}), or whose errors are at least {@link #ERROR_SHARE}
 * of its requests (the first level counts too). A level where no request finished is a breaking
 * point as well. A page that only got a little slower gets a note instead ({@link #gotSlower}).
 *
 * <p><b>Rate limits:</b> responses from the app's rate limiter ({@link LoadGenerator.Result#rateLimited})
 * are never errors and never a breaking point: the error share and the p95 cover only the requests
 * the app answered, and a level where every request was rate-limited is skipped by the rule (it
 * stops the step-up early instead). The baseline p95 is the first level the app answered.
 *
 * <p><b>Early stop</b> (the next levels are not run): a level hit the request cap, more than
 * {@link #STOP_ERROR_SHARE} of its requests failed, no request finished, or every request was
 * rate-limited.
 */
public final class StepUp {
    private StepUp() {}

    public static final int MAX_LEVELS = 10;
    /** All levels plus the warm-up. */
    public static final Duration MAX_TOTAL = Duration.ofMinutes(30);
    public static final double ERROR_SHARE = 0.01;
    public static final double STOP_ERROR_SHARE = 0.20;

    /** One measured level: the load result and what the traces showed (null when not read). */
    public record Level(int users, LoadGenerator.Result load, TraceFile.Measure trace) {
        /** Errors among the requests the app answered (rate-limited ones left out). */
        public double errorShare() {
            return load.answered() == 0 ? 0 : (double) load.errors() / load.answered();
        }

        /** Requests finished, but the rate limiter answered all of them. */
        public boolean allRateLimited() {
            return load.requests() > 0 && load.answered() == 0;
        }
    }

    /** {@code index} into the measured levels; {@code reason} reads after "Breaking point: about N users (". */
    public record BreakingPoint(int index, int users, String reason) {}

    /** {@code notRun}: the levels that were skipped. */
    public record EarlyStop(int afterUsers, String reason, List<Integer> notRun) {}

    /** Levels must be 1..MAX_USERS, strictly increasing, at most {@link #MAX_LEVELS} of them. */
    public static void checkLevels(List<Integer> levels) throws AngioException {
        if (levels.isEmpty()) throw new AngioException("give at least one level");
        if (levels.size() > MAX_LEVELS) {
            throw new AngioException("at most " + MAX_LEVELS + " levels (got " + levels.size() + ")");
        }
        int previous = 0;
        for (int users : levels) {
            if (users < 1 || users > LoadGenerator.MAX_USERS) {
                throw new AngioException("each level must be between 1 and " + LoadGenerator.MAX_USERS + " users (got " + users + ")");
            }
            if (users <= previous) throw new AngioException("levels must go up, each higher than the one before");
            previous = users;
        }
    }

    /** The warm-up plus every level must fit in {@link #MAX_TOTAL}. */
    public static void checkTotal(int levels, Duration perLevel, Duration warmup) throws AngioException {
        Duration total = perLevel.multipliedBy(levels).plus(warmup);
        if (total.compareTo(MAX_TOTAL) > 0) {
            throw new AngioException("the whole step-up (warm-up plus all levels) must be at most "
                    + MAX_TOTAL.toMinutes() + " minutes (got " + PlainSummary.duration(total) + ")");
        }
    }

    /** Why the levels after this one should not run, or null to go on. */
    public static String stopReason(Level l) {
        if (l.load().requests() == 0) return "no request finished";
        if (l.allRateLimited()) return "every request was rate-limited (the app's limiter is protecting it)";
        if (l.load().stoppedAtRequestCap()) return "it hit the " + LoadGenerator.MAX_REQUESTS + "-request limit";
        if (l.errorShare() > STOP_ERROR_SHARE) {
            return "more than " + percent(STOP_ERROR_SHARE) + " of requests failed (" + percent(l.errorShare()) + ")";
        }
        return null;
    }

    public static EarlyStop earlyStop(List<Level> measured, List<Integer> planned) {
        if (measured.isEmpty()) return null;
        Level last = measured.get(measured.size() - 1);
        String reason = stopReason(last);
        if (reason == null) return null;
        List<Integer> notRun = new ArrayList<>(planned.subList(Math.min(measured.size(), planned.size()), planned.size()));
        return new EarlyStop(last.users(), reason, List.copyOf(notRun));
    }

    /** The first level that breaks the rule, or null. */
    public static BreakingPoint breakingPoint(List<Level> levels) {
        if (levels.isEmpty()) return null;
        int base = -1;
        long baseP95 = 0;
        for (int i = 0; i < levels.size(); i++) {
            Level l = levels.get(i);
            if (l.load().requests() == 0) return new BreakingPoint(i, l.users(), "no request finished");
            if (l.allRateLimited()) continue; // the limiter answered, not the app
            if (base < 0) {
                base = i;
                baseP95 = l.load().latency().p95Nanos();
            }
            List<String> why = new ArrayList<>();
            long p95 = l.load().latency().p95Nanos();
            if (i > base && Slowdown.breaks(baseP95, p95, Slowdown.USERS_MIN_RISE_MS)) {
                why.add("slowest 5% went from " + PlainSummary.time(baseP95) + " to " + PlainSummary.time(p95));
            }
            if (l.errorShare() >= ERROR_SHARE) {
                why.add("errors reached " + percent(l.errorShare()) + " of requests");
            }
            if (!why.isEmpty()) return new BreakingPoint(i, l.users(), String.join(" and ", why));
        }
        return null;
    }

    /**
     * The note for a page whose slowest 5% rose, but too little for a breaking point ({@link Slowdown#onlySlower}), at
     * the slowest such level. Null when there is none, or when there is a breaking point.
     */
    public static String gotSlower(List<Level> levels) {
        if (breakingPoint(levels) != null) return null;
        long base = -1;
        Level worst = null;
        for (Level l : levels) {
            if (l.load().answered() == 0) continue; // the limiter answered, not the app
            long p95 = l.load().latency().p95Nanos();
            if (base < 0) {
                base = p95;
            } else if (Slowdown.onlySlower(base, p95, Slowdown.USERS_MIN_RISE_MS) && (worst == null || p95 > worst.load().latency().p95Nanos())) {
                worst = l;
            }
        }
        return worst == null ? null
                : Slowdown.note(users(worst.users()), base, worst.load().latency().p95Nanos(), PlainSummary::time);
    }

    /**
     * The plain-English result, e.g.
     * <pre>
     * Step-up test on reports (30 seconds per level):
     *   10 users: avg 12 ms, slowest 5% 25 ms, 0 errors
     *   ...
     * Breaking point: about 50 users (slowest 5% went from 25 ms to 400 ms). Each report made 42 database calls.
     * </pre>
     */
    public static String text(String path, Duration perLevel, List<Level> levels, BreakingPoint bp, EarlyStop stop) {
        String thing = PlainSummary.noun(path);
        StringBuilder s = new StringBuilder();
        s.append("Step-up test on ").append(thing).append(" (").append(PlainSummary.duration(perLevel)).append(" per level):\n");
        for (Level l : levels) {
            s.append("  ").append(users(l.users())).append(": ");
            if (l.load().requests() == 0) {
                s.append("no request finished\n");
                continue;
            }
            if (l.allRateLimited()) {
                s.append("every request was rate-limited (").append(l.load().rateLimited()).append(")\n");
                continue;
            }
            s.append("avg ").append(PlainSummary.time(l.load().latency().avgNanos()))
                    .append(", slowest 5% ").append(PlainSummary.time(l.load().latency().p95Nanos()))
                    .append(", ").append(l.load().errors()).append(l.load().errors() == 1 ? " error" : " errors");
            if (l.load().errors() > 0) s.append(" (").append(percent(l.errorShare())).append(')');
            if (l.load().rateLimited() > 0) s.append(", ").append(l.load().rateLimited()).append(" rate-limited");
            s.append('\n');
        }
        if (stop != null) {
            s.append("Stopped early after ").append(users(stop.afterUsers())).append(": ").append(stop.reason()).append('.');
            if (!stop.notRun().isEmpty()) {
                // a skipped level is always above the first, so at least 2 users
                s.append(" Not run: ").append(join(stop.notRun())).append(" users.");
            }
            s.append('\n');
        }
        if (bp != null) {
            s.append("Breaking point: about ").append(users(bp.users())).append(" (").append(bp.reason()).append(").");
        } else {
            int top = levels.isEmpty() ? 0 : levels.get(levels.size() - 1).users();
            s.append("No breaking point found up to ").append(users(top)).append('.');
            String slower = gotSlower(levels);
            if (slower != null) s.append(' ').append(slower);
        }
        s.append(' ').append(dbCalls(thing, levels));
        Integer limitedAt = rateLimitedFrom(levels);
        if (limitedAt != null) {
            s.append("\nThe app's rate limiter answered some requests from ").append(users(limitedAt))
                    .append(" on: its protection working, not the app breaking. Those answers are not counted as errors or in the times.");
        }
        return s.toString();
    }

    /** The users of the first level with a rate-limited response, or null. */
    public static Integer rateLimitedFrom(List<Level> levels) {
        for (Level l : levels) if (l.load().rateLimited() > 0) return l.users();
        return null;
    }

    /** From the level with the most traced requests; "about" when the levels or the requests disagree. */
    static String dbCalls(String thing, List<Level> levels) {
        Level best = null;
        for (Level l : levels) {
            if (l.trace() != null && l.trace().tracedRequests() > 0
                    && (best == null || l.trace().tracedRequests() > best.trace().tracedRequests())) {
                best = l;
            }
        }
        if (best == null) return "Database calls could not be counted (no traces were recorded).";
        long calls = Math.round(best.trace().dbCallsAvg());
        boolean exact = best.trace().dbCallsMin() == best.trace().dbCallsMax();
        for (Level l : levels) {
            if (l.trace() != null && l.trace().tracedRequests() > 0 && Math.round(l.trace().dbCallsAvg()) != calls) exact = false;
        }
        String noun = thing.equals("the endpoint") ? "request" : thing;
        return "Each " + noun + " made " + (exact ? "" : "about ") + calls + (calls == 1 ? " database call." : " database calls.");
    }

    static String percent(double share) {
        double p = 100 * share;
        return p == Math.rint(p) ? String.format(Locale.ROOT, "%.0f%%", p) : String.format(Locale.ROOT, "%.1f%%", p);
    }

    private static String users(int n) {
        return n + (n == 1 ? " user" : " users");
    }

    private static String join(List<Integer> xs) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < xs.size(); i++) {
            if (i > 0) b.append(i == xs.size() - 1 ? " and " : ", ");
            b.append(xs.get(i));
        }
        return b.toString();
    }
}
