package com.proofix.agent.tools;

import java.util.Locale;
import java.util.Map;

/**
 * Readable names for map nodes ("CheckoutService.checkout", "Postgres") and page strings
 * ("POST /checkout"). Raw node keys stay in the JSON as {@code id} for evidence references.
 */
public final class Names {
    private Names() {}

    private static final Map<String, String> DATABASES = Map.of("POSTGRESQL", "Postgres", "H2", "H2", "MYSQL", "MySQL",
            "MARIADB", "MariaDB", "MONGODB", "MongoDB", "REDIS", "Redis");

    /** A page the user and the model name, "POST /checkout". */
    public record Page(String method, String path) {
        @Override
        public String toString() {
            return method + " " + path;
        }
    }

    public static Page page(String text) throws ToolException {
        String[] parts = text == null ? new String[0] : text.strip().split("\\s+");
        if (parts.length != 2 || !parts[1].startsWith("/") || !parts[0].matches("[A-Za-z]{3,7}")) {
            throw new ToolException("a page looks like \"POST /checkout\" (see list_pages)");
        }
        return new Page(parts[0].toUpperCase(Locale.ROOT), parts[1]);
    }

    /** "shop.web.CheckoutService" + "checkout" -> "CheckoutService.checkout". */
    public static String step(Object type, Object name) {
        String t = type == null ? "" : type.toString();
        int dot = t.lastIndexOf('.');
        String simple = dot >= 0 ? t.substring(dot + 1) : t;
        return simple.isEmpty() ? String.valueOf(name) : simple + "." + name;
    }

    /** "shop.web.CheckoutController.checkout" (a handler) -> "CheckoutController.checkout". */
    public static String handler(Object handler) {
        if (handler == null) return null;
        String h = handler.toString();
        int last = h.lastIndexOf('.');
        if (last <= 0) return h;
        return step(h.substring(0, last), h.substring(last + 1));
    }

    public static String database(Object kind) {
        if (kind == null) return null;
        return DATABASES.getOrDefault(kind.toString(), kind.toString());
    }

    /** A readable name for any map node key ("Method:shop.A.run()" -> "A.run"), for the report. */
    public static String forKey(String key) {
        if (key == null) return null;
        int colon = key.indexOf(':');
        if (colon < 0) return key;
        String label = key.substring(0, colon);
        String rest = key.substring(colon + 1);
        return switch (label) {
            case "Method" -> {
                String noArgs = rest.contains("(") ? rest.substring(0, rest.indexOf('(')) : rest;
                int last = noArgs.lastIndexOf('.');
                yield last <= 0 ? noArgs : step(noArgs.substring(0, last), noArgs.substring(last + 1));
            }
            case "Datastore" -> database(rest);
            case "ConnectionPool" -> "the database connection pool";
            case "Endpoint" -> rest;
            case "Setting" -> "setting " + rest;
            case "ExternalService" -> rest.toLowerCase(Locale.ROOT).replace('_', ' ') + " service";
            default -> rest;
        };
    }
}
