package com.proofix.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.proofix.agent.app.FakeApp;
import com.proofix.agent.report.ReportRenderer;
import com.proofix.agent.report.ReportTool;
import com.proofix.agent.tools.CrashReporter;
import com.proofix.runner.angio.AngioPaths;
import io.reactivex.rxjava3.schedulers.Schedulers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DevBuddy's own results always show: a report refused once then accepted; the one nudge when no
 * report was asked for; the fallback block when none was shown; a crash in submit_report.
 */
class ReportFallbackChatTest {

    @TempDir
    Path tmp;

    static final String PAGE = ExperimentChatTest.PAGE;
    private FakeApp fake;
    private AngioPaths paths;
    private Path graph;
    private String output;

    @BeforeEach
    void setUp() throws Exception {
        graph = TestMap.write(tmp.resolve("map.rl"));
        paths = new AngioPaths(tmp.resolve("data"));
        fake = new FakeApp();
    }

    @AfterEach
    void tearDown() {
        if (fake.running()) fake.current().stop(Duration.ZERO);
    }

    /** The step-up and the pool experiment of the 27 Nov chat, then {@code rest}. */
    static ScriptedLlm testsThen() {
        return new ScriptedLlm()
                .call("run_stepup", Map.of("page", PAGE, "levels", List.of(25, 50), "secondsPerLevel", 20))
                .call("run_experiment", Map.of("page", PAGE, "setting", "database connection pool size", "value", 50));
    }

    private int chat(ScriptedLlm model, Consumer<String> fault) {
        FakeClock clock = new FakeClock();
        ScriptedExecutor executor = new ScriptedExecutor(clock, users -> ScriptedExecutor.result(1000L * users, 0, 0, 420, 1137));
        executor.onLevel = (users, id) -> {
            try {
                TestMap.addRun(graph, executor.calls() == 1 ? TestMap.freshLevel(id, users) : ExperimentChatTest.experimentRun(id, users));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        PrintStream ps = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        ChatMain.Environment env = new ChatMain.Environment(Map.of("GOOGLE_API_KEY", ChatFlowTest.KEY)::get,
                new BufferedReader(new StringReader("Can checkout handle 50 users within 500 ms?\ny\ny\n\n")), ps, ps, clock, paths,
                name -> model, clock::advance, executor, Schedulers.computation(), fake.host(Map.of("PATH", "/bin"), new ArrayList<>()),
                fault);
        int code = ChatMain.run(new String[] {"chat", "--graph", graph.toString(), "--base-url", fake.baseUrl(), "--target-p95-ms",
                "500", "--app-start", "run-app -PoolSize {pool_size}"}, env);
        output = bytes.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
        return code;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> entries() throws Exception {
        try (Stream<Path> s = Files.list(paths.root().resolve("chats"))) {
            Path f = s.filter(p -> p.toString().endsWith(".json")).findFirst().orElseThrow();
            return (List<Map<String, Object>>) new ObjectMapper().readValue(f.toFile(), Map.class).get("entries");
        }
    }

    private long checks(String kind) throws Exception {
        return entries().stream().filter(e -> "check".equals(e.get("type")) && kind.equals(e.get("kind"))).count();
    }

    /** A report the checker sends back: a status that is neither measured nor hypothesis. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> badReport() {
        Map<String, Object> a = new HashMap<>(ExperimentChatTest.report());
        Map<String, Object> rc = new HashMap<>((Map<String, Object>) a.get("rootCause"));
        rc.put("status", "sure");
        a.put("rootCause", rc);
        return a;
    }

    @Test
    void refusedOnceThenTheLastTryIsAcceptedWithTheCodesExperimentSection() throws Exception {
        ScriptedLlm model = testsThen().call("submit_report", badReport()).call("submit_report", ExperimentChatTest.report())
                .reply("The report is above.");
        assertEquals(ChatMain.OK, chat(model, null), output);
        assertTrue(output.contains("Target not met - POST /checkout"), output);
        assertTrue(output.contains(ReportRenderer.EXPERIMENT + "\n  database connection pool size = 50 (was 10): QUEUE_MOVED"), output);
        assertFalse(output.contains(ReportRenderer.NO_CHECKED_REPORT), output);
        assertTrue(output.contains("\nDevBuddy> The report is above.\n"), "a normal reply, not labelled: " + output);
        assertEquals(0, checks("nudge"));
    }

    @Test
    void noSubmitReportGetsExactlyOneNudgeAndThenTheReportShows() throws Exception {
        ScriptedLlm model = testsThen().reply("Checkout is slow.")
                .call("submit_report", ExperimentChatTest.report()).reply("See the report above.");
        assertEquals(ChatMain.OK, chat(model, null), output);
        assertEquals(0, model.left());
        assertEquals(1, checks("nudge"));
        assertTrue(ScriptedLlm.contentsText(model.requests.get(3)).contains(ChatSession.NUDGE), "the nudge went to the model");
        assertFalse(output.contains(ChatSession.NUDGE), "never shown to the person: " + output);
        assertTrue(output.contains("Target not met - POST /checkout"), output);
        assertFalse(output.contains(ReportRenderer.NO_CHECKED_REPORT), output);
    }

    @Test
    void aModelThatIgnoresTheNudgeGetsDevBuddysOwnResultsThenItsReplyLabelled() throws Exception {
        ScriptedLlm model = testsThen().reply("Here is my complete performance report: the pool is too small.")
                .reply("Still no structured report.");
        assertEquals(ChatMain.OK, chat(model, null), output);
        assertEquals(1, checks("nudge"), "one nudge, no more");
        int block = output.indexOf(ReportRenderer.NO_CHECKED_REPORT);
        assertTrue(block > 0, output);
        String rest = output.substring(block);
        assertTrue(rest.startsWith(ReportRenderer.NO_CHECKED_REPORT + "\n" + ReportRenderer.VERDICT_HEADING + "\n  Does not meet the target "
                + "(slowest 5% under 500 ms) at any level tested; at 25 users: 1137 ms.\n" + ReportRenderer.EXPERIMENT
                + "\n  database connection pool size = 50 (was 10): QUEUE_MOVED\n"), rest);
        assertTrue(rest.contains(ReportRenderer.NOT_SHOWN + "\n" + com.proofix.agent.app.FullSpeed.line() + "\n\n" + ChatSession.NOT_CHECKED + "\nDevBuddy> Here is my complete "
                + "performance report: the pool is too small.\n\nStill no structured report."), rest);
        assertFalse(output.contains("Root cause ("), "no root cause from the model: " + output);
        assertEquals(1, entries().stream().filter(e -> "fallback".equals(e.get("type"))).count());
        for (var e : entries()) {
            if (List.of("fallback", "tool_result").contains(e.get("type"))) assertEquals(com.proofix.agent.app.FullSpeed.status(), e.get("fullSpeed"), "saved: " + e.get("type"));
        }
    }

    @Test
    void aCrashInSubmitReportIsAPlainLineALogNoMoreChecksAndTheFallback() throws Exception {
        ScriptedLlm model = testsThen().call("submit_report", ExperimentChatTest.report())
                .call("submit_report", ExperimentChatTest.report()).reply("Sorry, the report failed.");
        List<Integer> calls = new ArrayList<>();
        assertEquals(ChatMain.OK, chat(model, tool -> {
            if (tool.equals("submit_report")) {
                calls.add(1);
                if (calls.size() == 1) throw new NullPointerException("injected");
            }
        }), output);
        String rel = Path.of("logs", "").toString();
        assertTrue(output.contains("DevBuddy hit a bug while checking the report. Details saved to " + rel), output);
        assertFalse(output.contains("NullPointerException"), output);
        try (Stream<Path> s = Files.list(paths.root().resolve("logs"))) {
            String log = Files.readString(s.findFirst().orElseThrow());
            assertTrue(log.contains("tool submit_report\njava.lang.NullPointerException: injected\n    at "), log);
        }
        List<String> results = new ArrayList<>();
        for (var r : model.requests) results.add(new ObjectMapper().writeValueAsString(ScriptedLlm.lastToolResult(r)));
        assertTrue(results.contains("{\"error\":\"internal\",\"note\":\"" + CrashReporter.INTERNAL_NOTE + "\"}"), results.toString());
        assertTrue(results.contains("{\"accepted\":false,\"note\":\"" + ReportTool.ALREADY_FINAL + "\"}"), "no second check: " + results);
        for (String r : results) assertFalse(r.contains("Exception") || r.contains("    at "), r);
        assertTrue(output.contains(ReportRenderer.NO_CHECKED_REPORT), output);
        assertTrue(output.contains(ChatSession.NOT_CHECKED + "\nDevBuddy> Sorry, the report failed."), output);
        assertEquals(0, checks("nudge"), "submit_report was called: no nudge");
        assertEquals(1, checks("crash"));
    }
}
