package com.proofix.agent.text;

import java.text.Normalizer;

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
}
