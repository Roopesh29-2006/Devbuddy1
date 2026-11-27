package com.proofix.agent.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.genai.types.FunctionDeclaration;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * What the Gemini API accepts in a function declaration, checked on its JSON form, so a schema
 * Gemini would refuse with HTTP 400 is caught by a unit test instead of on a real run:
 * <ul>
 *   <li>name {@code [a-zA-Z_][a-zA-Z0-9_]{0,63}}, non-empty description;</li>
 *   <li>a tool without parameters has no {@code parameters} at all;</li>
 *   <li>every OBJECT has non-empty {@code properties}; {@code required} names only those;</li>
 *   <li>every ARRAY has {@code items};</li>
 *   <li>no anyOf/oneOf/allOf, default, nullable, example(s), and no null values;</li>
 *   <li>types STRING, NUMBER, INTEGER, BOOLEAN, ARRAY, OBJECT only; enum only on STRING;</li>
 *   <li>at most {@link #MAX_DEPTH} OBJECT levels nested (our own conservative bound; submit_report has 3).</li>
 * </ul>
 */
public final class DeclarationRules {
    private DeclarationRules() {}

    public static final int MAX_DEPTH = 5;
    static final Pattern NAME = Pattern.compile("[a-zA-Z_][a-zA-Z0-9_]{0,63}");
    static final Set<String> TYPES = Set.of("STRING", "NUMBER", "INTEGER", "BOOLEAN", "ARRAY", "OBJECT");
    static final Set<String> SCHEMA_KEYS = Set.of("type", "description", "properties", "required", "items", "enum",
            "minimum", "maximum", "format");
    static final Set<String> FORBIDDEN = Set.of("anyOf", "oneOf", "allOf", "default", "nullable", "example", "examples");
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Every rule the declaration breaks (empty = valid). */
    public static List<String> check(FunctionDeclaration d) {
        try {
            return check(JSON.readTree(d.toJson()));
        } catch (Exception e) {
            return List.of("the declaration is not valid JSON");
        }
    }

    public static List<String> check(JsonNode d) {
        List<String> bad = new ArrayList<>();
        String name = d.path("name").asText("");
        if (!NAME.matcher(name).matches()) bad.add("name '" + name + "' is not a valid function name");
        if (d.path("description").asText("").isBlank()) bad.add(name + ": description is empty");
        noNulls(d, name, bad);
        if (d.has("parameters")) {
            JsonNode p = d.get("parameters");
            if (!"OBJECT".equals(p.path("type").asText())) bad.add(name + ": parameters must be an OBJECT");
            schema(p, name + ".parameters", 1, bad);
        }
        for (Iterator<String> it = d.fieldNames(); it.hasNext(); ) {
            String k = it.next();
            if (!Set.of("name", "description", "parameters").contains(k)) bad.add(name + ": unexpected field " + k);
        }
        return bad;
    }

    private static void schema(JsonNode s, String where, int depth, List<String> bad) {
        if (depth > MAX_DEPTH) {
            bad.add(where + ": more than " + MAX_DEPTH + " OBJECT levels nested");
            return;
        }
        for (Iterator<String> it = s.fieldNames(); it.hasNext(); ) {
            String k = it.next();
            if (FORBIDDEN.contains(k)) bad.add(where + ": " + k + " is not accepted");
            else if (!SCHEMA_KEYS.contains(k)) bad.add(where + ": unexpected field " + k);
        }
        String type = s.path("type").asText("");
        if (!TYPES.contains(type)) bad.add(where + ": type '" + type + "' is not accepted");
        if (s.has("enum") && !"STRING".equals(type)) bad.add(where + ": enum is only for STRING");
        if (s.has("enum") && (!s.get("enum").isArray() || s.get("enum").isEmpty())) bad.add(where + ": enum is empty");
        if ("OBJECT".equals(type)) {
            JsonNode props = s.get("properties");
            if (props == null || !props.isObject() || props.isEmpty()) {
                bad.add(where + ": an OBJECT needs non-empty properties");
            } else {
                for (Iterator<Map.Entry<String, JsonNode>> it = props.fields(); it.hasNext(); ) {
                    Map.Entry<String, JsonNode> e = it.next();
                    schema(e.getValue(), where + "." + e.getKey(), "OBJECT".equals(e.getValue().path("type").asText()) ? depth + 1 : depth, bad);
                }
            }
            if (s.has("required")) {
                for (JsonNode r : s.get("required")) {
                    if (props == null || !props.has(r.asText())) bad.add(where + ": required names unknown property " + r.asText());
                }
            }
        } else if (s.has("properties") || s.has("required")) {
            bad.add(where + ": properties/required only belong on an OBJECT");
        }
        if ("ARRAY".equals(type)) {
            if (!s.has("items")) bad.add(where + ": an ARRAY needs \"items\"");
            else schema(s.get("items"), where + "[]", "OBJECT".equals(s.get("items").path("type").asText()) ? depth + 1 : depth, bad);
        } else if (s.has("items")) {
            bad.add(where + ": \"items\" only belongs on an ARRAY");
        }
    }

    private static void noNulls(JsonNode n, String where, List<String> bad) {
        if (n.isNull()) {
            bad.add(where + ": null value");
            return;
        }
        if (n.isObject()) {
            for (Iterator<Map.Entry<String, JsonNode>> it = n.fields(); it.hasNext(); ) {
                Map.Entry<String, JsonNode> e = it.next();
                noNulls(e.getValue(), where + "." + e.getKey(), bad);
            }
        } else if (n.isArray()) {
            for (JsonNode x : n) noNulls(x, where, bad);
        }
    }
}
