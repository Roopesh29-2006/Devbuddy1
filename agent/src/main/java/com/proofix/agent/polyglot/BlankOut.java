package com.proofix.agent.polyglot;

import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Finds a secret in a line of text, however it was written: as it is, in an address, in HTML, in JSON or in a Python
 * string, also when each character is written in another way.
 */
final class BlankOut {
    private BlankOut() {}

    static final String INSTEAD = "***";

    /** Null when there is nothing to look for. */
    static Pattern of(Collection<String> secrets) {
        String all = secrets.stream().filter(s -> !s.isEmpty()).distinct().sorted((a, b) -> b.length() - a.length())
                .map(s -> s.codePoints().mapToObj(BlankOut::anyForm).collect(Collectors.joining())).collect(Collectors.joining("|"));
        return all.isEmpty() ? null : Pattern.compile(all);
    }

    static String clean(Pattern secrets, String text) {
        return secrets == null || text == null ? text : secrets.matcher(text).replaceAll(java.util.regex.Matcher.quoteReplacement(INSTEAD));
    }

    /** Cookies by their names, for a value the app has just made up. Null when there is no name. */
    static Pattern named(Collection<String> cookies) {
        if (cookies.isEmpty()) return null;
        String all = cookies.stream().distinct().sorted((a, b) -> b.length() - a.length()).map(Pattern::quote).collect(Collectors.joining("|"));
        return Pattern.compile("(?<![\\w.-])((?:" + all + ")(?:\\\\*[\"'])?\\s*[=:]\\s*(?:\\\\*[\"'])?)[^\\s;,\"'}&\\\\]{8,}");
    }

    static String cleanNamed(Pattern names, String text) {
        return names == null || text == null ? text : names.matcher(text).replaceAll("$1" + java.util.regex.Matcher.quoteReplacement(INSTEAD));
    }

    private static String anyForm(int c) {
        String self = Character.toString(c);
        StringBuilder address = new StringBuilder();
        StringBuilder python = new StringBuilder();
        for (byte b : self.getBytes(StandardCharsets.UTF_8)) {
            String hex = String.format("(?i:%02x)", b & 0xff);
            address.append("%(?:25)*").append(hex);
            python.append("\\\\+x").append(hex);
        }
        StringBuilder json = new StringBuilder();
        for (char unit : self.toCharArray()) json.append(String.format("\\\\+u(?i:%04x)", (int) unit));
        String amp = "&(?:amp;)*";
        String out = address + "|" + python + "|" + json + "|" + amp + "#0*" + c + ";?|" + amp + "#[xX]0*(?i:" + Integer.toHexString(c) + ");?";
        String name = switch (c) {
            case '&' -> "&(?:amp;)+";
            case '<' -> amp + "lt;?";
            case '>' -> amp + "gt;?";
            case '"' -> amp + "quot;?";
            case '\'' -> amp + "apos;?";
            case ' ' -> "\\+|%(?:25)*2[bB]|" + amp + "nbsp;?";
            default -> null;
        };
        if (name != null) out += "|" + name;
        if (c > 127) out += "|\\x{FFFD}+"; // the app wrote it in another alphabet than the log is read in
        if (!Character.isLetterOrDigit(c)) out += c == '\\' ? "|\\\\+" : "|\\\\*" + Pattern.quote(self);
        else out += "|" + Pattern.quote(self);
        return "(?:" + out + ")";
    }
}
