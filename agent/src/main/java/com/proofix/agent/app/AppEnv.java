package com.proofix.agent.app;

import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * The environment the person's app is started with: DevBuddy's own, minus what the app should not
 * see: the Gemini key variables and every variable whose name contains KEY, SECRET, TOKEN or
 * PASSWORD (any case). Plus what DevBuddy sets for one start (a setting's value).
 */
public final class AppEnv {
    private AppEnv() {}

    private static final String[] HIDDEN_PARTS = {"KEY", "SECRET", "TOKEN", "PASSWORD"};

    /** True when the app must not get a variable of this name. */
    public static boolean hidden(String name) {
        String n = name.toUpperCase(Locale.ROOT);
        if (n.equals("GOOGLE_API_KEY") || n.equals("GEMINI_API_KEY")) return true;
        for (String part : HIDDEN_PARTS) if (n.contains(part)) return true;
        return false;
    }

    /** {@code inherited} without the hidden variables, plus {@code extra} (set for this start). */
    public static Map<String, String> forApp(Map<String, String> inherited, Map<String, String> extra) {
        Map<String, String> out = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (Map.Entry<String, String> e : inherited.entrySet()) {
            if (e.getKey() != null && e.getValue() != null && !hidden(e.getKey())) out.put(e.getKey(), e.getValue());
        }
        out.putAll(extra);
        return out;
    }
}
