package com.proofix.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.proofix.agent.app.AppHost;
import com.proofix.agent.chats.ErrorLog;
import com.proofix.agent.chats.Redact;
import com.proofix.agent.tools.AgentTool;
import com.proofix.agent.tools.CrashReporter;
import com.proofix.runner.angio.AngioPaths;
import io.reactivex.rxjava3.schedulers.Schedulers;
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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An unexpected failure in a tool: one plain line for the person, the details in a local log, nothing for the model. */
class CrashChatTest {

    @TempDir
    Path tmp;

    @Test
    void aToolThatThrowsGivesTheModelOnlyTheInternalNote() {
        List<String> reported = new ArrayList<>();
        AgentTool broken = new AgentTool("list_pages", "x") {
            @Override
            public List<Param> params() {
                return List.of();
            }

            @Override
            protected Map<String, Object> call(Map<String, Object> args) {
                throw new NullPointerException("Cannot invoke \"Object.equals(Object)\" because \"o\" is null");
            }
        };
        broken.crashes((tool, e) -> reported.add(tool + " " + e.getClass().getSimpleName()));
        Map<String, Object> r = broken.invoke(Map.of());
        assertEquals(Map.of("error", "internal", "note", "Do not call this tool again in this turn. Do not write a report yourself; "
                + "DevBuddy shows its own results."), r);
        assertEquals(List.of("list_pages NullPointerException"), reported);
    }

    @Test
    void theErrorLogHoldsTheStackTraceRedacted() throws Exception {
        ErrorLog log = new ErrorLog(tmp, "20261127-120000-abcd", new Redact(ChatFlowTest.KEY), new FakeClock());
        assertEquals(Path.of("logs", "20261127-120000-abcd-errors.log").toString(), log.relative());
        assertTrue(log.write("submit_report", new IllegalStateException("key " + ChatFlowTest.KEY + " in C:\\Users\\x\\a.txt",
                new NullPointerException("inner"))));
        String text = Files.readString(tmp.resolve("logs").resolve("20261127-120000-abcd-errors.log"));
        assertTrue(text.startsWith("2026-11-26T20:15:00Z  tool submit_report\njava.lang.IllegalStateException: key [hidden] in [path removed]\n"), text);
        assertTrue(text.contains("    at com.proofix.agent.CrashChatTest"), text);
        assertTrue(text.contains("Caused by: java.lang.NullPointerException: inner"), text);
        assertFalse(text.contains(ChatFlowTest.KEY));
    }

    @Test
    @SuppressWarnings("unchecked")
    void aCrashInAChatIsOnePlainLineALocalLogAndACheckEntry() throws Exception {
        Path graph = TestMap.writeWithRun(tmp.resolve("map.rl"));
        AngioPaths paths = new AngioPaths(tmp.resolve("data"));
        FakeClock clock = new FakeClock();
        ScriptedLlm model = new ScriptedLlm().call("describe_page", Map.of("page", "POST /checkout")).reply("Sorry.");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        PrintStream ps = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        ChatMain.Environment env = new ChatMain.Environment(Map.of("GOOGLE_API_KEY", ChatFlowTest.KEY)::get,
                new BufferedReader(new StringReader("What does checkout do?\n\n")), ps, ps, clock, paths, name -> model,
                clock::advance, ScriptedExecutor.healthy(clock), Schedulers.computation(), AppHost.REAL, tool -> {
                    if (tool.equals("describe_page")) throw new NullPointerException("injected");
                });
        assertEquals(ChatMain.OK, ChatMain.run(new String[] {"chat", "--graph", graph.toString(), "--base-url",
                "http://127.0.0.1:8080"}, env));
        String o = bytes.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
        Path chatFile;
        try (Stream<Path> s = Files.list(paths.root().resolve("chats"))) {
            chatFile = s.filter(p -> p.toString().endsWith(".json")).findFirst().orElseThrow();
        }
        String id = chatFile.getFileName().toString().replace(".json", "");
        String rel = Path.of("logs", id + "-errors.log").toString();
        assertTrue(o.contains("DevBuddy hit a bug while reading the code map. Details saved to " + rel + "\n"), o);
        assertFalse(o.contains("NullPointerException") || o.contains("    at "), "no stack trace without --debug: " + o);

        String log = Files.readString(paths.root().resolve(rel));
        assertTrue(log.contains("tool describe_page\njava.lang.NullPointerException: injected\n    at "), log);

        String sent = new ObjectMapper().writeValueAsString(ScriptedLlm.lastToolResult(model.requests.get(1)));
        assertEquals("{\"error\":\"internal\",\"note\":\"" + CrashReporter.INTERNAL_NOTE + "\"}", sent);

        String saved = Files.readString(chatFile);
        assertFalse(saved.contains("NullPointerException") || saved.contains("    at "), "no stack trace in the chat file");
        Map<String, Object> doc = new ObjectMapper().readValue(chatFile.toFile(), Map.class);
        Map<String, Object> crash = ((List<Map<String, Object>>) doc.get("entries")).stream()
                .filter(e -> "check".equals(e.get("type")) && "crash".equals(e.get("kind"))).findFirst().orElseThrow();
        assertEquals("describe_page", crash.get("tool"));
        assertEquals(rel, crash.get("log"));
    }
}
