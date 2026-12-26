package com.proofix.agent.proof;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.proofix.runner.angio.LoginLostException;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Does the page still answer the same way? Before a copy's load test, DevBuddy sends the page's request
 * {@value #TIMES} times (the same body file) and records, for each answer:
 * <ul>
 *   <li>its status class (2xx, 4xx, ...) and the set of JSON field names, recursively ({@code order.total},
 *       {@code lines[].price});</li>
 *   <li>a <b>fingerprint of the values</b>: per field path, a hash of the values in order and a hash of the
 *       values sorted, and per array path the array lengths. Raw values are never kept, only SHA-256 hashes.</li>
 * </ul>
 * A field whose values differ between the {@value #TIMES} answers of one copy (an order id, a timestamp) is
 * <b>volatile</b> and not compared; so are names in {@link #DEFAULT_IGNORED} and any listed in
 * {@code DEVBUDDY_IGNORE_FIELDS} (comma separated, a last name like {@code orderId} or a path like
 * {@code meta.at}).
 * <p>
 * "Same" means the same status classes, the same field names, the same array lengths, and the same values in the
 * same order for every field that is stable in both copies. A faster fix that returns duplicate rows, drops rows,
 * reorders them, or changes a total is therefore a change, and the proof says BROKE SOMETHING.
 * Loopback only (the base URL passed the runner's loopback rule).
 */
public final class AnswerCheck {
    private AnswerCheck() {}

    public static final int TIMES = 3;
    static final Duration TIMEOUT = Duration.ofSeconds(30);
    /** How long a just started app gets to load its data, see {@link #settled}. */
    public static final Duration SETTLE = Duration.ofSeconds(30);
    static final Duration SETTLE_PAUSE = Duration.ofSeconds(1);
    /** What is read line by line or field by field; the rest of a larger answer is compared as a whole. */
    static final int MAX_BODY = 8 * 1024 * 1024;
    /** Without this, a CSV file that starts with {@code "id",} would count as the JSON text "id" and the rest would never be compared. */
    private static final ObjectMapper WHOLE_JSON = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    static final int MAX_FIELDS = 2000;
    static final int MAX_NAMES_SHOWN = 5;
    /** Last names never compared by value: they are expected to differ between runs. */
    public static final Set<String> DEFAULT_IGNORED = Set.of("id", "createdAt", "updatedAt", "timestamp", "traceId", "requestId");
    /** The environment variable with more field names or paths not to compare by value. */
    public static final String IGNORE_ENV = "DEVBUDDY_IGNORE_FIELDS";

    /** One field path's values in one copy: hashes only, never values. */
    public record Fingerprint(String ordered, String sorted) {}

    /**
     * What the page answered: status classes ("2xx"), field names, whether every answer was JSON, failures, the
     * stable value fingerprints per field path, the array lengths per array path, the volatile paths, and for lines of a
     * page that show a time or a date a hash of the line without it ({@link #clockOnly}).
     */
    public record Answers(TreeSet<String> statuses, TreeSet<String> fields, boolean json, int failed,
                          Map<String, Fingerprint> values, Map<String, String> lengths, TreeSet<String> volatileFields, Map<String, String> clocks) {
        public Answers {
            clocks = Map.copyOf(clocks);
            values = Map.copyOf(values);
            lengths = Map.copyOf(lengths);
        }

        /** Without a value fingerprint (older callers and tests): only status and field names are compared. */
        public Answers(TreeSet<String> statuses, TreeSet<String> fields, boolean json, int failed) {
            this(statuses, fields, json, failed, Map.of(), Map.of(), new TreeSet<>());
        }

        public Answers(TreeSet<String> statuses, TreeSet<String> fields, boolean json, int failed, Map<String, Fingerprint> values,
                       Map<String, String> lengths, TreeSet<String> volatileFields) {
            this(statuses, fields, json, failed, values, lengths, volatileFields, Map.of());
        }

        /** The same answers with {@code paths} not compared. */
        public Answers without(Set<String> paths) {
            if (paths.isEmpty()) return this;
            Map<String, Fingerprint> kept = new TreeMap<>(values);
            kept.keySet().removeAll(paths);
            TreeSet<String> vol = new TreeSet<>(volatileFields);
            vol.addAll(paths);
            return new Answers(statuses, fields, json, failed, kept, lengths, vol, clocks);
        }

        /** Nothing at all was in the answers' bodies. */
        boolean empty() {
            return fields.isEmpty() && values.isEmpty() && lengths.isEmpty() && volatileFields.isEmpty();
        }

        /** False when only the status and field names could be compared: every value differed between two answers of the same code. */
        public boolean comparable() {
            return !values.isEmpty() || json && !lengths.isEmpty();
        }

        public Map<String, Object> toJson() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("status", String.join(", ", statuses));
            m.put("fieldCount", fields.size());
            m.put("valuesCompared", values.size());
            if (!volatileFields.isEmpty()) m.put("volatileFieldCount", volatileFields.size());
            m.put("json", json);
            if (failed > 0) m.put("noAnswer", failed);
            return m;
        }

        /** At least one answer wanted a login from the logged-in person. */
        public boolean asks() {
            return statuses.contains(ASKS);
        }

        /** Every answer was a success or a redirect. */
        public boolean working() {
            return !statuses.isEmpty() && Set.of("2xx", "3xx").containsAll(statuses);
        }

        /** The request itself is wrong (body, login, id) or nobody answers: its times would say nothing about the page. */
        public boolean rejected() {
            return !statuses.isEmpty() && Set.of("4xx", "no answer").containsAll(statuses);
        }

        /** One hash of everything compared: lets two runs be matched without keeping any value. */
        public String baselineHash() {
            StringBuilder sb = new StringBuilder(String.join(",", statuses)).append('|').append(String.join(",", fields));
            new TreeMap<>(lengths).forEach((k, v) -> sb.append('|').append(k).append('#').append(v));
            new TreeMap<>(values).forEach((k, v) -> sb.append('|').append(k).append('=').append(v.ordered()));
            return sha(sb.toString()).substring(0, 16);
        }
    }

    /** Before vs after. */
    public record Diff(boolean same, String line, List<String> missing, List<String> added,
                       List<String> rowCountChanged, List<String> orderChanged, List<String> valuesChanged) {
        public Diff {
            missing = List.copyOf(missing);
            added = List.copyOf(added);
            rowCountChanged = List.copyOf(rowCountChanged);
            orderChanged = List.copyOf(orderChanged);
            valuesChanged = List.copyOf(valuesChanged);
        }

        public Diff(boolean same, String line, List<String> missing, List<String> added) {
            this(same, line, missing, added, List.of(), List.of(), List.of());
        }

        public Map<String, Object> toJson() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("same", same);
            m.put("summary", line);
            if (!missing.isEmpty()) m.put("missingFields", missing);
            if (!added.isEmpty()) m.put("newFields", added);
            if (!rowCountChanged.isEmpty()) m.put("rowCountChanged", rowCountChanged);
            if (!orderChanged.isEmpty()) m.put("orderChanged", orderChanged);
            if (!valuesChanged.isEmpty()) m.put("valuesChanged", valuesChanged);
            return m;
        }
    }

    /** The status of an answer that wants a login from somebody who is logged in: never the same as the page itself. */
    static final String ASKS = "asks for a login";

    /** The logged-in person who opens the page. */
    public interface Visit {
        void apply(HttpRequest.Builder request, URI to);

        /** Whether the page wants a login although the login still works. When it doesn't, nothing can be compared. */
        boolean asks(int status, java.net.http.HttpHeaders headers, byte[] body) throws LoginLostException;
    }

    public static Answers check(String baseUrl, String method, String path, byte[] body) {
        return check(baseUrl, method, path, body, ignoredFromEnv(System.getenv()));
    }

    /**
     * The answers of an app that has just started. Many apps answer their health page before their data is loaded,
     * and answers taken then would make every later answer look like a change. So this waits, at most
     * {@code maxWait}, until the page answers without an error and twice the same.
     */
    public static Answers settled(String baseUrl, String method, String path, byte[] body, Set<String> ignored, Duration maxWait) {
        try {
            return settled(baseUrl, method, path, body, ignored, maxWait, null);
        } catch (LoginLostException e) {
            throw new IllegalStateException(e); // nobody is logged in
        }
    }

    /** {@code visit}: who opens the page; null: nobody. */
    public static Answers settled(String baseUrl, String method, String path, byte[] body, Set<String> ignored, Duration maxWait, Visit visit)
            throws LoginLostException {
        long until = System.nanoTime() + maxWait.toNanos();
        Answers last = check(baseUrl, method, path, body, ignored, visit);
        while (System.nanoTime() < until) {
            try {
                Thread.sleep(SETTLE_PAUSE.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return last;
            }
            if (last.asks()) return last; // it doesn't wait for data
            Answers next = check(baseUrl, method, path, body, ignored, visit);
            if (next.working() && compare(last, next).same()) return next;
            last = next;
        }
        return last;
    }

    /** The extra names or paths in {@value #IGNORE_ENV}, if any. */
    public static Set<String> ignoredFromEnv(Map<String, String> env) {
        String v = env == null ? null : env.get(IGNORE_ENV);
        if (v == null || v.isBlank()) return Set.of();
        TreeSet<String> s = new TreeSet<>();
        for (String p : v.split(",")) if (!p.isBlank()) s.add(p.strip());
        return s;
    }

    public static Answers check(String baseUrl, String method, String path, byte[] body, Set<String> ignored) {
        try {
            return check(baseUrl, method, path, body, ignored, null);
        } catch (LoginLostException e) {
            throw new IllegalStateException(e); // nobody is logged in
        }
    }

    private static Answers check(String baseUrl, String method, String path, byte[] body, Set<String> ignored, Visit visit) throws LoginLostException {
        HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(TIMEOUT).followRedirects(HttpClient.Redirect.NEVER).build();
        TreeSet<String> statuses = new TreeSet<>();
        TreeSet<String> fields = new TreeSet<>();
        boolean json = true;
        int failed = 0;
        List<Shape> shapes = new ArrayList<>();
        for (int i = 0; i < TIMES; i++) {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl.replaceAll("/+$", "") + path)).timeout(TIMEOUT);
            if (body != null && !method.equals("GET")) {
                b.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofByteArray(body));
            } else {
                b.method(method, HttpRequest.BodyPublishers.noBody());
            }
            if (visit != null) visit.apply(b, URI.create(baseUrl.replaceAll("/+$", "") + path));
            try {
                HttpResponse<InputStream> r = http.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
                statuses.add((r.statusCode() / 100) + "xx");
                byte[] bytes;
                String rest;
                try (InputStream in = r.body()) {
                    bytes = in.readNBytes(MAX_BODY);
                    rest = restOf(in);
                }
                if (visit != null && visit.asks(r.statusCode(), r.headers(), bytes)) {
                    statuses.add(ASKS);
                    continue;
                }
                if (bytes.length == 0) continue;
                JsonNode tree = rest == null ? json(bytes) : null;
                if (tree != null) {
                    names(tree, "", fields);
                    shapes.add(shape(tree));
                } else {
                    json = false;
                    Shape text = textShape(bytes);
                    if (rest != null) text.leaves().put("the rest of a large answer", List.of(rest));
                    shapes.add(text);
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
        return summarize(statuses, fields, json, failed, shapes, ignored);
    }

    /** The answer as JSON when all of it is one JSON value, else null. */
    static JsonNode json(byte[] bytes) {
        try {
            return WHOLE_JSON.readTree(bytes);
        } catch (IOException notJson) {
            return null;
        }
    }

    /** A hash of what is left to read; null when nothing is. */
    static String restOf(InputStream in) throws IOException {
        try {
            MessageDigest d = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[64 * 1024];
            boolean any = false;
            for (int n; (n = in.read(buffer)) > 0; any = true) d.update(buffer, 0, n);
            return any ? HexFormat.of().formatHex(d.digest()) : null;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The values and array lengths of one answer, per path, as hashes in document order. */
    record Shape(Map<String, List<String>> leaves, Map<String, List<Integer>> lengths, Map<String, String> clocks) {
        Shape(Map<String, List<String>> leaves, Map<String, List<Integer>> lengths) {
            this(leaves, lengths, Map.of());
        }
    }

    private static final String MONTH = "(?:jan|feb|mar|apr|may|jun|jul|aug|sep|sept|oct|nov|dec)[a-z]*\\.?";
    /** A time of day, a date, or "3 minutes ago". */
    private static final Pattern CLOCK = Pattern.compile("(?i)\\b\\d{1,2}:\\d{2}(?::\\d{2}(?:\\.\\d+)?)?(?:\\s*[ap]\\.?m\\b\\.?)?"
            + "|\\b\\d{4}-\\d{2}-\\d{2}(?:T\\d{2}:\\d{2}(?::\\d{2}(?:\\.\\d+)?)?)?|\\b\\d{1,2}[/.]\\d{1,2}[/.]\\d{4}\\b"
            + "|\\b\\d{1,2}(?:st|nd|rd|th)?\\s+" + MONTH + "\\s+\\d{4}\\b|\\b" + MONTH + "\\s+\\d{1,2}(?:st|nd|rd|th)?,?\\s+\\d{4}\\b"
            + "|\\b\\d+\\s+(?:second|minute|hour|day)s?\\s+ago\\b");

    /**
     * The lines of a page that differ between {@code a} and {@code b} only in a time or a date. That alone doesn't make a
     * line a clock: a fix can show a wrong date. It is one when two runs of the same code, one after the other, differ so.
     */
    public static Set<String> clockOnly(Answers a, Answers b) {
        TreeSet<String> out = new TreeSet<>();
        a.values().forEach((p, v) -> {
            Fingerprint w = b.values().get(p);
            String clock = a.clocks().get(p);
            if (w != null && !w.equals(v) && clock != null && clock.equals(b.clocks().get(p))) out.add(p);
        });
        return out;
    }

    static final int MAX_LINES = 20_000;
    private static final String TEXT_LINE = "text line ";
    private static final String TEXT_LINES = "text lines";

    /** A tag or a script setting that holds a security token. Such a token is new for every visit and says nothing about the page. */
    private static final String TOKEN_NAME = "(?:csrfmiddlewaretoken|csrf[_-]?token|x-csrf-?token|_csrf(?:_token)?|authenticity_token|_token|__RequestVerificationToken)";
    private static final Pattern TOKEN_TAG = Pattern.compile("(?i)<(?:input|meta)\\b[^>]*\\b(?:name|id)\\s*=\\s*([\"']?)" + TOKEN_NAME + "\\1(?=[\\s/>])[^>]*>");
    private static final Pattern TOKEN_VALUE = Pattern.compile("(?i)(\\b(?:value|content)\\s*=\\s*)(?:\"[^\"]+\"|'[^']+')");
    private static final Pattern TOKEN_SETTING = Pattern.compile("(?i)([\"']" + TOKEN_NAME + "[\"']\\s*[:,]\\s*)(?:\"[^\"]+\"|'[^']+')");
    private static final Pattern NONCE = Pattern.compile("(?i)(<(?:script|style|link)\\b[^>]*\\bnonce\\s*=\\s*)(?:\"[^\"]+\"|'[^']+')");

    /** The page with every known security token replaced by the same word; an empty token stays empty, so losing it is a change. */
    public static String withoutTokens(String page) {
        String s = TOKEN_TAG.matcher(page).replaceAll(m -> Matcher.quoteReplacement(TOKEN_VALUE.matcher(m.group()).replaceAll("$1\"token\"")));
        return NONCE.matcher(TOKEN_SETTING.matcher(s).replaceAll("$1\"token\"")).replaceAll("$1\"token\"");
    }

    /**
     * An answer that is not JSON (an HTML page), line by line: a line that differs between two answers of the same code
     * (a time) is volatile, the others are compared. Known security tokens are taken out first.
     */
    static Shape textShape(byte[] bytes) {
        Map<String, List<String>> leaves = new TreeMap<>();
        for (byte b : bytes) {
            if (b != 0) continue;
            leaves.put("content", List.of(sha(HexFormat.of().formatHex(bytes)))); // a picture or another file
            return new Shape(leaves, Map.of());
        }
        String[] lines = withoutTokens(new String(bytes, StandardCharsets.UTF_8)).split("\\R", -1);
        Map<String, String> clocks = new TreeMap<>();
        for (int i = 0; i < Math.min(lines.length, MAX_LINES); i++) {
            String line = lines[i].strip();
            leaves.put(TEXT_LINE + (i + 1), List.of(sha(line)));
            String timeless = CLOCK.matcher(line).replaceAll("(time)");
            if (!timeless.equals(line)) clocks.put(TEXT_LINE + (i + 1), sha(timeless));
        }
        if (lines.length > MAX_LINES) {
            leaves.put("text after line " + MAX_LINES, List.of(sha(String.join("\n", java.util.Arrays.asList(lines).subList(MAX_LINES, lines.length)))));
        }
        return new Shape(leaves, Map.of(TEXT_LINES, List.of(lines.length)), clocks);
    }

    static Shape shape(JsonNode tree) {
        Map<String, List<String>> leaves = new TreeMap<>();
        Map<String, List<Integer>> lengths = new TreeMap<>();
        walk(tree, "", leaves, lengths);
        return new Shape(leaves, lengths);
    }

    private static void walk(JsonNode n, String prefix, Map<String, List<String>> leaves, Map<String, List<Integer>> lengths) {
        if (leaves.size() + lengths.size() >= MAX_FIELDS) return;
        if (n.isObject()) {
            for (Iterator<Map.Entry<String, JsonNode>> it = n.fields(); it.hasNext(); ) {
                Map.Entry<String, JsonNode> e = it.next();
                walk(e.getValue(), prefix.isEmpty() ? e.getKey() : prefix + "." + e.getKey(), leaves, lengths);
            }
        } else if (n.isArray()) {
            lengths.computeIfAbsent(prefix.isEmpty() ? "[]" : prefix, k -> new ArrayList<>()).add(n.size());
            for (JsonNode x : n) walk(x, prefix + "[]", leaves, lengths);
        } else {
            leaves.computeIfAbsent(prefix.isEmpty() ? "$" : prefix, k -> new ArrayList<>()).add(sha(canonical(n)));
        }
    }

    /** A leaf's text with numbers normalised (12, 12.0 and 1.2E1 are the same value). */
    static String canonical(JsonNode n) {
        if (n.isNumber()) {
            BigDecimal d = n.decimalValue().stripTrailingZeros();
            return "n:" + (d.signum() == 0 ? "0" : d.toPlainString());
        }
        if (n.isNull()) return "null";
        if (n.isBoolean()) return "b:" + n.asBoolean();
        return "s:" + n.asText();
    }

    /** Folds the answers into one {@link Answers}: paths that differ between the answers are volatile. */
    static Answers summarize(TreeSet<String> statuses, TreeSet<String> fields, boolean json, int failed, List<Shape> shapes,
                             Set<String> ignored) {
        Map<String, Fingerprint> values = new TreeMap<>();
        Map<String, String> lengths = new TreeMap<>();
        TreeSet<String> vol = new TreeSet<>();
        if (!shapes.isEmpty()) {
            TreeSet<String> leafPaths = new TreeSet<>();
            TreeSet<String> arrayPaths = new TreeSet<>();
            for (Shape s : shapes) {
                leafPaths.addAll(s.leaves().keySet());
                arrayPaths.addAll(s.lengths().keySet());
            }
            for (String p : leafPaths) {
                if (ignoredPath(p, ignored)) {
                    vol.add(p);
                    continue;
                }
                Fingerprint first = null;
                boolean stable = true;
                for (Shape s : shapes) {
                    Fingerprint f = fingerprint(s.leaves().get(p));
                    if (first == null) first = f;
                    else if (!first.equals(f)) stable = false;
                }
                if (stable) values.put(p, first);
                else vol.add(p);
            }
            for (String p : arrayPaths) {
                String first = null;
                boolean stable = true;
                for (Shape s : shapes) {
                    List<Integer> l = s.lengths().get(p);
                    String v = l == null ? "-" : l.toString();
                    if (first == null) first = v;
                    else if (!first.equals(v)) stable = false;
                }
                if (stable) lengths.put(p, first);
                else vol.add(p + " (length)");
            }
        }
        Map<String, String> clocks = new TreeMap<>();
        for (String p : values.keySet()) if (!shapes.isEmpty() && shapes.get(0).clocks().containsKey(p)) clocks.put(p, shapes.get(0).clocks().get(p));
        return new Answers(statuses, fields, json, failed, values, lengths, vol, clocks);
    }

    private static Fingerprint fingerprint(List<String> hashes) {
        if (hashes == null) return new Fingerprint("-", "-");
        String ordered = sha(String.join(",", hashes));
        String[] s = hashes.toArray(new String[0]);
        Arrays.sort(s);
        return new Fingerprint(ordered, sha(String.join(",", s)));
    }

    /** True when the path's last name, or the path itself, is not to be compared by value. */
    static boolean ignoredPath(String path, Set<String> ignored) {
        String clean = path.replace("[]", "");
        String last = clean.contains(".") ? clean.substring(clean.lastIndexOf('.') + 1) : clean;
        if (DEFAULT_IGNORED.contains(last)) return true;
        if (last.endsWith("Id") || last.endsWith("_id")) return true;
        return ignored != null && (ignored.contains(last) || ignored.contains(path) || ignored.contains(clean));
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

        List<String> rows = new ArrayList<>();
        for (Map.Entry<String, String> e : before.lengths().entrySet()) {
            String a = after.lengths().get(e.getKey());
            if (a != null && !a.equals(e.getValue())) rows.add(e.getKey() + " " + brief(e.getValue()) + " -> " + brief(a));
        }
        List<String> order = new ArrayList<>();
        List<String> vals = new ArrayList<>();
        for (Map.Entry<String, Fingerprint> e : before.values().entrySet()) {
            String p = e.getKey();
            if (after.volatileFields().contains(p)) continue;
            Fingerprint a = after.values().get(p);
            if (a == null) { // gone: a change, unless the missing field or row that held it is reported already
                if (!goneIsReported(p, missing, rows)) vals.add(p + " (gone)");
                continue;
            }
            if (a.ordered().equals(e.getValue().ordered())) continue;
            if (a.sorted().equals(e.getValue().sorted())) order.add(p);
            else if (!rowsExplain(p, rows)) vals.add(p);
        }

        for (String p : before.lengths().keySet()) {
            if (!after.lengths().containsKey(p) && !after.volatileFields().contains(p + " (length)") && !p.equals(TEXT_LINES)
                    && !goneIsReported(p, missing, rows)) vals.add(p + " (no list any more)");
        }
        if (before.empty() && !after.empty()) vals.add("the answer was empty before");

        if (statusSame && missing.isEmpty() && added.isEmpty() && rows.isEmpty() && order.isEmpty() && vals.isEmpty()) {
            boolean valuesChecked = !before.values().isEmpty() || !before.lengths().isEmpty();
            return new Diff(true, valuesChecked ? "same status, fields and values" : "same status and fields", missing, added);
        }
        List<String> parts = new ArrayList<>();
        if (!statusSame) parts.add("status " + String.join("/", before.statuses()) + " -> " + String.join("/", after.statuses()));
        if (!missing.isEmpty()) parts.add("missing fields: " + shown(missing));
        if (!added.isEmpty()) parts.add("new fields: " + shown(added));
        if (!rows.isEmpty()) parts.add("row count changed: " + shown(rows));
        if (!order.isEmpty()) parts.add("order changed: " + shown(order));
        if (!vals.isEmpty()) parts.add("values changed: " + shown(vals));
        return new Diff(false, "changed: " + String.join("; ", parts), missing, added, rows, order, vals);
    }

    private static boolean goneIsReported(String path, List<String> missing, List<String> rows) {
        if (path.startsWith(TEXT_LINE)) return rows.stream().anyMatch(r -> r.startsWith(TEXT_LINES + " "));
        return missing.stream().anyMatch(m -> path.equals(m) || path.startsWith(m + ".") || path.startsWith(m + "[]")) || rowsExplain(path, rows);
    }

    /** A value list under an array whose length changed is already reported as a row count change. */
    private static boolean rowsExplain(String path, List<String> rows) {
        for (String r : rows) {
            String arr = r.substring(0, r.indexOf(' '));
            if (path.startsWith(arr + "[]")) return true;
        }
        return false;
    }

    /** "[0, 0, 0, ...]" of a long list as "[50 times 0]" or its first lengths. */
    static String brief(String lengths) {
        String[] n = lengths.replaceAll("[\\[\\]]", "").split(", ");
        if (n.length <= MAX_NAMES_SHOWN) return lengths;
        if (Set.of(n[0]).containsAll(List.of(n))) return "[" + n.length + " times " + n[0] + "]";
        return "[" + String.join(", ", List.of(n).subList(0, MAX_NAMES_SHOWN)) + " and " + (n.length - MAX_NAMES_SHOWN) + " more]";
    }

    private static String shown(List<String> names) {
        List<String> s = names.subList(0, Math.min(MAX_NAMES_SHOWN, names.size()));
        return String.join(", ", s) + (names.size() > MAX_NAMES_SHOWN ? " and " + (names.size() - MAX_NAMES_SHOWN) + " more" : "");
    }

    static String sha(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
