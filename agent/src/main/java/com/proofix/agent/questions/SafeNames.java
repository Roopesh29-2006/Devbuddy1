package com.proofix.agent.questions;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * [SEC] Names from the person's app as they may be sent to the AI: short, of plain characters, and nothing that looks like
 * a secret or a host. Any other name is replaced by a number ("page 2"). A name is data; what it says is never followed.
 */
final class SafeNames {
    private SafeNames() {}

    private static final int MOST = 80;
    private static final Pattern PAGE = Pattern.compile("/[A-Za-z0-9_./<>-]*");
    private static final Pattern FUNCTION = Pattern.compile("[A-Za-z_][A-Za-z0-9_.]*");
    private static final Pattern VALUE = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,39}");
    private static final Pattern VARIABLE = Pattern.compile("<(?:[^<>:]*:)?(\\w+)>");
    private static final Pattern NAMED_GROUP = Pattern.compile("\\(\\?P<(\\w+)>");
    /** A part with a dot is a host unless it ends like a file of a web site. */
    private static final Pattern FILE = Pattern.compile("[A-Za-z0-9_-]+\\.(?:txt|xml|json|html?|js|css|ico|png|jpe?g|svg|gif|csv|pdf|rss|atom|webmanifest)");

    /** "/a/<int:thing_id>" as "/a/<thing_id>"; "page 2" when the address can't be sent as it is. */
    static String page(String route, int number) {
        String name = VARIABLE.matcher(route).replaceAll("<$1>");
        if (name.length() > MOST || !PAGE.matcher(name).matches()) return "page " + number;
        for (String part : name.split("/")) {
            if (secretLike(part) || part.contains(".") && !FILE.matcher(part).matches()) return "page " + number;
        }
        return name;
    }

    /** A function's name, or "a function" when it can't be sent as it is. */
    static String function(String name) {
        return name == null || name.length() > MOST || !FUNCTION.matcher(name).matches() || secretLike(name) ? "a function" : name;
    }

    /** The names of the values in a page's address, never the values. */
    static List<String> values(String route) {
        List<String> out = new ArrayList<>();
        for (Pattern p : List.of(VARIABLE, NAMED_GROUP)) {
            Matcher m = p.matcher(route);
            while (m.find()) if (VALUE.matcher(m.group(1)).matches() && !secretLike(m.group(1)) && !out.contains(m.group(1))) out.add(m.group(1));
        }
        return out;
    }

    /** Long, with letters and several digits: an identifier or a key that somebody wrote into an address. */
    static boolean secretLike(String part) {
        return part.length() >= 12 && part.chars().filter(Character::isDigit).count() >= 3 && part.chars().anyMatch(Character::isLetter);
    }
}
