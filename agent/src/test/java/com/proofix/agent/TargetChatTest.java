package com.proofix.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The response-time target in whole chats: default, --target-p95-ms, set_target, saved and resumed. */
class TargetChatTest {

    @TempDir
    Path tmp;

    private Path graph;
    private AngioPaths paths;
    private FakeClock clock;
    private ScriptedExecutor executor;
    private ByteArrayOutputStream out;

    @BeforeEach
    void setUp() throws Exception {
        graph = TestMap.writeWithRun(tmp.resolve("map.rl"));
        paths = new AngioPaths(tmp.resolve("data"));
        clock = new FakeClock();
        // p95 = 10 ms per user: 100 ms at 10 users, 250 at 25, 500 at 50
        executor = new ScriptedExecutor(clock, users -> ScriptedExecutor.result(1000L * users, 0, 0, 5L * users, 10L * users));
    }

    private int chat(ScriptedLlm model, String typed, String... extra) {
        out = new ByteArrayOutputStream();
        PrintStream ps = new PrintStream(out, true, StandardCharsets.UTF_8);
        List<String> args = new ArrayList<>(List.of("chat", "--graph", graph.toString(), "--base-url", "http://127.0.0.1:8080"));
        args.addAll(List.of(extra));
        ChatMain.Environment env = new ChatMain.Environment(Map.of("GOOGLE_API_KEY", ChatFlowTest.KEY)::get,
                new BufferedReader(new StringReader(typed)), ps, ps, clock, paths, name -> model, clock::advance, executor);
        return ChatMain.run(args.toArray(String[]::new), env);
    }

    private String output() {
        return out.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    private Path chatFile() throws Exception {
        try (Stream<Path> s = Files.list(paths.root().resolve("chats"))) {
            return s.filter(p -> p.toString().endsWith(".json")).findFirst().orElseThrow();
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> saved() throws Exception {
        return new ObjectMapper().readValue(chatFile().toFile(), Map.class);
    }

    static ScriptedLlm stepUpThenReply() {
        return new ScriptedLlm()
                .call("run_stepup", Map.of("page", "POST /checkout", "levels", List.of(10, 25, 50), "secondsPerLevel", 20))
                .reply("See the verdict.");
    }

    private static Map<String, Object> resultOf(ScriptedLlm model, int request) {
        return ScriptedLlm.lastToolResult(model.requests.get(request));
    }

    @Test
    void stepUpResultsCarryTheDefaultTargetAndTheCodesVerdict() throws Exception {
        ScriptedLlm model = stepUpThenReply();
        assertEquals(ChatMain.OK, chat(model, "Can checkout handle 50 shoppers?\ny\n\n"));
        Map<String, Object> r = resultOf(model, 1);
        assertEquals(Map.of("p95Ms", 1000), r.get("target"));
        assertEquals(50, r.get("meetsTargetUpToUsers"));
        assertEquals("Meets the target (slowest 5% under 1000 ms) at every level tested, up to 50 users.", r.get("verdict"));
        assertEquals(List.of(true, true, true), ((List<?>) r.get("levels")).stream().map(l -> ((Map<?, ?>) l).get("meetsTarget")).toList());
        assertTrue(ScriptedLlm.contentsText(model.requests.get(0))
                .contains("(DevBuddy's response-time target for this chat: slowest 5% under 1000 ms.)"));
    }

    @Test
    void theTargetOptionChangesTheVerdictAndIsSaved() throws Exception {
        ScriptedLlm model = stepUpThenReply();
        assertEquals(ChatMain.OK, chat(model, "Can checkout handle 50 shoppers?\ny\n\n", "--target-p95-ms", "300"));
        Map<String, Object> r = resultOf(model, 1);
        assertEquals("Meets the target (slowest 5% under 300 ms) up to 25 users; not at 50 (500 ms).", r.get("verdict"));
        assertEquals(25, r.get("meetsTargetUpToUsers"));
        assertEquals(Map.of("p95Ms", 300, "source", "option"), saved().get("target"));
    }

    @Test
    void setTargetInTheChatIsUsedFromThenOnAndSaved() throws Exception {
        ScriptedLlm model = new ScriptedLlm()
                .call("set_target", Map.of("p95Ms", 200))
                .call("run_stepup", Map.of("page", "POST /checkout", "levels", List.of(10, 25, 50), "secondsPerLevel", 20))
                .reply("Against your 200 ms target it holds up to 10 users.");
        assertEquals(ChatMain.OK, chat(model, "My target is 200 ms. Can checkout handle 50 shoppers?\ny\n\n"));
        assertEquals("Meets the target (slowest 5% under 200 ms) up to 10 users; not at 25 (250 ms).", resultOf(model, 2).get("verdict"));
        assertEquals(Map.of("p95Ms", 200, "source", "chat"), saved().get("target"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> entries = (List<Map<String, Object>>) saved().get("entries");
        assertTrue(entries.stream().anyMatch(e -> "target".equals(e.get("type")) && Integer.valueOf(200).equals(e.get("p95Ms"))));
    }

    @Test
    void theTargetIsCarriedOverOnResumeAndAnOptionReplacesIt() throws Exception {
        assertEquals(ChatMain.OK, chat(stepUpThenReply(), "Can checkout handle 50 shoppers?\ny\n\n", "--target-p95-ms", "300"));
        String id = chatFile().getFileName().toString().replace(".json", "");

        ScriptedLlm resumed = new ScriptedLlm().call("set_target", Map.of("p95Ms", 300)).reply("Same target.");
        assertEquals(ChatMain.OK, chat(resumed, "And now?\n\n", "--resume", id));
        assertTrue(ScriptedLlm.contentsText(resumed.requests.get(0)).contains("slowest 5% under 300 ms"),
                "the saved target, not the default");
        assertEquals(Map.of("POST /checkout", "Meets the target (slowest 5% under 300 ms) up to 25 users; not at 50 (500 ms)."),
                resultOf(resumed, 1).get("verdicts"), "the earlier step-up still counts after --resume");

        ScriptedLlm again = new ScriptedLlm().reply("ok");
        assertEquals(ChatMain.OK, chat(again, "And with 600?\n\n", "--resume", id, "--target-p95-ms", "600"));
        assertTrue(ScriptedLlm.contentsText(again.requests.get(0)).contains("slowest 5% under 600 ms"), ScriptedLlm.contentsText(again.requests.get(0)));
        assertEquals(Map.of("p95Ms", 600, "source", "option"), saved().get("target"));
    }

    @Test
    void theTargetOptionHasBounds() throws Exception {
        for (String bad : List.of("49", "60001", "abc", "1.5", "-100")) {
            assertEquals(ChatMain.USAGE_ERROR, chat(new ScriptedLlm(), "", "--target-p95-ms", bad), bad);
        }
        assertTrue(output().contains("--target-p95-ms"), output());
        assertEquals(ChatMain.OK, chat(new ScriptedLlm().reply("ok"), "hi\n\n", "--target-p95-ms", "50"));
        assertEquals(ChatMain.OK, chat(new ScriptedLlm().reply("ok"), "hi\n\n", "--target-p95-ms", "60000"));
    }
}
