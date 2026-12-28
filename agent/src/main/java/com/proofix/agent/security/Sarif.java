package com.proofix.agent.security;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads a scanner's SARIF 2.1 report. [SEC] Takes only the rule, its description, the file, the line and the commit id.
 * The snippet, the result's message and the commit message are never read: Gitleaks redacts the snippet but not the
 * commit message, which can hold the secret itself.
 */
final class Sarif {
    private Sarif() {}

    /** {@code commit}: the full commit id, or null for a finding in the files themselves. */
    record Hit(String rule, String description, String file, int line, String commit) {}

    private static final ObjectMapper JSON = new ObjectMapper();

    static List<Hit> read(String sarif) throws ScanException {
        JsonNode root;
        try {
            root = JSON.readTree(sarif);
        } catch (JsonProcessingException e) {
            throw new ScanException("the scanner's report is not valid JSON"); // no cause: it can quote the report
        }
        if (root == null || !root.path("runs").isArray() || root.path("runs").isEmpty()) {
            throw new ScanException("the scanner's report has no runs");
        }
        List<Hit> out = new ArrayList<>();
        for (JsonNode run : root.path("runs")) {
            Map<String, String> rules = new HashMap<>();
            for (JsonNode r : run.path("tool").path("driver").path("rules")) {
                rules.put(r.path("id").asText(), r.path("shortDescription").path("text").asText(""));
            }
            for (JsonNode r : run.path("results")) {
                String rule = r.path("ruleId").asText("");
                JsonNode where = r.path("locations").path(0).path("physicalLocation");
                String file = where.path("artifactLocation").path("uri").asText("").replace('\\', '/');
                if (rule.isEmpty() || file.isEmpty()) {
                    throw new ScanException("the scanner's report has a finding without a rule or a file");
                }
                String commit = r.path("partialFingerprints").path("commitSha").asText("");
                out.add(new Hit(rule, rules.getOrDefault(rule, ""), file, where.path("region").path("startLine").asInt(0),
                        commit.matches("[0-9a-f]{40,64}") ? commit : null));
            }
        }
        return out;
    }
}
