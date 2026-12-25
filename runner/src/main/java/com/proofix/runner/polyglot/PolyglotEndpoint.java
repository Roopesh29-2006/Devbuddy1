package com.proofix.runner.polyglot;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;

import java.util.Comparator;
import java.util.Locale;
import java.util.Objects;

/**
 * An HTTP route/endpoint discovered in any language repository (Java, Python, Node/TS, Go, Rust, or generic).
 */
@JsonPropertyOrder({"method", "path", "file", "line", "framework", "handler"})
public record PolyglotEndpoint(
        String method,
        String path,
        String file,
        int line,
        String framework,
        String handler) {

    public static final Comparator<PolyglotEndpoint> ORDER = Comparator
            .comparing(PolyglotEndpoint::path)
            .thenComparing(PolyglotEndpoint::method)
            .thenComparing(PolyglotEndpoint::file)
            .thenComparingInt(PolyglotEndpoint::line);

    public PolyglotEndpoint {
        method = method == null || method.isBlank() ? "GET" : method.trim().toUpperCase(Locale.ROOT);
        path = keepsTrailingSlash(framework) ? withLeadingSlash(path) : normalizePath(path);
        file = file == null ? "" : file;
        framework = framework == null ? "generic" : framework;
        handler = handler == null ? "" : handler;
    }

    /** In Django, Flask and Gin "/a/" and "/a" are different pages: asking for the wrong one is answered with a redirect. */
    private static boolean keepsTrailingSlash(String framework) {
        return framework != null && (framework.contains("django") || framework.contains("flask") || framework.equals("gin"));
    }

    private static String withLeadingSlash(String raw) {
        if (raw == null || raw.isBlank()) return "/";
        String p = "/" + raw.trim();
        while (p.contains("//")) p = p.replace("//", "/");
        return p;
    }

    public static String normalizePath(String raw) {
        if (raw == null || raw.isBlank()) return "/";
        String p = raw.trim();
        if (!p.startsWith("/")) p = "/" + p;
        while (p.contains("//")) p = p.replace("//", "/");
        if (p.length() > 1 && p.endsWith("/")) p = p.substring(0, p.length() - 1);
        return p;
    }

    public String display() {
        return method + " " + path;
    }

    public String key() {
        return method + " " + path;
    }
}
