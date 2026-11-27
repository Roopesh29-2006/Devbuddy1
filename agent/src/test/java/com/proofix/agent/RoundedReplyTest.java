package com.proofix.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.proofix.agent.evidence.ReplyGuard;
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
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A reply is checked on its numbers as written and shown rounded for people. */
class RoundedReplyTest {

    @TempDir
    Path tmp;

    @Test
    @SuppressWarnings("unchecked")
    void checkedAsWrittenShownRounded() throws Exception {
        Path graph = TestMap.writeWithRun(tmp.resolve("map.rl"));
        AngioPaths paths = new AngioPaths(tmp.resolve("data"));
        FakeClock clock = new FakeClock();
        ScriptedLlm model = new ScriptedLlm()
                .call("run_stepup", Map.of("page", "POST /checkout", "levels", List.of(100), "secondsPerLevel", 20))
                .reply("At 100 users the slowest 5% took 45.0 ms; the average was 22.0 ms.")
                .reply("(unused)");
        ScriptedExecutor executor = new ScriptedExecutor(clock, users -> ScriptedExecutor.result(1000L * users, 0, 0, 22, 45));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream ps = new PrintStream(out, true, StandardCharsets.UTF_8);
        ChatMain.Environment env = new ChatMain.Environment(Map.of("GOOGLE_API_KEY", ChatFlowTest.KEY)::get,
                new BufferedReader(new StringReader("How does checkout do at 100?\ny\n\n")), ps, ps, clock, paths, name -> model,
                clock::advance, executor);
        assertEquals(ChatMain.OK, ChatMain.run(new String[] {"chat", "--graph", graph.toString(), "--base-url",
                "http://127.0.0.1:8080"}, env));
        String o = out.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
        assertTrue(o.contains("DevBuddy> At 100 users the slowest 5% took 45 ms; the average was 22 ms."), o);
        assertFalse(o.contains(ReplyGuard.WARNING_PREFIX), o);
    }

    @Test
    void roundingNeverHidesAnUnbackedNumber() throws Exception {
        // 1137.499 ms is not measured (the run says 499 ms): the guard sees it as written, before any rounding.
        Path graph = TestMap.writeWithRun(tmp.resolve("map2.rl"));
        AngioPaths paths = new AngioPaths(tmp.resolve("data2"));
        FakeClock clock = new FakeClock();
        ScriptedLlm model = new ScriptedLlm()
                .reply("The slowest 5% take 1137.499 ms.")
                .reply("The slowest 5% take 1137.499 ms.");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream ps = new PrintStream(out, true, StandardCharsets.UTF_8);
        ChatMain.Environment env = new ChatMain.Environment(Map.of("GOOGLE_API_KEY", ChatFlowTest.KEY)::get,
                new BufferedReader(new StringReader("How slow is it?\n\n")), ps, ps, clock, paths, name -> model,
                clock::advance, ScriptedExecutor.healthy(clock));
        ChatMain.run(new String[] {"chat", "--graph", graph.toString(), "--base-url", "http://127.0.0.1:8080"}, env);
        String o = out.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
        assertTrue(o.contains("DevBuddy> The slowest 5% take 1137 ms.\n" + ReplyGuard.WARNING_PREFIX + "1137.499 ms"), o);
        try (Stream<Path> s = Files.list(paths.root().resolve("chats"))) {
            Path f = s.filter(p -> p.toString().endsWith(".json")).findFirst().orElseThrow();
            String saved = Files.readString(f);
            assertTrue(saved.contains("\"text\" : \"The slowest 5% take 1137.499 ms.\""), "the check log keeps the text as written");
            Map<String, Object> doc = new ObjectMapper().readValue(f.toFile(), Map.class);
            assertTrue(doc.toString().contains("The slowest 5% take 1137 ms."), "the shown text is saved rounded");
        }
    }
}
