package com.proofix.agent.journey;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * One HTTP step inside a multi-step user journey (e.g., GET a resource list, extract an ID, then POST an action).
 */
public record JourneyStep(
        String name,
        String method,
        String path,
        Map<String, String> headers,
        String body,
        String extractField,
        String extractAs,
        int thinkTimeMs,
        int expectedStatusMin,
        int expectedStatusMax) {

    private static final Set<String> ALLOWED_METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD");

    public JourneyStep {
        if (method == null || method.isBlank()) {
            throw new IllegalArgumentException("step method must not be blank");
        }
        method = method.strip().toUpperCase(Locale.ROOT);
        if (!ALLOWED_METHODS.contains(method)) {
            throw new IllegalArgumentException("unsupported HTTP method: " + method);
        }
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException("step path must not be blank");
        }
        path = path.strip();
        if (!path.startsWith("/")) path = "/" + path;
        name = (name == null || name.isBlank()) ? (method + " " + path) : name.strip();
        headers = headers == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(headers));
        extractField = (extractField == null || extractField.isBlank()) ? null : extractField.strip();
        extractAs = (extractAs == null || extractAs.isBlank()) ? extractField : extractAs.strip();
        if (thinkTimeMs < 0 || thinkTimeMs > 30_000) {
            throw new IllegalArgumentException("thinkTimeMs must be between 0 and 30000");
        }
        if (expectedStatusMin < 100 || expectedStatusMax > 599 || expectedStatusMin > expectedStatusMax) {
            throw new IllegalArgumentException("expectedStatus range must be valid HTTP status codes (100..599)");
        }
    }

    public static JourneyStep of(String method, String path) {
        return new JourneyStep(null, method, path, Map.of(), null, null, null, 0, 200, 299);
    }

    public static JourneyStep of(String name, String method, String path, String body) {
        return new JourneyStep(name, method, path, Map.of(), body, null, null, 0, 200, 299);
    }

    public Map<String, Object> toJson() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("method", method);
        m.put("path", path);
        if (!headers.isEmpty()) m.put("headers", headers);
        if (body != null) m.put("body", body);
        if (extractField != null) {
            m.put("extractField", extractField);
            m.put("extractAs", extractAs);
        }
        if (thinkTimeMs > 0) m.put("thinkTimeMs", thinkTimeMs);
        m.put("expectedStatusMin", expectedStatusMin);
        m.put("expectedStatusMax", expectedStatusMax);
        return m;
    }
}
