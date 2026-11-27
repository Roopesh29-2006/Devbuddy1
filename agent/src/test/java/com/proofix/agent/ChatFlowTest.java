package com.proofix.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.adk.models.BaseLlm;
import com.google.genai.errors.ClientException;
import com.google.genai.errors.ServerException;
import com.proofix.agent.tools.ToolResultsAreSafeTest;
import com.proofix.runner.angio.AngioPaths;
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
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Whole chats with the scripted model through ADK's real runner and tool loop: question, read
 * tools, approval, test, report, follow-up; a declined test; the model API rate-limiting; saving,
 * --list and --resume. No real AI, no internet, no load sent (scripted executor), no waiting.
 */
class ChatFlowTest {

    @TempDir
    Path tmp;

    static final String KEY = "AIzaSyTEST-canary-key-0000000000000000";

    private Path graph;
    private AngioPaths paths;
    private FakeClock clock;
    private ScriptedExecutor executor;
    private final List<Duration> slept = new ArrayList<>();
    private ByteArrayOutputStream out;

    @BeforeEach
    void setUp() throws Exception {
        graph = TestMap.writeWithRun(tmp.resolve("map.rl"));
        paths = new AngioPaths(tmp.resolve("data"));
        clock = new FakeClock();
        executor = ScriptedExecutor.healthy(clock);
        executor.onLevel = (users, id) -> { // a fresh step-up's levels land on the map, with the saved run's numbers
            try {
                TestMap.addRun(graph, TestMap.freshLevel(id, users));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
    }

    /** The top level of the chat's first step-up up to 50 users, and up to 25. */
    static final String FRESH_50 = "20261126-201501-abcdef-users-050";
    static final String FRESH_25 = "20261126-201501-abcdef-users-025";

    private int chat(ScriptedLlm model, String typed, String... extra) {
        out = new ByteArrayOutputStream();
        PrintStream ps = new PrintStream(out, true, StandardCharsets.UTF_8);
        List<String> args = new ArrayList<>(List.of("chat"));
        args.addAll(List.of(extra));
        if (!args.contains("--list")) args.addAll(List.of("--graph", graph.toString(), "--base-url", "http://127.0.0.1:8080"));
        java.util.function.Function<String, BaseLlm> m = name -> model;
        ChatMain.Environment env = new ChatMain.Environment(Map.of("GOOGLE_API_KEY", KEY)::get,
                new BufferedReader(new StringReader(typed)), ps, ps, clock, paths, m,
                d -> {
                    slept.add(d);
                    clock.advance(d);
                }, executor);
        return ChatMain.run(args.toArray(String[]::new), env);
    }

    private String output() {
        return out.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    private Path onlyChatFile() throws Exception {
        try (Stream<Path> s = Files.list(paths.root().resolve("chats"))) {
            List<Path> files = s.filter(p -> p.toString().endsWith(".json")).toList();
            assertEquals(1, files.size(), files.toString());
            return files.get(0);
        }
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> entries() throws Exception {
        return (List<Map<String, Object>>) new ObjectMapper().readValue(onlyChatFile().toFile(), Map.class).get("entries");
    }

    private List<Object> types() throws Exception {
        return entries().stream().map(e -> e.get("type")).toList();
    }

    static Map<String, Object> healthyReport() {
        return healthyReport(FRESH_50);
    }

    static Map<String, Object> healthyReport(String run) {
        java.util.function.Function<String, Map<String, Object>> ref = metric -> Map.of("runId", run, "metric", metric);
        Map<String, Object> a = new HashMap<>();
        a.put("shape", "healthy");
        a.put("page", "POST /checkout");
        a.put("verdict", Map.of("text", "No problem found up to 50 users.", "evidence", List.of(ref.apply("users"))));
        a.put("whyItHoldsUp", List.of(Map.of("text", "0 errors at 50 users.", "evidence", List.of(ref.apply("errors")))));
        a.put("evidence", List.of(Map.of("text", "Average 420 ms.", "evidence", List.of(ref.apply("avgMs")))));
        a.put("limits", List.of("not tested above 50 users"));
        a.put("watchOuts", List.of(Map.of("text", "The connection pool wait is the largest share.",
                "evidence", List.of(Map.of("runId", run, "metric", "selfShare", "node", TestMap.POOL)))));
        return a;
    }

    @Test
    void aQuestionReadsTestsReportsAndTakesAFollowUp() throws Exception {
        ScriptedLlm model = new ScriptedLlm()
                .call("describe_page", Map.of("page", "POST /checkout"))
                .call("run_stepup", Map.of("page", "POST /checkout", "levels", List.of(10, 25, 50), "secondsPerLevel", 20))
                .call("submit_report", healthyReport())
                .reply("Checkout held up to 50 users; see the report.")
                .reply("The pool wait was 80% of the time at 50 users.");
        int code = chat(model, "Can checkout handle 50 shoppers?\ny\nWhat was the slowest part?\nexit\n");

        assertEquals(ChatMain.OK, code, output());
        String o = output();
        assertTrue(o.contains("Sent to Gemini: page and step names and test numbers. Never your source code, secrets or database contents.\n"), o);
        assertTrue(o.contains("Run a step-up test on POST /checkout: 10, 25, 50 users, 20 s each (about 1 min 19 s)? [y/n] "), o);
        assertTrue(o.contains("Testing 25 users... done: avg 14 ms, 0 errors\n"), o);
        assertTrue(o.contains("No problem found - POST /checkout"), o);
        assertTrue(o.contains("  - tested with the rate limiter on\n"), "the saved run was rate-limited: " + o);
        assertTrue(o.contains("DevBuddy> Checkout held up to 50 users; see the report.\n"), o);
        assertTrue(o.contains("DevBuddy> The pool wait was 80% of the time at 50 users.\n"), o);
        assertTrue(o.contains("Chat saved: "), o);
        assertEquals(1, executor.calls());
        assertEquals(0, model.left());

        assertEquals(List.of("user", "tool_call", "tool_result", "tool_call", "approval", "tool_result", "tool_call", "check",
                "report", "tool_result", "check", "agent", "user", "check", "agent"), types());
        Map<String, Object> approval = entries().get(4);
        assertEquals("y", approval.get("answer"));

        // what the model was sent: the instruction, the fixed tools, and no source, SQL or paths
        var first = model.requests.get(0);
        assertEquals(ChatSession.toolNames().stream().sorted().toList(), first.tools().keySet().stream().sorted().toList());
        assertTrue(first.getFirstSystemInstruction().orElse("").contains(DevBuddyAgent.CANNOT_MEASURE));
        for (var r : model.requests) {
            assertEquals(List.of(), ToolResultsAreSafeTest.leaks(ScriptedLlm.contentsText(r), tmp));
        }
    }

    @Test
    void aReportWithoutAFreshStepUpIsRefusedAndTheReplySaysNoVerdict() throws Exception {
        ScriptedLlm model = new ScriptedLlm()
                .call("list_runs", Map.of("page", "POST /checkout"))
                .call("submit_report", healthyReport(TestMap.RUN))
                .reply("The last saved test, on 2026-11-25 10:15, is history only.");
        assertEquals(ChatMain.OK, chat(model, "Can checkout handle 50 shoppers?\n\n"));
        String o = output();
        assertFalse(o.contains("No problem found"), "no report: " + o);
        assertTrue(o.contains("DevBuddy> " + ChatSession.NO_FRESH_TEST + " The last saved test, on 2026-11-25 10:15, is history only.\n"), o);
        String refusal = new ObjectMapper().writeValueAsString(ScriptedLlm.lastToolResult(model.requests.get(2)));
        assertTrue(refusal.contains(com.proofix.agent.report.ReportValidator.FRESH_FIRST), refusal);
        assertFalse(o.contains("Warning:"), "a date is not a measurement: " + o);
    }

    @Test
    void aDeclinedTestIsNotRunAndTheAgentContinues() throws Exception {
        ScriptedLlm model = new ScriptedLlm()
                .call("run_stepup", Map.of("page", "POST /checkout", "levels", List.of(10, 100), "secondsPerLevel", 30))
                .reply("Without that test I can only say what the saved run shows.");
        assertEquals(ChatMain.OK, chat(model, "Can checkout handle 100 shoppers?\nn\n\n"));
        assertEquals(0, executor.calls());
        String lastResult = new ObjectMapper().writeValueAsString(
                ScriptedLlm.lastToolResult(model.requests.get(model.requests.size() - 1)));
        assertTrue(lastResult.contains("\"approved\":false"), lastResult);
        assertTrue(output().contains("DevBuddy> " + ChatSession.NO_FRESH_TEST + " Without that test"), output());
        assertTrue(types().contains("approval"));
        assertEquals("n", entries().stream().filter(e -> "approval".equals(e.get("type"))).findFirst().orElseThrow().get("answer"));
    }

    @Test
    void theModelApiRateLimitingIsRetriedThenTheChatStopsCleanlyAndIsSaved() throws Exception {
        ScriptedLlm model = new ScriptedLlm();
        for (int i = 0; i < 4; i++) model.fail(new ClientException(429, "RESOURCE_EXHAUSTED", "quota"));
        int code = chat(model, "Can checkout handle 100 shoppers?\nshould not be read\n");
        assertEquals(ChatMain.MODEL_UNAVAILABLE, code);
        assertEquals(5, ChatMain.MODEL_UNAVAILABLE);
        assertEquals(List.of(Duration.ofSeconds(2), Duration.ofSeconds(4), Duration.ofSeconds(8)), slept, "3 retries, growing waits");
        String id = onlyChatFile().getFileName().toString().replace(".json", "");
        assertTrue(output().endsWith("Gemini is rate-limiting your key; your chat is saved, resume with chat --resume " + id + "\n"),
                output());
        assertFalse(output().contains("Exception"), output());
        assertEquals(List.of("user", "notice"), types());
    }

    @Test
    void aModelErrorThatClearsIsRetriedWithoutTheUserNoticing() throws Exception {
        ScriptedLlm model = new ScriptedLlm()
                .fail(new ServerException(503, "UNAVAILABLE", "busy"))
                .fail(new ClientException(429, "RESOURCE_EXHAUSTED", "quota"))
                .reply("Here is what I know.");
        assertEquals(ChatMain.OK, chat(model, "How is checkout?\n\n"));
        assertEquals(List.of(Duration.ofSeconds(2), Duration.ofSeconds(4)), slept);
        assertTrue(output().contains("DevBuddy> Here is what I know.\n"), output());
    }

    @Test
    void otherModelErrorsAreNotRetried() throws Exception {
        ScriptedLlm model = new ScriptedLlm().fail(new ClientException(400, "INVALID_ARGUMENT", "bad"));
        assertEquals(ChatMain.INTERNAL_ERROR, chat(model, "How is checkout?\n\n"));
        assertEquals(List.of(), slept);
        assertTrue(output().contains("Gemini refused the request (HTTP 400 INVALID_ARGUMENT): bad (ClientException); your chat is saved"),
                output());
    }

    @Test
    void aModelThatNeverStopsCallingToolsIsCutAtThirtyCalls() throws Exception {
        ScriptedLlm model = new ScriptedLlm();
        for (int i = 0; i < 40; i++) model.call("list_pages", Map.of());
        assertEquals(ChatMain.OK, chat(model, "List everything forever\n\n"));
        assertEquals(30, model.requests.size());
        assertTrue(output().contains("DevBuddy stopped: this question used its 30 model calls."), output());
    }

    @Test
    void aSavedChatListsAndResumesWithItsBudgetAndHoldsNoKeyOrPath() throws Exception {
        ScriptedLlm first = new ScriptedLlm()
                .call("run_stepup", Map.of("page", "POST /checkout", "levels", List.of(10, 25), "secondsPerLevel", 20))
                .call("submit_report", healthyReport(FRESH_25))
                .reply("Done for now.");
        chat(first, "Can checkout handle 25 shoppers? My notes are in C:\\Users\\arun\\notes.txt\ny\n\n");
        Path file = onlyChatFile();
        String id = file.getFileName().toString().replace(".json", "");
        String saved = Files.readString(file);
        assertFalse(saved.contains(KEY), "never the key");
        assertFalse(saved.contains("C:\\\\Users") || saved.contains("C:\\Users"), "never an absolute path");
        assertTrue(saved.contains("[path removed]"), saved);
        assertFalse(saved.contains(tmp.toString().replace("\\", "\\\\")) || saved.contains(tmp.toString()), "no temp path");
        assertFalse(saved.contains("127.0.0.1"), "no base URL");
        assertTrue(saved.contains("\"graphName\" : \"map.rl\""), saved);
        assertEquals(List.of(), ToolResultsAreSafeTest.leaks(saved.replace("[path removed]", ""), tmp));

        assertEquals(ChatMain.OK, chat(new ScriptedLlm(), "", "--list"));
        assertTrue(output().startsWith(id + "  2026-11-26 20:15 (UTC)  1 test   \"Can checkout handle 25 shoppers?"), output());

        ScriptedLlm second = new ScriptedLlm().reply("At 25 users the average was 14 ms.");
        assertEquals(ChatMain.OK, chat(second, "What did we find?\n\n", "--resume", id));
        String o = output();
        assertTrue(o.contains("--- earlier in this chat ---\nyou> Can checkout handle 25 shoppers?"), o);
        assertTrue(o.contains("No problem found - POST /checkout"), "the report is shown again: " + o);
        assertTrue(o.contains("(4 of 5 tests and "), o);
        assertTrue(o.contains("DevBuddy> At 25 users the average was 14 ms."), o);
        String sent = ScriptedLlm.contentsText(second.requests.get(0));
        assertTrue(sent.contains("Earlier in this chat"), sent);
        assertTrue(sent.contains("Tests already run in this chat: 1 of 5"), sent);
        assertTrue(sent.contains("The person's new question: What did we find?"), sent);
        assertFalse(Files.readString(file).contains(KEY));
        assertEquals(1, entries().stream().filter(e -> "report".equals(e.get("type"))).count());
    }

    @Test
    void resumingAnUnknownChatIsAClearError() {
        assertEquals(ChatMain.CHAT_STORE_ERROR, chat(new ScriptedLlm(), "", "--resume", "20990101-000000-abcd"));
        assertTrue(output().contains("chat: no saved chat 20990101-000000-abcd (see chat --list)"), output());
    }

    @Test
    void anUnreadableMapStopsBeforeAnythingIsSent() throws Exception {
        graph = tmp.resolve("missing.rl");
        ScriptedLlm model = new ScriptedLlm().reply("never");
        assertEquals(ChatMain.GRAPH_UNREADABLE, chat(model, "hello\n"));
        assertEquals(0, model.requests.size());
    }
}
