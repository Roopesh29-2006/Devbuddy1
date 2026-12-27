package com.proofix.agent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ChatOptionsTest {

    @TempDir
    Path tmp;

    private static ChatOptions parse(Map<String, String> env, String... args) throws Exception {
        return ChatOptions.parse(args, env::get);
    }

    private static ChatOptions parse(String... args) throws Exception {
        return parse(Map.of(), args);
    }

    @Test
    void aNewChat() throws Exception {
        Path body = Files.writeString(tmp.resolve("body.json"), "{\"cartId\":1}");
        ChatOptions o = parse("chat", "--graph", "g.rl", "--base-url", "http://localhost:8080", "--body-file", body.toString());
        assertEquals(ChatOptions.Mode.NEW, o.mode());
        assertEquals(Path.of("g.rl"), o.graph());
        assertEquals("http://localhost:8080", o.baseUrl());
        assertArrayEquals("{\"cartId\":1}".getBytes(), o.body());
        assertEquals("gemini-3.5-flash-lite", o.model());
        assertNull(o.resumeId());
    }

    @Test
    void theModelComesFromTheFlagThenTheVariableThenTheDefault() throws Exception {
        String[] base = {"chat", "--graph", "g.rl", "--base-url", "http://127.0.0.1:8080"};
        assertEquals("gemini-3.5-flash-lite", parse(base).model());
        assertEquals("gemini-2.5-pro", parse(Map.of("DEVBUDDY_MODEL", "gemini-2.5-pro"), base).model());
        assertEquals("gemini-flash-latest", parse(Map.of("DEVBUDDY_MODEL", "gemini-2.5-pro"), "chat", "--graph", "g.rl",
                "--base-url", "http://127.0.0.1:8080", "--model", "gemini-flash-latest").model());
        assertThrows(ChatOptions.UsageException.class, () -> parse("chat", "--graph", "g.rl", "--base-url",
                "http://127.0.0.1:8080", "--model", "../../etc"));
    }

    @Test
    void resumeAndList() throws Exception {
        ChatOptions r = parse("chat", "--resume", "20261126-201500-a1b2", "--graph", "g.rl", "--base-url", "http://[::1]:8080");
        assertEquals(ChatOptions.Mode.RESUME, r.mode());
        assertEquals("20261126-201500-a1b2", r.resumeId());
        assertEquals(ChatOptions.Mode.LIST, parse("chat", "--list").mode());
    }

    @Test
    void wrongArgumentsAreRefused() {
        List<List<String>> bad = List.of(
                List.of(),
                List.of("scan"),
                List.of("chat"),
                List.of("chat", "--graph", "g.rl"),
                List.of("chat", "--base-url", "http://127.0.0.1:8080"),
                List.of("chat", "--graph", "g.txt", "--base-url", "http://127.0.0.1:8080"),
                List.of("chat", "--graph", "g.rl", "--base-url", "http://10.0.0.1:8080"),
                List.of("chat", "--graph", "g.rl", "--base-url", "http://127.0.0.1:8080", "--users", "5"),
                List.of("chat", "--graph", "g.rl", "--base-url", "http://127.0.0.1:8080", "--graph", "h.rl"),
                List.of("chat", "--graph", "g.rl", "--base-url", "http://127.0.0.1:8080", "--body-file", "missing.json"),
                List.of("chat", "--resume", "../../x", "--graph", "g.rl", "--base-url", "http://127.0.0.1:8080"),
                List.of("chat", "--list", "--graph", "g.rl"));
        for (List<String> args : bad) {
            assertThrows(ChatOptions.UsageException.class, () -> parse(args.toArray(String[]::new)), String.join(" ", args));
        }
    }

    @Test
    void aBodyFileOver64KbIsRefused() throws Exception {
        Path big = Files.write(tmp.resolve("big.json"), new byte[64 * 1024 + 1]);
        assertThrows(ChatOptions.UsageException.class, () -> parse("chat", "--graph", "g.rl", "--base-url",
                "http://127.0.0.1:8080", "--body-file", big.toString()));
    }

    private static final String[] BASE = {"chat", "--graph", "g.rl", "--base-url", "http://127.0.0.1:8080"};

    private static ChatOptions with(String... more) throws Exception {
        List<String> a = new java.util.ArrayList<>(List.of(BASE));
        a.addAll(List.of(more));
        return parse(a.toArray(String[]::new));
    }

    @Test
    void theTestCommandAndItsTimeLimit() throws Exception {
        ChatOptions o = with("--test-cmd", "mvnw.cmd -q test secret-word");
        assertEquals(new ChatOptions.Tests("mvnw.cmd -q test secret-word", 600), o.tests());
        assertEquals(false, o.tests().toString().contains("secret-word"), "the record never prints the command");
        assertEquals(30, with("--test-cmd", "t", "--test-timeout-s", "30").tests().timeoutS());
        assertEquals(3600, with("--test-cmd", "t", "--test-timeout-s", "3600").tests().timeoutS());
        assertNull(with().tests());
        for (String[] bad : List.of(new String[] {"--test-timeout-s", "60"}, new String[] {"--test-cmd", " "},
                new String[] {"--test-cmd", "t", "--test-timeout-s", "29"}, new String[] {"--test-cmd", "t", "--test-timeout-s", "3601"},
                new String[] {"--test-cmd", "\"unclosed"})) {
            ChatOptions.UsageException e = assertThrows(ChatOptions.UsageException.class, () -> with(bad), String.join(" ", bad));
            assertEquals(false, e.getMessage().contains("--app-start"), e.getMessage());
        }
    }

    @Test
    void proveNeedsAPageAndAppStart() throws Exception {
        ChatOptions o = with("--prove", "fix/my-change", "--page", "post /orders", "--app-start", "run app");
        assertEquals(ChatOptions.Mode.PROVE, o.mode());
        assertEquals("fix/my-change", o.proveRef());
        assertEquals("POST /orders", o.provePage());
        assertNull(with().proveRef());
        for (String[] bad : List.of(new String[] {"--prove", "fix/x", "--page", "POST /orders"},
                new String[] {"--prove", "fix/x", "--app-start", "run app"},
                new String[] {"--prove", "--force", "--page", "POST /orders", "--app-start", "run app"},
                new String[] {"--prove", "fix/x", "--page", "orders", "--app-start", "run app"},
                new String[] {"--page", "POST /orders"},
                new String[] {"--prove", "fix/x", "--page", "POST /orders", "--app-start", "run app", "--resume", "20261126-201500-a1b2"})) {
            assertThrows(ChatOptions.UsageException.class, () -> with(bad), String.join(" ", bad));
        }
        ChatOptions.UsageException e = assertThrows(ChatOptions.UsageException.class,
                () -> with("--prove", "fix/x", "--page", "POST /orders"));
        assertEquals("--prove needs --app-start: DevBuddy starts each copy of your app itself", e.getMessage());
    }
}
