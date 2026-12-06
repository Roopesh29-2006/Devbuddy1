package com.proofix.agent.evidence;

import com.proofix.agent.Thresholds;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds the numbers written in a text and checks each against a {@link Ledger}.
 *
 * <p><b>What counts as a number:</b> digits with an optional decimal part and thousands
 * separators ("3,290" is 3290), with an optional unit right after: {@code %} or "percent",
 * {@code ms} or "milliseconds", {@code s} or "seconds", {@code x} or "times". <b>Ignored:</b>
 * digits that are part of a name, path, id or version (a letter, digit, {@code _ - + . : / #}
 * right before, or a letter, {@code _ -} or {@code :digit} right after: p95, gemini-2.5,
 * users-050, N+1, run ids, dates, clock times), list numbering at the start of a line ("1." or
 * "2)"), and the phrase "slowest 5%".
 *
 * <p><b>Tolerance</b> (written w, measured m):
 * <ul>
 *   <li>ms: |w-m| &lt;= max(1% of m, 1 ms);</li>
 *   <li>%: against a share m: |w - 100m| &lt;= max(1% of 100m, 0.5 percentage points);</li>
 *   <li>s: 1000w against ms values (ms rule), or w against seconds values;</li>
 *   <li>a bare number: against any value, |w-m| &lt;= 1% of m;</li>
 *   <li>x / times: against the ratio of two values of the same metric, within 1%;</li>
 *   <li>in every case also within half a unit of the last written digit when the number has two or
 *       more significant digits ("1.1 s" accepts 1050-1150 ms, "42" accepts 41.5-42.5; "1 s" does not
 *       get this).</li>
 * </ul>
 * Numbers the person typed are accepted only as bare counts (no %, ms, s or x).
 */
public final class NumberCheck {
    private NumberCheck() {}

    public enum Unit { NONE, PERCENT, MS, SECONDS, RATIO }

    /** One written number: as written, its value and unit, and half a unit of its last digit (0 when under 2 significant digits). */
    public record Written(String text, double value, Unit unit, double halfLastDigit) {}

    private static final Pattern NUMBER = Pattern.compile("\\d{1,3}(?:,\\d{3})+(?:\\.\\d+)?|\\d+(?:\\.\\d+)?");
    private static final Pattern UNIT = Pattern.compile(
            "^(\\s?%|\\s?(?:percent|per cent)\\b|\\s?(?:ms|milliseconds?)\\b|\\s?(?:s|sec|secs|seconds?)\\b|\\s?(?:x|times)\\b|\\s?\u00d7)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern SLOWEST = Pattern.compile("(?i)slowest\\s+5\\s?%");

    /** One written number and where it is in the text: {@code start} to {@code end} (digits and unit). */
    public record Found(Written written, int start, int end, int digitsEnd) {}

    public static List<Written> extract(String text) {
        return find(text).stream().map(Found::written).toList();
    }

    /** Every written number with its place in {@code text} (same rules as {@link #extract}). */
    public static List<Found> find(String text) {
        List<Found> out = new ArrayList<>();
        if (text == null) return out;
        String t = SLOWEST.matcher(text).replaceAll(m -> " ".repeat(m.group().length()));
        Matcher m = NUMBER.matcher(t);
        while (m.find()) {
            int s = m.start();
            int e = m.end();
            char before = s > 0 ? t.charAt(s - 1) : ' ';
            if (Character.isLetterOrDigit(before) || "_-+.:/#".indexOf(before) >= 0) continue;
            if (e < t.length()) {
                char after = t.charAt(e);
                if (after == '_' || after == '-') continue;
                if (after == ':' && e + 1 < t.length() && Character.isDigit(t.charAt(e + 1))) continue;
                if (after == '.' && e + 1 < t.length() && Character.isLetterOrDigit(t.charAt(e + 1))) continue;
            }
            if (listNumber(t, s, e)) continue;
            String rest = t.substring(e);
            Matcher u = UNIT.matcher(rest);
            Unit unit = Unit.NONE;
            int unitLen = 0;
            if (u.find()) {
                String w = u.group(1).strip().toLowerCase(Locale.ROOT);
                unit = w.startsWith("%") || w.startsWith("per") ? Unit.PERCENT
                        : w.startsWith("m") ? Unit.MS
                        : w.startsWith("x") || w.startsWith("t") || w.startsWith("\u00d7") ? Unit.RATIO : Unit.SECONDS;
                unitLen = u.group(1).length();
            } else if (!rest.isEmpty() && Character.isLetter(rest.charAt(0))) {
                continue; // "2xx", "95th", "3rd"
            }
            String digits = m.group().replace(",", "");
            out.add(new Found(new Written(m.group() + t.substring(e, e + unitLen), Double.parseDouble(digits), unit,
                    halfLastDigit(digits)), s, e + unitLen, e));
        }
        return out;
    }

    /** "1." or "2)" at the start of a line, followed by a space. */
    private static boolean listNumber(String t, int s, int e) {
        int i = s - 1;
        while (i >= 0 && (t.charAt(i) == ' ' || t.charAt(i) == '\t')) i--;
        if (i >= 0 && t.charAt(i) != '\n') return false;
        return e + 1 < t.length() && (t.charAt(e) == '.' || t.charAt(e) == ')') && Character.isWhitespace(t.charAt(e + 1));
    }

    /** Half a unit of the last written digit, when the number has 2 or more significant digits; else 0. */
    static double halfLastDigit(String digits) {
        int dot = digits.indexOf('.');
        String all = digits.replace(".", "").replaceFirst("^0+", "");
        if (dot >= 0) {
            if (all.length() < Thresholds.LAST_DIGIT_RULE_MIN_SIGNIFICANT_DIGITS) return 0;
            int decimals = digits.length() - dot - 1;
            return 0.5 * Math.pow(10, -decimals);
        }
        String stripped = all.replaceFirst("0+$", "");
        if (stripped.length() < Thresholds.LAST_DIGIT_RULE_MIN_SIGNIFICANT_DIGITS) return 0;
        int trailing = all.length() - stripped.length();
        return 0.5 * Math.pow(10, trailing);
    }

    /** True when {@code w} is backed by a value in {@code ledger}. */
    public static boolean backed(Written w, Ledger ledger) {
        if (w.unit() == Unit.NONE && ledger.typed(w.value())) return true;
        List<Ledger.Value> values = ledger.values();
        switch (w.unit()) {
            case PERCENT -> {
                for (Ledger.Value v : values) {
                    if (v.kind() == Ledger.Kind.SHARE && near(w.value(), v.value() * 100, Thresholds.PERCENT_POINTS_TOLERANCE, w.halfLastDigit())) return true;
                }
            }
            case MS -> {
                for (Ledger.Value v : values) {
                    if (v.kind() == Ledger.Kind.MS && near(w.value(), v.value(), Thresholds.MS_TOLERANCE, w.halfLastDigit())) return true;
                }
            }
            case SECONDS -> {
                for (Ledger.Value v : values) {
                    if (v.kind() == Ledger.Kind.MS && near(w.value() * 1000, v.value(), Thresholds.MS_TOLERANCE, w.halfLastDigit() * 1000)) return true;
                    if (v.kind() == Ledger.Kind.SECONDS && near(w.value(), v.value(), 0, w.halfLastDigit())) return true;
                }
            }
            case RATIO -> {
                for (Ledger.Value a : values) {
                    for (Ledger.Value b : values) {
                        if (a == b || !a.key().equals(b.key()) || b.value() <= 0 || a.value() < b.value()) continue;
                        if (near(w.value(), a.value() / b.value(), 0, w.halfLastDigit())) return true;
                    }
                }
            }
            case NONE -> {
                for (Ledger.Value v : values) {
                    if (near(w.value(), v.value(), 0, w.halfLastDigit())) return true;
                }
            }
        }
        return false;
    }

    /** |w - m| <= max(1% of m, abs, half). */
    static boolean near(double w, double m, double abs, double half) {
        return Math.abs(w - m) <= Math.max(Math.max(Thresholds.RELATIVE_TOLERANCE * Math.abs(m), abs), half) + 1e-9;
    }

    /** What a predicted number needs nearby (in its sentence) so it is not read as a measurement. */
    static final java.util.regex.Pattern PREDICTION_WORDS = java.util.regex.Pattern.compile(
            "(?i)\\b(predict\\w*|estimat\\w*|expect\\w*|project\\w*|forecast\\w*|extrapolat\\w*)\\b");
    /** Appended to a predicted number written as if it was measured. */
    public static final String PREDICTED_AS_MEASURED = " (a PREDICTED number written as measured; say it is predicted)";

    /**
     * The written numbers of {@code text} that {@code ledger} does not back, as written. A number backed only by a
     * predicted value counts as backed only in a sentence that says it is predicted (or estimated, expected...).
     */
    public static List<String> unbacked(String text, Ledger ledger) {
        List<String> out = new ArrayList<>();
        Ledger measured = ledger.measuredOnly();
        for (Found f : find(text)) {
            Written w = f.written();
            String flagged;
            if (!backed(w, ledger)) flagged = w.text();
            else if (!backed(w, measured) && !PREDICTION_WORDS.matcher(sentence(text, f.start(), f.end())).find()) {
                flagged = w.text() + PREDICTED_AS_MEASURED;
            } else continue;
            if (!out.contains(flagged)) out.add(flagged);
        }
        return out;
    }

    /** The sentence (or line) around [start, end). */
    static String sentence(String text, int start, int end) {
        int a = start;
        while (a > 0 && !endsSentence(text, a - 1)) a--;
        int b = end;
        while (b < text.length() && !endsSentence(text, b)) b++;
        return text.substring(a, b);
    }

    /** A line break, or . ! ? followed by white space or the end (a decimal point is not an end). */
    private static boolean endsSentence(String text, int i) {
        char c = text.charAt(i);
        if (c == '\n') return true;
        if (c != '.' && c != '!' && c != '?') return false;
        return i + 1 >= text.length() || Character.isWhitespace(text.charAt(i + 1));
    }

    /** Every written number of {@code text}, as written (for the saved check log). */
    public static List<String> written(String text) {
        return extract(text).stream().map(Written::text).toList();
    }
}
