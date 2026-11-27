package com.proofix.agent.text;

import com.proofix.agent.evidence.NumberCheck;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Text as the person sees it on the console. {@link #ascii}: everything DevBuddy prints is plain
 * ASCII, because a Windows PowerShell 5.1 console uses an OEM code page (437, 850, ...) and shows
 * other characters as "?". Typographic characters get their plain spelling (an em dash " - ", an
 * ellipsis "...", the times sign "x", curly quotes straight ones), accents are dropped ("e" for
 * "\u00e9"), and anything else becomes "?".
 */
public final class ForPeople {
    private ForPeople() {}

    /** {@code s} in plain ASCII (null stays null). */
    public static String ascii(String s) {
        if (s == null) return null;
        boolean plain = true;
        for (int i = 0; i < s.length() && plain; i++) plain = s.charAt(i) < 128;
        if (plain) return s;
        String t = Normalizer.normalize(s, Normalizer.Form.NFD);
        StringBuilder out = new StringBuilder(t.length());
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c < 128) {
                out.append(c);
                continue;
            }
            if (Character.getType(c) == Character.NON_SPACING_MARK) continue; // the accent of a letter
            switch (c) {
                case '\u2014', '\u2015' -> { // em dash, horizontal bar: " - ", without doubling the spaces
                    while (out.length() > 0 && out.charAt(out.length() - 1) == ' ') out.setLength(out.length() - 1);
                    out.append(" - ");
                    while (i + 1 < t.length() && t.charAt(i + 1) == ' ') i++;
                }
                case '\u2010', '\u2011', '\u2012', '\u2013', '\u2212' -> out.append('-');
                case '\u2026' -> out.append("...");
                case '\u00d7' -> out.append('x');
                case '\u2018', '\u2019', '\u201a', '\u2032' -> out.append('\'');
                case '\u201c', '\u201d', '\u201e', '\u2033' -> out.append('"');
                case '\u00a0', '\u2007', '\u2009', '\u202f' -> out.append(' ');
                case '\u2265' -> out.append(">=");
                case '\u2264' -> out.append("<=");
                case '\u2192' -> out.append("->");
                case '\u2022', '\u00b7' -> out.append('*');
                case '\u00b5' -> out.append('u');
                default -> {
                    if (Character.isHighSurrogate(c) && i + 1 < t.length() && Character.isLowSurrogate(t.charAt(i + 1))) i++;
                    out.append('?');
                }
            }
        }
        return out.toString();
    }

    private static final Pattern CALLS_AFTER = Pattern.compile("^\\s+(?:database\\s+|db\\s+)?(?:calls?|quer(?:y|ies))\\b",
            Pattern.CASE_INSENSITIVE);

    /** {@code s} with its numbers rounded for people (null stays null). */
    public static String round(String s) {
        if (s == null) return null;
        StringBuilder out = new StringBuilder();
        int at = 0;
        for (NumberCheck.Found f : NumberCheck.find(s)) {
            NumberCheck.Written w = f.written();
            String digits = s.substring(f.start(), f.digitsEnd());
            int decimals = digits.contains(".") ? digits.length() - digits.indexOf('.') - 1 : 0;
            int wanted = switch (w.unit()) {
                case MS -> Math.abs(w.value()) < 1 ? 1 : 0;
                case PERCENT -> 1;
                case NONE -> w.value() >= 10 && CALLS_AFTER.matcher(s.substring(f.digitsEnd())).find() ? 0 : decimals;
                default -> decimals;
            };
            if (decimals <= wanted) continue;
            out.append(s, at, f.start()).append(format(w.value(), wanted, digits.contains(",")));
            at = f.digitsEnd();
        }
        return out.append(s.substring(at)).toString();
    }

    private static final Pattern BOLD = Pattern.compile("\\*\\*(?=\\S)(.+?)(?<=\\S)\\*\\*", Pattern.DOTALL);
    private static final Pattern UNDERSCORES = Pattern.compile("(?<!\\w)__(?=\\S)(.+?)(?<=\\S)__(?!\\w)", Pattern.DOTALL);

    /**
     * The model's text without Markdown emphasis and code marks, for the console: paired {@code **x**}
     * and {@code __x__} (not inside a word, so names like {@code __init__} in a sentence of ours are not
     * touched; this is applied to the model's text only) become {@code x}, and every backtick goes.
     * Saved chats keep the text as the model wrote it.
     */
    public static String plain(String s) {
        if (s == null) return null;
        String t = BOLD.matcher(s).replaceAll("$1");
        t = UNDERSCORES.matcher(t).replaceAll("$1");
        return t.replace("`", "");
    }

    private static final java.time.format.DateTimeFormatter LOCAL_TIME = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    /** A saved instant ("2026-11-26T20:15:00Z") in the person's time zone: "2026-11-27 01:45 (UTC+05:30)". */
    public static String localTime(String instant, java.time.ZoneId zone) {
        try {
            java.time.ZonedDateTime t = java.time.Instant.parse(instant).atZone(zone);
            String offset = t.getOffset().getId();
            return LOCAL_TIME.format(t) + " (UTC" + (offset.equals("Z") ? "" : offset) + ")";
        } catch (RuntimeException x) {
            return String.valueOf(instant);
        }
    }

    private static String format(double v, int decimals, boolean grouping) {
        BigDecimal b = BigDecimal.valueOf(v).setScale(decimals, RoundingMode.HALF_UP);
        return grouping ? String.format(Locale.ROOT, "%,." + decimals + "f", b) : b.toPlainString();
    }
}
