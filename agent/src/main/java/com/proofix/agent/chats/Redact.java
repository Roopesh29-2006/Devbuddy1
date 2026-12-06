package com.proofix.agent.chats;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * What a saved chat must never hold, removed from every string before it is written: the API key
 * (when known), the run's credentials (when given) and absolute paths (Windows drive or UNC paths, and Unix home, temp and system
 * folders). Tool results are already path-free; this also covers what the person typed.
 */
public final class Redact {

    public static final String HIDDEN = "[hidden]";
    public static final String PATH = "[path removed]";

    static final Pattern ABSOLUTE = Pattern.compile(
            "(?<![A-Za-z0-9])[A-Za-z]:[\\\\/][^\\s\"'<>|]*|\\\\\\\\[^\\s\"'<>|]+|(?<![\\w.])/(?:home|Users|tmp|var|etc|root|mnt|opt|private)/[^\\s\"'<>|]*");

    private final String secret;
    private final com.proofix.runner.angio.Secrets more;

    /** {@code secret}: the API key value, or null. */
    public Redact(String secret) {
        this(secret, null);
    }

    /** Also hides every credential the run holds ({@code more}: login values, tokens, cookies; may be null). */
    public Redact(String secret, com.proofix.runner.angio.Secrets more) {
        this.secret = secret == null || secret.isBlank() ? null : secret;
        this.more = more;
    }

    public String text(String s) {
        if (s == null) return null;
        String out = secret == null ? s : s.replace(secret, HIDDEN);
        if (more != null) out = more.redact(out);
        return ABSOLUTE.matcher(out).replaceAll(PATH);
    }

    /** A deep copy of maps and lists with every string redacted (keys too). */
    public Object value(Object v) {
        if (v instanceof String s) return text(s);
        if (v instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) out.put(text(String.valueOf(e.getKey())), value(e.getValue()));
            return out;
        }
        if (v instanceof List<?> l) {
            List<Object> out = new ArrayList<>();
            for (Object o : l) out.add(value(o));
            return out;
        }
        if (v == null || v instanceof Number || v instanceof Boolean) return v;
        return text(String.valueOf(v));
    }
}
