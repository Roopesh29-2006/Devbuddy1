package com.proofix.agent;

import com.google.genai.errors.ClientException;
import com.google.genai.errors.ServerException;
import com.proofix.agent.model.RetryingLlm;
import com.proofix.runner.angio.AngioPaths;
import io.reactivex.rxjava3.schedulers.TestScheduler;
import org.junit.jupiter.api.BeforeEach;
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
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Model calls: a visible line per retry, and the per-call time limit (a TestScheduler moves time;
 * nothing really waits). A call that never answers counts like a 5xx: retried, then exit 5.
 */
class ModelCallTest {

    @TempDir
    Path tmp;

    private Path graph;
    private AngioPaths paths;
    private FakeClock clock;
    private final List<Duration> slept = new ArrayList<>();
    private ByteArrayOutputStream out;

    @BeforeEach
    void setUp() throws Exception {
        graph = TestMap.writeWithRun(tmp.resolve("map.rl"));
        paths = new AngioPaths(tmp.resolve("data"));
        clock = new FakeClock();
    }

    private ChatMain.Environment env(ScriptedLlm model, TestScheduler timer) {
        out = new ByteArrayOutputStream();
        PrintStream ps = new PrintStream(out, true, StandardCharsets.UTF_8);
        return new ChatMain.Environment(Map.of("GOOGLE_API_KEY", ChatFlowTest.KEY)::get,
                new BufferedReader(new StringReader("How is checkout?\n\n")), ps, ps, clock, paths, name -> model,
                d -> {
                    slept.add(d);
                    clock.advance(d);
                }, ScriptedExecutor.healthy(clock), timer);
    }

    private String[] args() {
        return new String[] {"chat", "--graph", graph.toString(), "--base-url", "http://127.0.0.1:8080"};
    }

    private String output() {
        return out.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    /** Runs the chat on its own thread and moves the test clock until it ends. */
    private int runMovingTime(ChatMain.Environment env, TestScheduler timer) throws Exception {
        AtomicInteger code = new AtomicInteger(-1);
        Thread t = new Thread(() -> code.set(ChatMain.run(args(), env)));
        t.start();
        for (int i = 0; i < 2_000 && t.isAlive(); i++) {
            timer.advanceTimeBy(RetryingLlm.CALL_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            t.join(10);
        }
        assertFalse(t.isAlive(), "the chat did not end");
        return code.get();
    }

    @Test
    void eachRetryPrintsOneLineWithTheWaitAndTheAttempt() {
        ScriptedLlm model = new ScriptedLlm()
                .fail(new ServerException(503, "UNAVAILABLE", "busy"))
                .fail(new ClientException(429, "RESOURCE_EXHAUSTED", "quota"))
                .reply("Here is what I know.");
        assertEquals(ChatMain.OK, ChatMain.run(args(), env(model, new TestScheduler())));
        assertTrue(output().contains("Gemini is busy, retrying in 2 s (attempt 1 of 3)...\n"
                + "Gemini is busy, retrying in 4 s (attempt 2 of 3)...\n"), output());
        assertTrue(output().contains("DevBuddy> Here is what I know."), output());
    }

    @Test
    void aCallThatNeverAnswersIsRetriedAfterTheTimeLimit() throws Exception {
        TestScheduler timer = new TestScheduler();
        ScriptedLlm model = new ScriptedLlm().hang().reply("Here is what I know.");
        assertEquals(ChatMain.OK, runMovingTime(env(model, timer), timer));
        assertTrue(output().contains("Gemini did not answer in 90 s, retrying in 2 s (attempt 1 of 3)...\n"), output());
        assertTrue(output().contains("DevBuddy> Here is what I know."), output());
        assertEquals(List.of(Duration.ofSeconds(2)), slept);
    }

    @Test
    void aModelThatKeepsNotAnsweringStopsTheChatWithExitFive() throws Exception {
        TestScheduler timer = new TestScheduler();
        ScriptedLlm model = new ScriptedLlm().hang().hang().hang().hang();
        assertEquals(ChatMain.MODEL_UNAVAILABLE, runMovingTime(env(model, timer), timer));
        assertEquals(List.of(Duration.ofSeconds(2), Duration.ofSeconds(4), Duration.ofSeconds(8)), slept);
        assertTrue(output().contains("Gemini did not answer in time; your chat is saved, resume with chat --resume "), output());
        assertFalse(output().contains("Exception"), output());
    }

    @Test
    void theTimeLimitIsNinetySeconds() {
        assertEquals(Duration.ofSeconds(90), RetryingLlm.CALL_TIMEOUT);
    }
}
