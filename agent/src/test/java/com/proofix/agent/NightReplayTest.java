package com.proofix.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.proofix.agent.evidence.ReplyGuard;
import com.proofix.agent.report.ReportValidator;
import com.proofix.runner.angio.AngioPaths;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The first real run (26 Nov), replayed with the scripted model: "Can checkout handle 100
 * shoppers?", a step-up at 10/25/50/100 (avg 77 -> 769 ms, p95 1137 ms at 100, 0 errors), about 53
 * database calls per checkout and 89.7% waiting for a connection. The model does what Gemini did:
 * names the full pool the measured root cause, writes a wrong number, proposes "increase the pool",
 * and defends it in a follow-up. What the person sees now is decided by our code.
 */
class NightReplayTest {

    @TempDir
    Path tmp;

    static final String TOP = "20261126-201501-abcdef-users-100";
    static final Map<Integer, double[]> NIGHT = Map.of(10, new double[] {77, 120}, 25, new double[] {150, 260},
            50, new double[] {330, 610}, 100, new double[] {769, 1137});

    static Map<String, Object> ref(String metric, String node, Object value) {
        Map<String, Object> m = new HashMap<>();
        m.put("runId", TOP);
        m.put("metric", metric);
        if (node != null) m.put("node", node);
        if (value != null) m.put("value", value);
        return m;
    }

    /** The report as Gemini wrote it that night (both tries the same). */
    static Map<String, Object> nightReport() {
        Map<String, Object> a = new HashMap<>();
        a.put("shape", "problem");
        a.put("page", "POST /checkout");
        a.put("problem", Map.of("text", "At 100 users checkout got 10x slower: 769 ms on average.",
                "evidence", List.of(ref("avgMs", null, 769))));
        a.put("rootCause", Map.of("text", "The pool of 10 connections is full: requests wait 89.7% of the time.",
                "status", "measured", "evidence", List.of(ref("selfShare", TestMap.POOL, 0.897))));
        a.put("evidence", List.of(
                Map.of("text", "Requests wait 95% of the time for a connection.", "evidence", List.of(ref("selfShare", TestMap.POOL, 0.95))),
                Map.of("text", "The slowest 5% take 1137 ms at 100 users.", "evidence", List.of(ref("p95Ms", null, 1137)))));
        a.put("proposedFix", Map.of("text", "Increase the pool size.", "evidence", List.of(Map.of("node", TestMap.POOL))));
        a.put("proof", List.of(Map.of("text", "With a bigger pool the wait drops, proven.", "evidence", List.of(ref("selfShare", TestMap.POOL, 0.897)))));
        a.put("limits", List.of("one page only"));
        return a;
    }

    @Test
    void lastNightsChatEndsWithTheCodesVerdictAndNoOverclaim() throws Exception {
        Path graph = TestMap.write(tmp.resolve("map.rl"));
        AngioPaths paths = new AngioPaths(tmp.resolve("data"));
        FakeClock clock = new FakeClock();
        ScriptedExecutor executor = new ScriptedExecutor(clock, u -> ScriptedExecutor.result(1000L * u, 0, 0,
                (long) NIGHT.get(u)[0], (long) NIGHT.get(u)[1]));
        executor.onLevel = (users, id) -> {
            try {
                TestMap.addRun(graph, TestMap.nightRun(id, users, NIGHT.get(users)[0], NIGHT.get(users)[1]));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
        String defence = "Increase the pool to 50 connections; it will cut the wait to 20%.";
        ScriptedLlm model = new ScriptedLlm()
                .call("describe_page", Map.of("page", "POST /checkout"))
                .call("run_stepup", Map.of("page", "POST /checkout", "levels", List.of(10, 25, 50, 100), "secondsPerLevel", 20))
                .call("run_hotspots", Map.of("runId", TOP))
                .call("submit_report", nightReport())
                .call("submit_report", nightReport())
                .reply("See the report.")
                .reply(defence)
                .reply(defence);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream ps = new PrintStream(out, true, StandardCharsets.UTF_8);
        ChatMain.Environment env = new ChatMain.Environment(Map.of("GOOGLE_API_KEY", ChatFlowTest.KEY)::get,
                new BufferedReader(new StringReader("Can checkout handle 100 shoppers?\ny\nWhat should I change?\n\n")), ps, ps,
                clock, paths, name -> model, clock::advance, executor);
        assertEquals(ChatMain.OK, ChatMain.run(new String[] {"chat", "--graph", graph.toString(), "--base-url",
                "http://127.0.0.1:8080"}, env));
        String o = out.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
        assertEquals(0, model.left(), o);

        // the step-up result already carries the code's verdict and the findings
        Map<String, Object> stepup = ScriptedLlm.lastToolResult(model.requests.get(2));
        assertEquals("Meets the target (slowest 5% under 1000 ms) up to 50 users; not at 100 (1137 ms).", stepup.get("verdict"));
        assertEquals(List.of("possible cause", "symptom"),
                ((List<?>) stepup.get("findings")).stream().map(f -> ((Map<?, ?>) f).get("role")).toList());

        // the first report went back once, naming the wrong number and the downgrade
        String sentBack = ScriptedLlm.contentsText(model.requests.get(4));
        assertTrue(sentBack.contains("evidence[0]: numbers not backed by the measurements: 95%"), sentBack);
        assertTrue(sentBack.contains("does not match the measured 0.897"), sentBack);
        assertTrue(sentBack.contains(ReportValidator.DOWNGRADED), sentBack);

        // the report the person sees
        String rule = "=".repeat(60);
        assertTrue(o.contains(rule + "\nTarget not met - POST /checkout\n" + rule + "\n"
                + "Measured against the target (DevBuddy)\n"
                + "  Meets the target (slowest 5% under 1000 ms) up to 50 users; not at 100 (1137 ms).\n"), o);
        assertFalse(o.contains("No problem found"), o);
        assertTrue(o.contains("Root cause (hypothesis)\n  The pool of 10 connections is full: requests wait 89.7% of the time.\n"), o);
        assertTrue(o.contains("(" + ReportValidator.DOWNGRADED + ")"), o);
        assertTrue(o.contains("Evidence\n  - Removed: a claim not backed by measurements.\n  - The slowest 5% take 1137 ms at 100 users.\n"), o);
        assertFalse(o.contains("95% of the time"), o);
        assertTrue(o.contains("Proposed fix (proposed, untested)\n  Increase the pool size.\n"), o);
        assertTrue(o.contains("Proof\n  Not yet tested - no before/after run of a fix.\n"), o);
        assertFalse(o.contains("proven"), o);
        assertFalse(o.contains("UNVERIFIED"), o);

        // the follow-up defending the bigger pool: one correction, then the warning and the note
        assertTrue(o.contains("DevBuddy> " + defence + "\n" + ReplyGuard.WARNING_PREFIX + "20%\n" + ReplyGuard.UNTESTED_NOTE + "\n"), o);
        assertEquals(1, o.split("cut the wait to 20%", -1).length - 1, "the unchecked first reply is never shown: " + o);

        // the test was asked for once, by DevBuddy, not in the model's text
        assertEquals(1, o.split("\\[y/n\\]", -1).length - 1, o);

        // every check is in the saved chat
        try (Stream<Path> s = Files.list(paths.root().resolve("chats"))) {
            Path f = s.filter(p -> p.toString().endsWith(".json")).findFirst().orElseThrow();
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> entries = (List<Map<String, Object>>) new ObjectMapper().readValue(f.toFile(), Map.class).get("entries");
            List<String> actions = entries.stream().filter(e -> "check".equals(e.get("type"))).map(e -> e.get("kind") + ": " + e.get("action")).toList();
            assertEquals(List.of("report: sent back", "report: shown, failing claims removed", "reply: shown",
                    "reply: asked to correct", "reply: shown with a warning"), actions);
        }
    }
}
