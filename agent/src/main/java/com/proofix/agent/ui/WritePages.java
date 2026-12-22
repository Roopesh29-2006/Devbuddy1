package com.proofix.agent.ui;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

/**
 * [SEC] Which pages that change data the page's checks may send requests to. Reading pages (GET, HEAD, OPTIONS) are
 * always allowed. Any other method runs only when the person named that page ({@code allowWrite}: "METHOD /path", as
 * the scan lists it) and confirmed that the app uses a test database ({@code testDatabase: true}).
 */
record WritePages(Set<String> allowed, boolean testDatabase) {

    static final String SKIPPED = "skipped: would change data";
    private static final Set<String> READING = Set.of("GET", "HEAD", "OPTIONS");

    WritePages {
        allowed = Set.copyOf(allowed);
    }

    /** From a request of the page; anything missing or of another type allows nothing. */
    static WritePages from(JsonNode body) {
        Set<String> names = new TreeSet<>();
        if (body == null) return new WritePages(names, false);
        for (JsonNode n : body.path("allowWrite")) {
            String[] words = n.isTextual() ? n.asText().strip().split("\\s+") : new String[0];
            if (words.length == 2) names.add(name(words[0], words[1]));
        }
        JsonNode db = body.path("testDatabase");
        return new WritePages(names, db.isBoolean() && db.asBoolean());
    }

    static boolean writes(String method) {
        return method == null || !READING.contains(method.strip().toUpperCase(Locale.ROOT));
    }

    /** Why {@code method path} (the path as the scan lists it) must not be sent, or null when it may be. */
    String refusal(String method, String path) {
        if (!writes(method)) return null;
        String page = name(method, path);
        if (!allowed.contains(page)) return SKIPPED + " (allow " + page + " by name to test it, with a test database only)";
        if (!testDatabase) return SKIPPED + " (confirm that the app uses a test database first)";
        return null;
    }

    private static String name(String method, String path) {
        return String.valueOf(method).strip().toUpperCase(Locale.ROOT) + " " + path;
    }
}
