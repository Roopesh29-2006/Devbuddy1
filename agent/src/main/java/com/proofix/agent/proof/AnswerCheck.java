package com.proofix.agent.proof;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * Does the page still answer the same way? Before a copy's load test, DevBuddy sends the page's request
 * {@value #TIMES} times (the same body file) and records each answer's status class (2xx, 4xx, ...) and the
 * set of JSON field names, recursively ({@code order.total}, {@code lines[].price}); values are ignored and
 * never kept. "Same" means the same status classes and the same field names as "before". Loopback only
 * (the base URL passed the runner's loopback rule).
 */
public final class AnswerCheck {
    private AnswerCheck() {}

    public static final int TIMES = 3;
    static final Duration TIMEOUT = Duration.ofSeconds(30);
    static final int MAX_BODY = 1024 * 1024;
    static final int MAX_FIELDS = 2000;
    static final int MAX_NAMES_SHOWN = 5;

    /** What the page answered: status classes ("2xx"), field names, whether every answer was JSON, and failures. */
    public record Answers(TreeSet<String> statuses, TreeSet<String> fields, boolean json, int failed) {
        public Map<String, Object> toJson() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("status", String.join(", ", statuses));
            m.put("fieldCount", fields.size());
            m.put("json", json);
            if (failed > 0) m.put("noAnswer", failed);
            return m;
        }
    }

    /** Before vs after. */
    public record Diff(boolean same, String line, List<String> missing, List<String> added) {}

    public static Answers check(String baseUrl, String method, String path, byte[] body) {
        HttpClient http = HttpClient.newBuilder().connectTimeout(TIMEOUT).followRedirects(HttpClient.Redirect.NEVER).build();
        TreeSet<String> statuses = new TreeSet<>();
        TreeSet<String> fields = new TreeSet<>();
        boolean json = true;
        int failed = 0;
        ObjectMapper om = new ObjectMapper();
        for (int i = 0; i < TIMES; i++) {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl.replaceAll("/+$", "") + path)).timeout(TIMEOUT);
            if (body != null && !method.equals("GET")) {
                b.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofByteArray(body));
            } else {
                b.method(method, HttpRequest.BodyPublishers.noBody());
            }
            try {
                HttpResponse<InputStream> r = http.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
                statuses.add((r.statusCode() / 100) + "xx");
                byte[] bytes;
                try (InputStream in = r.body()) {
                    bytes = in.readNBytes(MAX_BODY);
                }
                if (bytes.length == 0) continue;
                try {
                    names(om.readTree(bytes), "", fields);
                } catch (IOException notJson) {
                    json = false;
                }
            } catch (IOException e) {
                failed++;
                statuses.add("no answer");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                failed++;
                statuses.add("no answer");
                break;
            }
        }
        return new Answers(statuses, fields, json, failed);
    }

    /** Every field name under {@code n}, as paths; arrays as "[]". Values are ignored. */
    static void names(JsonNode n, String prefix, TreeSet<String> out) {
        if (out.size() >= MAX_FIELDS) return;
        if (n.isObject()) {
            for (Iterator<Map.Entry<String, JsonNode>> it = n.fields(); it.hasNext(); ) {
                Map.Entry<String, JsonNode> e = it.next();
                String p = prefix.isEmpty() ? e.getKey() : prefix + "." + e.getKey();
                out.add(p);
                names(e.getValue(), p, out);
            }
        } else if (n.isArray()) {
            for (JsonNode x : n) names(x, prefix + "[]", out);
        }
    }

    public static Diff compare(Answers before, Answers after) {
        List<String> missing = new ArrayList<>(before.fields());
        missing.removeAll(after.fields());
        List<String> added = new ArrayList<>(after.fields());
        added.removeAll(before.fields());
        boolean statusSame = before.statuses().equals(after.statuses());
        if (statusSame && missing.isEmpty() && added.isEmpty()) return new Diff(true, "same status and fields", missing, added);
        List<String> parts = new ArrayList<>();
        if (!statusSame) parts.add("status " + String.join("/", before.statuses()) + " -> " + String.join("/", after.statuses()));
        if (!missing.isEmpty()) parts.add("missing fields: " + shown(missing));
        if (!added.isEmpty()) parts.add("new fields: " + shown(added));
        return new Diff(false, "changed: " + String.join("; ", parts), missing, added);
    }

    private static String shown(List<String> names) {
        List<String> s = names.subList(0, Math.min(MAX_NAMES_SHOWN, names.size()));
        return String.join(", ", s) + (names.size() > MAX_NAMES_SHOWN ? " and " + (names.size() - MAX_NAMES_SHOWN) + " more" : "");
    }
}
