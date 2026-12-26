package com.proofix.agent.ui;

import com.proofix.agent.polyglot.PolyglotRepoService;
import com.proofix.runner.angio.LoadGenerator;

import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * "Can this app handle 10,000 users?": people wait between clicks, so the number becomes requests per second, which a test
 * with far fewer users at once can measure. The answer is yes, no or not known, and never a guess.
 */
final class Capacity {
    private Capacity() {}

    /** As in devbuddy.yml's load.secondsBetweenClicks. */
    static final int SECONDS_BETWEEN_CLICKS = 10;
    static final int MOST = LoadGenerator.MAX_USERS;
    static final List<Integer> LEVELS = List.of(10, 25, 50, 100, MOST);
    private static final Pattern USERS = Pattern.compile("(?i)(?<![\\w.,])(\\d[\\d,]{0,14}(?:\\.\\d{1,3})?)\\s*(k|m|thousand|lakhs?|million)?\\s*"
            + "(?:virtual|concurrent|active|simultaneous|online|real)?\\s*(?:users?|people|persons?|visitors?|customers?|concurrent|vus?|threads?)\\b");

    private static final Pattern CAN_IT = Pattern.compile("(?i)\\b(?:sust\\w*|handle|support|cope|survive|withstand|manage|serve|hold|take|check\\s?out|enough for|for how many)\\b");

    /** The users of a "can it sustain N users?" question; 0 for "test 50 users", which means 50 users who never wait. */
    static long sustained(String question) {
        long n = users(question);
        return n > MOST || n > 0 && CAN_IT.matcher(question).find() ? n : 0;
    }

    /** The number of users a question names; 0: none. */
    static long users(String question) {
        Matcher m = question == null ? null : USERS.matcher(question);
        if (m == null || !m.find()) return 0;
        double n = Double.parseDouble(m.group(1).replace(",", ""));
        String unit = m.group(2) == null ? "" : m.group(2).toLowerCase(Locale.ROOT);
        double times = unit.startsWith("lakh") ? 100_000 : unit.equals("k") || unit.equals("thousand") ? 1_000 : unit.isEmpty() ? 1 : 1_000_000;
        return Math.round(Math.min(n * times, 1e12));
    }

    /** {@code instead}: how to start the app for production when it runs in development mode, else null. */
    static String answer(long users, PolyglotRepoService.QuickCheckResult r, int targetMs, String instead) {
        if (r.levels().isEmpty()) return null;
        double need = (double) users / SECONDS_BETWEEN_CLICKS;
        double best = 0;
        PolyglotRepoService.LevelSummary bad = null;
        for (PolyglotRepoService.LevelSummary l : r.levels()) {
            if (l.errorRatePercent() < 1 && l.p95Ms() <= targetMs) best = Math.max(best, l.rps());
            else if (bad == null) bad = l;
        }
        String page = r.method() + " " + r.path();
        String who = number(users) + " users";
        String s;
        if (best >= need) {
            s = "Can it handle " + who + "? Probably yes, for " + page + ": it answered about " + number(best) + " requests per second within your " + targetMs + " ms target.";
        } else if (bad != null && instead != null) {
            s = "Can it handle " + who + "? Not known yet, because your app runs in development mode, which can be many times slower than production. In this mode " + page
                    + " managed at most " + number(best) + " requests per second within your " + targetMs + " ms target. " + instead + ", and ask again.";
        } else if (bad != null) {
            s = "Can it handle " + who + "? No, not on this computer the way it runs now. " + page + " managed at most " + number(best) + " requests per second within your "
                    + targetMs + " ms target. With " + bad.users() + " users at once " + (bad.errorRatePercent() >= 1 ? Math.round(bad.errorRatePercent()) + "% of requests failed."
                    : "the slowest 5% took " + number(bad.p95Ms()) + " ms.");
        } else {
            int most = r.levels().get(r.levels().size() - 1).users();
            s = "Can it handle " + who + "? Not known. " + page + " was still fine with " + most + " users at once (" + number(best) + " requests per second)"
                    + (most >= MOST ? ", which is the most DevBuddy sends." : ".");
        }
        return s + "\n" + who + " who each click about every " + SECONDS_BETWEEN_CLICKS + " seconds make about " + number(need) + " requests per second. DevBuddy tests one page with "
                + "the data that is in your database now; real visitors open many pages, and a real server is a different computer.";
    }

    private static String number(double v) {
        return String.format(Locale.ROOT, v < 10 && v != Math.rint(v) ? "%.1f" : "%,.0f", v);
    }
}
