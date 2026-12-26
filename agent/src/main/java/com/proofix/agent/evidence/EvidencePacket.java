package com.proofix.agent.evidence;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The evidence packet (contract v1, {@code contract/evidence-packet.v1.schema.json}, shared with CTX//COMPILE):
 * one endpoint, one run, as JSON. Built only from numbers DevBuddy measured and verdicts its code computed; never
 * from model text. Response values never appear, only the answer check's hashes and field paths.
 */
public final class EvidencePacket {
    private EvidencePacket() {}

    public static final String SCHEMA_VERSION = "1";
    /** Where packets go when set (the MCP server points it at the project's {@code .perf/evidence}). */
    public static final String DIR_ENV = "DEVBUDDY_EVIDENCE_DIR";

    /**
     * A proof packet from {@code prove_fix}'s result map (as {@code ProveTool} returns it after a run).
     * {@code page} is "METHOD /path"; {@code runId} names the packet.
     */
    public static Map<String, Object> fromProof(Map<String, Object> result, String page, int targetP95Ms, String runId, Instant now) {
        Map<String, Object> p = header("proof", runId, now, page, "devbuddy prove_fix");
        p.put("targetP95Ms", targetP95Ms);
        Map<String, Object> repo = new LinkedHashMap<>();
        if (result.get("after") instanceof String s) repo.put("commit", s);
        if (result.get("ref") instanceof String s) repo.put("branch", s);
        if (!repo.isEmpty()) p.put("repo", repo);
        List<Integer> users = new ArrayList<>();
        List<Map<String, Object>> levels = new ArrayList<>();
        if (result.get("afterLevels") instanceof List<?> al) {
            for (Object o : al) {
                if (!(o instanceof Map<?, ?> m)) continue;
                Map<String, Object> l = new LinkedHashMap<>();
                copy(m, l, "users", "requests", "avgMs", "p95Ms", "errors", "errorsByClass", "runId");
                levels.add(l);
                if (m.get("users") instanceof Number n) users.add(n.intValue());
            }
        }
        if (!users.isEmpty()) p.put("loadProfile", Map.of("levels", users));
        p.put("levels", levels);

        Map<String, Object> correctness = new LinkedHashMap<>();
        if (result.get("baselineHash") instanceof String h) correctness.put("baselineHash", h);
        correctness.put("sampleCount", com.proofix.agent.proof.AnswerCheck.TIMES);
        if (result.get("answersDiff") instanceof Map<?, ?> d) {
            for (Map.Entry<?, ?> e : d.entrySet()) correctness.put(String.valueOf(e.getKey()), e.getValue());
        }
        p.put("correctness", correctness);

        Map<String, Object> tests = new LinkedHashMap<>();
        if (result.get("testsBefore") instanceof Map<?, ?> tb && tb.get("summary") != null) tests.put("before", String.valueOf(tb.get("summary")));
        if (result.get("testsAfter") instanceof Map<?, ?> ta && ta.get("summary") != null) tests.put("after", String.valueOf(ta.get("summary")));
        if (!tests.isEmpty()) p.put("tests", tests);

        Map<String, Object> verdict = new LinkedHashMap<>();
        verdict.put("result", result.getOrDefault("result", "NOT COMPARED"));
        if (result.get("what") instanceof String w) verdict.put("ref", w);
        copy(result, verdict, "comparedAtUsers", "beforeP95Ms", "afterP95Ms", "broke", "summary", "lines");
        p.put("verdict", verdict);
        return p;
    }

    /** The fields every packet has; {@code producer}: the command that wrote it. */
    public static Map<String, Object> header(String kind, String runId, Instant now, String page, String producer) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("schemaVersion", SCHEMA_VERSION);
        p.put("kind", kind);
        p.put("runId", runId);
        p.put("createdAt", now.toString());
        p.put("producer", producer);
        p.put(com.proofix.agent.app.FullSpeed.FIELD, com.proofix.agent.app.FullSpeed.status());
        int sp = page.indexOf(' ');
        p.put("endpoint", Map.of("method", sp > 0 ? page.substring(0, sp) : "GET", "path", sp > 0 ? page.substring(sp + 1) : page));
        return p;
    }

    private static void copy(Map<?, ?> from, Map<String, Object> to, String... keys) {
        for (String k : keys) if (from.get(k) != null) to.put(k, from.get(k));
    }

    /** The folder packets go to: {@value #DIR_ENV} when set, else {@code <dataRoot>/evidence}. */
    public static Path dir(Map<String, String> env, Path dataRoot) {
        String d = env == null ? null : env.get(DIR_ENV);
        return d != null && !d.isBlank() ? Path.of(d) : dataRoot.resolve("evidence");
    }

    /** Writes the packet as {@code <runId>-<method>-<path>.json} and returns the file. */
    public static Path write(Path dir, Map<String, Object> packet) throws IOException {
        Files.createDirectories(dir);
        Map<?, ?> ep = (Map<?, ?>) packet.get("endpoint");
        String name = (packet.get("runId") + "-" + ep.get("method") + "-" + ep.get("path")).replaceAll("[^A-Za-z0-9._-]+", "_") + ".json";
        Path f = dir.resolve(name);
        new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT).writeValue(f.toFile(), packet);
        return f;
    }
}
