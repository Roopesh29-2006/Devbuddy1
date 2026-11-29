package com.proofix.agent;

import com.proofix.agent.app.FakeApp;
import com.proofix.agent.ui.Busy;
import com.proofix.agent.ui.PageDriver;
import com.proofix.agent.ui.UiInput;
import com.proofix.runner.angio.AngioPaths;
import io.reactivex.rxjava3.schedulers.Schedulers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The page while DevBuddy is busy: /ask and /prove are refused (409, a plain reason) from the question until
 * the chat loop is done with it, also during an approval and a running level; then idle again. /exit always works.
 */
class UiBusyChatTest {

    @TempDir
    Path tmp;

    FakeApp fake;
    ScriptedExecutor executor;
    /** Runs in the chat's thread while a level is being measured. */
    Consumer<Integer> duringLevel = users -> { };

    @AfterEach
    void tearDown() {
        if (fake != null && fake.running()) fake.current().stop(Duration.ZERO);
    }

    PageDriver start(ScriptedLlm model) throws Exception {
        Path graph = TestMap.write(tmp.resolve("map.rl"));
        AngioPaths paths = new AngioPaths(tmp.resolve("data"));
        FakeClock clock = new FakeClock();
        fake = new FakeApp();
        executor = new ScriptedExecutor(clock, users -> ScriptedExecutor.result(1000L * users, 0, 0, 120, 300));
        executor.onLevel = (users, id) -> {
            try {
                TestMap.addRun(graph, TestMap.freshLevel(id, users));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            duringLevel.accept(users);
        };
        PrintStream ps = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
        PageDriver page = new PageDriver();
        ChatMain.Environment env = new ChatMain.Environment(Map.of("GOOGLE_API_KEY", ChatFlowTest.KEY)::get,
                new BufferedReader(new StringReader("")), ps, ps, clock, paths, name -> model, clock::advance, executor,
                Schedulers.computation(), fake.host(new HashMap<>(Map.of("PATH", "/bin")), new ArrayList<>()), null, tmp, page.browser());
        return page.start(() -> ChatMain.run(new String[] {"chat", "--graph", graph.toString(), "--base-url", fake.baseUrl(),
                "--target-p95-ms", "500", "--app-start", "run-app", "--ui"}, env));
    }

    static void refusedBusy(HttpResponse<String> r) {
        assertEquals(409, r.statusCode(), r.body());
        assertTrue(r.body().contains(UiInput.BUSY_WHY), r.body());
    }

    /** The busy events up to and including the next idle one. */
    static List<Object> untilIdle(PageDriver page) throws Exception {
        List<Object> out = new ArrayList<>();
        while (true) {
            Map<String, Object> b = page.next("busy");
            if (Boolean.FALSE.equals(b.get("busy"))) return out;
            out.add(b.get("text"));
        }
    }

    @Test
    void askAndProveAreRefusedWhileBusyAndTakenAgainWhenIdle() throws Exception {
        ScriptedLlm model = new ScriptedLlm()
                .call("run_stepup", Map.of("page", "POST /checkout", "levels", List.of(25, 50), "secondsPerLevel", 20))
                .call("submit_report", ProofChatTest.report(false))
                .reply("The report is above.")
                .reply("Hello again.");
        List<HttpResponse<String>> duringTheLevel = new ArrayList<>();
        try (PageDriver page = start(model)) {
            duringLevel = users -> {
                try {
                    duringTheLevel.add(page.ask("another question"));
                    duringTheLevel.add(page.post("/prove", Map.of("ref", "fix/x")));
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            };
            assertEquals(202, page.ask("Can checkout handle 25 users?").statusCode());
            assertEquals(Busy.THINKING, page.next("busy").get("text"));
            refusedBusy(page.ask("a second question"));
            Object id = page.next("approval").get("id");
            assertEquals(Busy.WAITING, page.next("busy").get("text"));
            refusedBusy(page.ask("while the approval waits"));
            refusedBusy(page.post("/prove", Map.of("ref", "fix/x")));
            assertEquals(200, page.approve(id, true).statusCode(), "the approval itself is always taken");
            List<Object> lines = untilIdle(page);
            assertTrue(lines.contains("Testing 25 users..."), lines.toString());
            assertEquals(Busy.THINKING, lines.get(lines.size() - 1), lines.toString());
            assertEquals(4, duringTheLevel.size(), "two levels, two tries each");
            for (HttpResponse<String> r : duringTheLevel) refusedBusy(r);
            assertTrue(page.types().contains("agent"), "idle once the answer is in: " + page.types());

            assertEquals(202, page.ask("hi").statusCode(), "idle: taken again");
            assertEquals("Hello again.", page.next("agent").get("text"));
            assertEquals(List.of(), untilIdle(page), "only thinking (read before the answer), then idle");
            page.exitChat();
            page.drain();
            assertEquals(ChatMain.OK, page.exitCode());
        }
        assertEquals(1, executor.calls(), "no refused request started anything");
    }

    @Test
    void endChatWorksWhileATestRuns() throws Exception {
        ScriptedLlm model = new ScriptedLlm()
                .call("run_stepup", Map.of("page", "POST /checkout", "levels", List.of(25, 50), "secondsPerLevel", 20))
                .call("submit_report", ProofChatTest.report(false))
                .reply("The report is above.");
        List<Integer> exits = new ArrayList<>();
        try (PageDriver page = start(model)) {
            duringLevel = users -> {
                try {
                    if (exits.isEmpty()) exits.add(page.exitChat().statusCode());
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            };
            page.ask("Can checkout handle 50 users?");
            page.approve(page.next("approval").get("id"), true);
            page.drain();
            assertEquals(ChatMain.OK, page.exitCode());
        }
        assertEquals(List.of(202), exits);
        assertFalse(fake.running(), "the app is stopped as always");
    }

    @Test
    void endChatWorksWhileAnApprovalWaits() throws Exception {
        ScriptedLlm model = new ScriptedLlm()
                .call("run_stepup", Map.of("page", "POST /checkout", "levels", List.of(25), "secondsPerLevel", 20))
                .reply("No fresh test.");
        try (PageDriver page = start(model)) {
            page.ask("Can checkout handle 25 users?");
            page.next("approval");
            assertEquals(Busy.WAITING, page.next("busy").get("text"));
            assertEquals(202, page.exitChat().statusCode());
            assertEquals(false, page.next("answered").get("yes"));
            page.drain();
            assertEquals(ChatMain.OK, page.exitCode());
        }
        assertEquals(0, executor.calls());
    }
}
