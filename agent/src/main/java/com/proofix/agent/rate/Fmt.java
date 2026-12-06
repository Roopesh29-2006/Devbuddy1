package com.proofix.agent.rate;

import com.proofix.runner.angio.Capacity;

import java.util.Locale;

/** Numbers for people: rates, milliseconds, shares and ranges. */
public final class Fmt {
    private Fmt() {}

    public static String rate(double perSecond) {
        if (!Double.isFinite(perSecond)) return "no limit seen";
        return perSecond >= 100 ? String.format(Locale.ROOT, "%,.0f", perSecond) : String.format(Locale.ROOT, "%.1f", perSecond);
    }

    public static String ms(double ms) {
        if (!Double.isFinite(ms)) return "no limit";
        if (ms >= 10_000) return String.format(Locale.ROOT, "%.1f s", ms / 1000);
        return ms >= 100 ? String.format(Locale.ROOT, "%.0f ms", ms) : String.format(Locale.ROOT, "%.1f ms", ms);
    }

    public static String pct(double share) {
        return String.format(Locale.ROOT, "%.1f%%", 100 * share);
    }

    public static String range(Capacity.Range r) {
        if (r == null) return "unknown";
        if (!Double.isFinite(r.high())) return rate(r.low()) + " or more";
        return rate(r.low()) + " to " + rate(r.high());
    }

    public static String msRange(Capacity.Range r) {
        if (r == null) return "unknown";
        if (!Double.isFinite(r.high())) return ms(r.low()) + " or more";
        return ms(r.low()) + " to " + ms(r.high());
    }

    /** Rounded to 1 decimal for JSON (so a number the model repeats can match it). */
    public static double r1(double v) {
        return Double.isFinite(v) ? Math.round(v * 10) / 10.0 : -1;
    }
}
