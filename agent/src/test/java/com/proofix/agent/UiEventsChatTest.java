package com.proofix.agent;

import com.proofix.agent.app.FakeApp;
import com.proofix.agent.ui.PageDriver;
import com.proofix.runner.angio.AngioPaths;
import io.reactivex.rxjava3.schedulers.Schedulers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A scripted chat in page mode: the events in order, approvals only from the page, a reconnect replays everything. */
class UiEventsChatTest {

    @TempDir
    Path tmp;

    FakeApp fake;
    ScriptedExecutor executor;
    ByteArrayOutputStream terminal = new ByteArrayOutputStream();

    @AfterEach
    void tearDown() {
        if (fake != null && fake.running()) fake.current().stop(Duration.ZERO);
    }

    PageDriver start(ScriptedLlm model) throws Exception {
        Path graph = TestMap.write(tmp.resolve("map.rl"));
        AngioPaths paths = new AngioPaths(tmp.resolve("data"));
        FakeClock clock = new FakeClock();
        fake = new FakeApp();
        executor = new ScriptedExecutor(clock, users -> ScriptedExecutor.result(1000L * users, 0, 0, 420, 1137));
        executor.liveSnapshots = true; // one numbers-so-far snapshot per level, as the real one sends every second
        executor.onLevel = (users, id) -> {
            try {
                TestMap.addRun(graph, TestMap.freshLevel(id, users));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
        PrintStream ps = new PrintStream(terminal, true, StandardCharsets.UTF_8);
        PageDriver page = new PageDriver();
        ChatMain.Environment env = new ChatMain.Environment(Map.of("GOOGLE_API_KEY", ChatFlowTest.KEY)::get,
                new BufferedReader(new StringReader("y\ny\ny\n")), ps, ps, clock, paths, name -> model, clock::advance, executor,
                Schedulers.computation(), fake.host(new HashMap<>(Map.of("PATH", "/bin")), new ArrayList<>()), null, tmp, page.browser());
        return page.start(() -> ChatMain.run(new String[] {"chat", "--graph", graph.toString(), "--base-url", fake.baseUrl(),
                "--target-p95-ms", "500", "--app-start", "run-app", "--ui"}, env));
    }

    String terminal() {
        return terminal.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    @Test
    void aYesInThePageRunsTheTestAndTheEventsComeInOrder() throws Exception {
        ScriptedLlm model = new ScriptedLlm()
                .call("run_stepup", Map.of("page", "POST /checkout", "levels", List.of(25, 50), "secondsPerLevel", 20))
                .call("submit_report", ProofChatTest.report(false))
                .reply("The report is above.");
        try (PageDriver page = start(model)) {
            Map<String, Object> config = page.next("config");
            assertEquals("slowest 5% under 500 ms", config.get("target"));
            assertEquals(5, config.get("testsLeft"));
            assertTrue(page.next("notice").get("text").toString().startsWith("DevBuddy will start your app"));
            page.ask("Can checkout handle 50 users within 500 ms?");
            assertEquals("Can checkout handle 50 users within 500 ms?", page.next("user").get("text"));
            Map<String, Object> approval = page.next("approval");
            assertEquals("test", approval.get("kind"));
            assertEquals("Run a step-up test on POST /checkout: 25, 50 users, 20 s each (about 56 s)? [y/n]", approval.get("question"));
            assertEquals(0, executor.calls(), "nothing runs before the answer");
            assertTrue(page.approve(approval.get("id"), true).body().contains("\"accepted\":true"));
            assertTrue(page.approve(approval.get("id"), false).body().contains("\"accepted\":false"), "a second answer is ignored");
            Map<String, Object> answered = page.next("answered");
            assertEquals(true, answered.get("yes"));
            assertTrue(answered.get("at").toString().matches("\\d\\d:\\d\\d"));
            assertTrue(page.next("line").get("text").toString().startsWith("Warming up POST /checkout"));
            Map<String, Object> warm = page.next("progress");
            assertEquals(List.of("stepup", "warmup", 25), List.of(warm.get("tag"), warm.get("state"), warm.get("users")));
            Map<String, Object> waiting = page.next("flow");
            assertEquals(List.of(false, "waiting for the first level"), List.of(waiting.get("measured"), waiting.get("label")));
            Map<String, Object> run25 = page.next("progress");
            assertEquals(List.of("running", 25, 20), List.of(run25.get("state"), run25.get("users"), run25.get("seconds")));
            Map<String, Object> live25 = page.next("progress");
            assertEquals(List.of("live", 25, 10, 12500, 1137, true), List.of(live25.get("state"), live25.get("users"),
                    live25.get("elapsedSeconds"), live25.get("requests"), live25.get("p95Ms"), live25.get("p95Approximate")),
                    "the level's numbers so far, before it ends");
            Map<String, Object> level25 = page.next("level");
            assertEquals(List.of("stepup", "POST /checkout", 25, 1137.0, 420.0, false), List.of(level25.get("tag"), level25.get("page"),
                    level25.get("users"), level25.get("p95Ms"), level25.get("avgMs"), level25.get("meetsTarget")));
            assertEquals("20261126-201501-abcdef-users-025", level25.get("runId"));
            assertEquals("20261126-201501-abcdef", level25.get("session"));
            Map<String, Object> flow25 = page.next("flow");
            assertEquals(List.of(true, 25, "Level 25 users, measured", "20261126-201501-abcdef-users-025"),
                    List.of(flow25.get("measured"), flow25.get("users"), flow25.get("label"), flow25.get("runId")));
            assertTrue(flow25.toString().contains("x53") || flow25.toString().contains("callsPerRequest=53.0"), flow25.toString());
            assertEquals(50, page.next("level").get("users"));
            assertEquals(4, ((Number) page.next("budget").get("testsLeft")).intValue(), "one test used");
            Map<String, Object> verdict = page.next("verdict");
            assertEquals("POST /checkout", verdict.get("page"));
            assertEquals(true, verdict.get("missed"));
            Map<String, Object> report = page.next("report");
            String rendered = report.get("rendered").toString();
            assertTrue(rendered.contains("Target not met - POST /checkout"), report.toString());
            // the page's report is the console's report: the same code-written verdict line and every row of every section
            assertEquals("Target not met", report.get("heading"));
            assertEquals(verdict.get("line"), report.get("verdictLine"));
            assertTrue(rendered.contains("Measured against the target (DevBuddy)\n  " + verdict.get("line") + "\n"), rendered);
            List<String> kinds = new ArrayList<>();
            for (Object o : (List<?>) report.get("sections")) {
                Map<?, ?> s = (Map<?, ?>) o;
                kinds.add(String.valueOf(s.get("kind")));
                if (s.get("title") != null) assertTrue(rendered.contains("\n" + s.get("title") + "\n"), String.valueOf(s.get("title")));
                for (Object r : (List<?>) s.get("rows")) {
                    Map<?, ?> row = (Map<?, ?>) r;
                    assertTrue(rendered.contains(String.valueOf(row.get("text"))), String.valueOf(row.get("text")));
                    if (row.get("evidence") != null) assertTrue(rendered.contains("[evidence: " + row.get("evidence") + "]"));
                }
            }
            assertEquals(List.of("problem", "rootCause", "evidence", "fix", "proof", "limits", "measured"), kinds);
            assertTrue(rendered.endsWith(com.proofix.agent.app.FullSpeed.line() + "\n"), rendered);
            assertEquals(com.proofix.agent.app.FullSpeed.status(), report.get("fullSpeed"));
            assertTrue(report.toString().contains("Not yet tested - no before/after run of a fix."), "the code-written Proof line");
            assertEquals("The report is above.", page.next("agent").get("text"));
            page.exitChat();
            page.drain();
            assertEquals(ChatMain.OK, page.exitCode());
            assertEquals(1, executor.calls());
            List<String> order = page.types();
            assertTrue(order.indexOf("user") < order.indexOf("approval") && order.indexOf("approval") < order.indexOf("answered")
                    && order.indexOf("answered") < order.indexOf("report") && order.indexOf("report") < order.indexOf("agent")
                    && order.get(order.size() - 1).equals("ended"), order.toString());
            assertEquals(1, page.seen.stream().filter(e -> "answered".equals(e.get("type"))).count(), "answered once");
        }
        String t = terminal();
        assertTrue(t.contains("Waiting for your answer in the page.\nYou said yes in the page.\n"), t);
        assertFalse(t.contains("[y/n]"), "the console is not asked: " + t);
        assertFalse(t.contains("Target not met"), "the report is in the page: " + t);
    }

    /** A second stream, connected before this returns (a test's bounded wait). */
    static java.util.concurrent.CompletableFuture<List<Map<String, Object>>> replayLater(PageDriver page, long after) throws Exception {
        java.util.concurrent.CountDownLatch open = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CompletableFuture<List<Map<String, Object>>> f = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            try {
                return page.replay(after, open::countDown);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        assertTrue(open.await(30, java.util.concurrent.TimeUnit.SECONDS), "the second stream connected");
        return f;
    }

    @Test
    void aReconnectReplaysEverything() throws Exception {
        try (PageDriver page = start(new ScriptedLlm().reply("Hello.").reply("Again."))) {
            page.ask("hi");
            page.next("agent");
            page.idle(); // the page sends the next question once DevBuddy is done with this one
            List<Map<String, Object>> firstTime = new ArrayList<>(page.seen);
            long lastSeen = ((Number) firstTime.get(firstTime.size() - 1).get("seq")).longValue();
            // a reloaded page and a reconnecting one, both connected while the chat still runs
            java.util.concurrent.CompletableFuture<List<Map<String, Object>>> again = replayLater(page, 0);
            java.util.concurrent.CompletableFuture<List<Map<String, Object>>> later = replayLater(page, lastSeen);
            page.ask("one more");
            page.next("agent");
            page.exitChat();
            page.drain();
            assertEquals(page.seen, again.get(), "a reloaded page gets the same events in the same order");
            assertEquals(page.seen.subList(firstTime.size(), page.seen.size()), later.get(), "a reconnect gets only what it missed");
        }
    }

    @Test
    void aNoInThePageSkipsTheTest() throws Exception {
        ScriptedLlm model = new ScriptedLlm()
                .call("run_stepup", Map.of("page", "POST /checkout", "levels", List.of(25), "secondsPerLevel", 20))
                .reply("No fresh test, so no verdict. You said no to the test.");
        try (PageDriver page = start(model)) {
            page.ask("Can checkout handle 25 users?");
            Map<String, Object> approval = page.next("approval");
            page.approve(approval.get("id"), false);
            assertEquals(false, page.next("answered").get("yes"));
            assertTrue(page.next("agent").get("text").toString().startsWith("No fresh test, so no verdict."));
            page.exitChat();
            page.drain();
        }
        assertEquals(0, executor.calls());
    }

    @Test
    void endingTheChatAnswersAWaitingQuestionNo() throws Exception {
        ScriptedLlm model = new ScriptedLlm()
                .call("run_stepup", Map.of("page", "POST /checkout", "levels", List.of(25), "secondsPerLevel", 20))
                .reply("No fresh test, so no verdict.");
        try (PageDriver page = start(model)) {
            page.ask("Can checkout handle 25 users?");
            page.next("approval");
            page.exitChat();
            assertEquals(false, page.next("answered").get("yes"));
            page.drain();
            assertEquals(ChatMain.OK, page.exitCode());
        }
        assertEquals(0, executor.calls());
        assertFalse(fake.running(), "the app is stopped as always");
    }

    @Test
    void commandsNeedTheToken() throws Exception {
        try (PageDriver page = start(new ScriptedLlm().reply("Hello."))) {
            page.next("config");
            assertEquals(403, page.post("/ask", Map.of("text", "hi"), null).statusCode());
            assertEquals(403, page.post("/exit", Map.of(), "wrong").statusCode());
            assertEquals(400, page.post("/ask", Map.of("text", " ")).statusCode());
            assertEquals(400, page.post("/approve", Map.of("id", 1)).statusCode());
            assertEquals(200, page.approve("a99", true).statusCode(), "an unknown question is answered, not counted");
            assertTrue(page.approve("a99", true).body().contains("\"accepted\":false"));
            page.exitChat();
            page.drain();
        }
    }
}
