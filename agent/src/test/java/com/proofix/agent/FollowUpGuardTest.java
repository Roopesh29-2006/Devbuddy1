package com.proofix.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.proofix.agent.evidence.ReplyGuard;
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
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The evidence guard on free-text replies, in whole chats with the scripted model. */
class FollowUpGuardTest {

    @TempDir
    Path tmp;

    static final String NIGHT = "20261126-201500-abcdef-users-100";

    private Path graph;
    private AngioPaths paths;
    private FakeClock clock;
    private ByteArrayOutputStream out;

    @BeforeEach
    void setUp() throws Exception {
        graph = TestMap.writeWithRun(tmp.resolve("map.rl"));
        TestMap.addRun(graph, TestMap.nightRun(NIGHT, 100, 769, 1137));
        paths = new AngioPaths(tmp.resolve("data"));
        clock = new FakeClock();
    }

    /** The run the first step-up of a chat makes (the night run's numbers, see {@link #chat}). */
    static final String FRESH = "20261126-201501-abcdef-users-100";

    /** The fresh step-up a follow-up's numbers must come from (runs of earlier chats are history). */
    static ScriptedLlm afterFreshStepUp() {
        return new ScriptedLlm().call("run_stepup", Map.of("page", "POST /checkout", "levels", List.of(100), "secondsPerLevel", 20))
                .call("submit_report", Map.of()); // called (and sent back): no nudge; the reply is labelled not checked
    }

    private int chat(ScriptedLlm model, String typed) {
        out = new ByteArrayOutputStream();
        PrintStream ps = new PrintStream(out, true, StandardCharsets.UTF_8);
        ScriptedExecutor executor = ScriptedExecutor.healthy(clock);
        executor.onLevel = (users, id) -> {
            try {
                TestMap.addRun(graph, TestMap.nightRun(id, users, 769, 1137));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
        ChatMain.Environment env = new ChatMain.Environment(Map.of("GOOGLE_API_KEY", ChatFlowTest.KEY)::get,
                new BufferedReader(new StringReader(typed)), ps, ps, clock, paths, name -> model, clock::advance,
                executor);
        return ChatMain.run(new String[] {"chat", "--graph", graph.toString(), "--base-url", "http://127.0.0.1:8080"}, env);
    }

    private String output() {
        return out.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> checks() throws Exception {
        try (Stream<Path> s = Files.list(paths.root().resolve("chats"))) {
            Path f = s.filter(p -> p.toString().endsWith(".json")).findFirst().orElseThrow();
            List<Map<String, Object>> entries = (List<Map<String, Object>>) new ObjectMapper().readValue(f.toFile(), Map.class).get("entries");
            return entries.stream().filter(e -> "check".equals(e.get("type"))).toList();
        }
    }

    @Test
    void anUnbackedNumberGetsOneCorrectionThenAWarningLine() throws Exception {
        ScriptedLlm model = new ScriptedLlm()
                .call("run_hotspots", Map.of("runId", NIGHT))
                .reply("A bigger pool would cut the wait to 20%.")
                .reply("A bigger pool would cut the wait to 20%.");
        assertEquals(ChatMain.OK, chat(model, "What if the pool were bigger?\n\n"));
        String o = output();
        assertTrue(o.contains("DevBuddy> A bigger pool would cut the wait to 20%.\n" + ReplyGuard.WARNING_PREFIX + "20%\n"), o);
        assertEquals(1, o.split("DevBuddy> ", -1).length - 1, "the first, unbacked reply is not shown: " + o);
        assertTrue(ScriptedLlm.contentsText(model.requests.get(2)).contains("not in this chat's measurements: 20%"),
                "the model was asked once to correct it");
        assertEquals(3, model.requests.size(), "one correction, no more");
        List<Map<String, Object>> c = checks();
        assertEquals(List.of("asked to correct", "shown with a warning"), c.stream().map(x -> x.get("action")).toList());
        assertEquals(List.of("20%"), c.get(1).get("failed"));
        assertEquals(2, c.get(1).get("attempt"));
    }

    @Test
    void aCorrectedReplyIsShownWithoutAWarning() throws Exception {
        ScriptedLlm model = afterFreshStepUp()
                .call("run_hotspots", Map.of("runId", FRESH))
                .reply("The wait is 95% of the time.")
                .reply("The wait is 89.7% of the time.");
        assertEquals(ChatMain.OK, chat(model, "How long do checkouts wait?\ny\n\n"));
        assertTrue(output().contains("DevBuddy> The wait is 89.7% of the time.\n"), output());
        assertFalse(output().contains("95%"), output());
        assertFalse(output().contains("Warning:"), output());
    }

    @Test
    void numbersFromThePersonsQuestionAreAccepted() throws Exception {
        ScriptedLlm model = new ScriptedLlm().reply("I have not tested 300 shoppers yet.");
        assertEquals(ChatMain.OK, chat(model, "Can checkout handle 300 shoppers?\n\n"));
        assertTrue(output().contains("DevBuddy> I have not tested 300 shoppers yet.\n"), output());
        assertEquals(1, model.requests.size(), "no correction asked");
        assertEquals("shown", checks().get(0).get("action"));
    }

    @Test
    void numbersOfARunFromAnEarlierChatAreNotEvidence() throws Exception {
        ScriptedLlm model = new ScriptedLlm()
                .call("run_hotspots", Map.of("runId", NIGHT))
                .reply("The wait is 89.7% of the time.")
                .reply("The wait is 89.7% of the time.");
        assertEquals(ChatMain.OK, chat(model, "How long do checkouts wait?\n\n"));
        assertTrue(output().contains("DevBuddy> The wait is 89.7% of the time.\n" + ReplyGuard.WARNING_PREFIX + "89.7%\n"), output());
        assertTrue(ScriptedLlm.contentsText(model.requests.get(1)).contains("fromThisChat"), "the run is marked as history");
    }

    @Test
    void aTypedPercentIsNotAMeasurement() throws Exception {
        ScriptedLlm model = new ScriptedLlm()
                .call("run_hotspots", Map.of("runId", NIGHT))
                .reply("Yes, 95%.")
                .reply("Yes, 95%.");
        assertEquals(ChatMain.OK, chat(model, "is it 95% waiting?\n\n"));
        assertTrue(output().contains("DevBuddy> Yes, 95%.\n" + ReplyGuard.WARNING_PREFIX + "95%\n"), output());
    }

    @Test
    void anUnlabelledSuggestionGetsTheNote() throws Exception {
        ScriptedLlm model = new ScriptedLlm().reply("Increase the pool size.");
        assertEquals(ChatMain.OK, chat(model, "What should I do?\n\n"));
        assertTrue(output().contains("DevBuddy> Increase the pool size.\n" + ReplyGuard.UNTESTED_NOTE + "\n"), output());
        assertEquals(true, checks().get(0).get("untestedNote"));
    }

    @Test
    void aNegatedSuggestionGetsNoNote() throws Exception {
        ScriptedLlm model = afterFreshStepUp()
                .call("run_hotspots", Map.of("runId", FRESH))
                .reply("Don't just increase the pool; the cause is the 53 calls per checkout");
        assertEquals(ChatMain.OK, chat(model, "Should I increase the pool?\ny\n\n"));
        String o = output();
        assertTrue(o.contains("DevBuddy> Don't just increase the pool; the cause is the 53 calls per checkout\n"), o);
        assertFalse(o.contains(ReplyGuard.UNTESTED_NOTE), o);
        assertFalse(o.contains("Warning:"), o);
    }
}
