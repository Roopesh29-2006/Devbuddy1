package com.proofix.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.adk.models.BaseLlm;
import com.google.genai.errors.ClientException;
import com.google.genai.errors.ServerException;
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
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real-call failures, scripted: each error (wrapped in a plain RuntimeException, as the real call
 * arrives) gives one plain redacted line, the error table's exit code, a saved notice and no new
 * prompt; chat --check gives the same line and code. The key canary never appears anywhere, even
 * when Google's message carries it.
 */
class ModelErrorsTest {

    @TempDir
    Path tmp;

    static final String KEY = ChatFlowTest.KEY;

    private Path graph;
    private AngioPaths paths;
    private ByteArrayOutputStream out;
    private ByteArrayOutputStream err;

    @BeforeEach
    void setUp() throws Exception {
        graph = TestMap.writeWithRun(tmp.resolve("map.rl"));
        paths = new AngioPaths(tmp.resolve("data"));
    }

    private int run(ScriptedLlm model, String typed, String... args) {
        out = new ByteArrayOutputStream();
        err = new ByteArrayOutputStream();
        FakeClock clock = new FakeClock();
        java.util.function.Function<String, BaseLlm> m = name -> model;
        ChatMain.Environment env = new ChatMain.Environment(Map.of("GOOGLE_API_KEY", KEY)::get,
                new BufferedReader(new StringReader(typed)), new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8), clock, paths, m, d -> clock.advance(d),
                ScriptedExecutor.healthy(clock));
        List<String> a = new ArrayList<>(List.of("chat"));
        a.addAll(List.of(args));
        return ChatMain.run(a.toArray(String[]::new), env);
    }

    private int chat(ScriptedLlm model, String... extra) {
        List<String> a = new ArrayList<>(List.of("--graph", graph.toString(), "--base-url", "http://127.0.0.1:8080"));
        a.addAll(List.of(extra));
        return run(model, "How is checkout?\nthis line must never be read\n", a.toArray(String[]::new));
    }

    private String stdout() {
        return out.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    private String stderr() {
        return err.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    private Path chatFile() throws Exception {
        try (Stream<Path> s = Files.list(paths.root().resolve("chats"))) {
            return s.filter(p -> p.toString().endsWith(".json")).findFirst().orElseThrow();
        }
    }

    private String chatId() throws Exception {
        return chatFile().getFileName().toString().replace(".json", "");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> lastEntry() throws Exception {
        List<Map<String, Object>> e = (List<Map<String, Object>>) new ObjectMapper().readValue(chatFile().toFile(), Map.class)
                .get("entries");
        return e.get(e.size() - 1);
    }

    private static ScriptedLlm failing(Supplier<RuntimeException> error, int times) {
        ScriptedLlm m = new ScriptedLlm();
        for (int i = 0; i < times; i++) m.fail(new RuntimeException(error.get()));
        return m;
    }

    /** The chat stops with exactly {@code line} + the saved suffix, exit {@code code}, nothing after it. */
    private void assertStops(ScriptedLlm model, int code, String line) throws Exception {
        assertEquals(code, chat(model), stdout());
        String full = line + ChatSession.savedSuffix(chatId());
        assertTrue(withoutRetryLines(stdout()).endsWith("you> " + full + "\n"), stdout());
        assertFalse(stdout().contains("Chat saved:"), "no second prompt or closing line after a failure");
        assertEquals("notice", lastEntry().get("type"));
        assertEquals(full, lastEntry().get("text"));
        assertNoKey();
    }

    /** The retry lines ("Gemini is busy, retrying in 2 s (attempt 1 of 3)...") removed. */
    static String withoutRetryLines(String s) {
        return s.replaceAll("Gemini is busy, retrying in \\d+ s \\(attempt \\d of 3\\)\\.\\.\\.\n", "");
    }

    private void assertNoKey() throws Exception {
        assertFalse(stdout().contains(KEY), "stdout");
        assertFalse(stderr().contains(KEY), "stderr");
        if (Files.isDirectory(paths.root().resolve("chats"))) assertFalse(Files.readString(chatFile()).contains(KEY), "chat file");
    }

    static final String BAD_KEY = "API key not valid. Please pass a valid API key. (key " + KEY + ")";

    @Test
    void anInvalidKeyExitsTwo() throws Exception {
        assertStops(failing(() -> new ClientException(400, "INVALID_ARGUMENT", BAD_KEY), 1), 2,
                "Gemini rejected the key in GOOGLE_API_KEY (HTTP 400 INVALID_ARGUMENT: API key not valid. Please pass a valid"
                        + " API key. (key [hidden]))");
    }

    @Test
    void unauthenticatedOrForbiddenExitsTwo() throws Exception {
        assertStops(failing(() -> new ClientException(401, "UNAUTHENTICATED", "Request had invalid credentials."), 1), 2,
                "Gemini rejected the key in GOOGLE_API_KEY (HTTP 401 UNAUTHENTICATED: Request had invalid credentials.)");
    }

    @Test
    void forbiddenExitsTwo() throws Exception {
        assertStops(failing(() -> new ClientException(403, "PERMISSION_DENIED", "Permission denied."), 1), 2,
                "Gemini rejected the key in GOOGLE_API_KEY (HTTP 403 PERMISSION_DENIED: Permission denied.)");
    }

    @Test
    void anUnknownModelExitsTwoAndSuggestsAnother() throws Exception {
        assertStops(failing(() -> new ClientException(404, "NOT_FOUND", "models/gemini-9 is not found"), 1), 2,
                "Gemini has no model gemini-3.5-flash-lite for this key (HTTP 404 NOT_FOUND); try --model gemini-flash-latest or --model gemini-flash-lite-latest");
    }

    @Test
    void anInvalidRequestExitsOneWithGooglesMessage() throws Exception {
        String google = "* GenerateContentRequest.tools[0].function_declarations[0].parameters.properties: should be non-empty "
                + "for OBJECT type";
        assertStops(failing(() -> new ClientException(400, "INVALID_ARGUMENT", google), 1), 1,
                "Gemini refused the request (HTTP 400 INVALID_ARGUMENT): " + google + " (ClientException)");
    }

    @Test
    void rateLimitsAreRetriedThenExitFive() throws Exception {
        assertStops(failing(() -> new ClientException(429, "RESOURCE_EXHAUSTED", "quota"), 4), 5,
                "Gemini is rate-limiting your key");
    }

    @Test
    void serverErrorsAreRetriedThenExitFive() throws Exception {
        assertStops(failing(() -> new ServerException(500, "INTERNAL", "oops"), 4), 5,
                "Gemini is not answering right now (server errors) (HTTP 500 INTERNAL)");
    }

    @Test
    void anythingElseNamesTheRootCauseAndExitsOne() throws Exception {
        ScriptedLlm m = new ScriptedLlm().fail(new RuntimeException(new java.io.IOException("connection reset, key=" + KEY)));
        assertStops(m, 1, "DevBuddy stopped unexpectedly: IOException: connection reset, key=[hidden]");
    }

    @Test
    void debugPrintsTheRedactedCauseChainToStderr() throws Exception {
        chat(failing(() -> new ClientException(400, "INVALID_ARGUMENT", BAD_KEY), 1), "--debug");
        String e = stderr();
        assertTrue(e.contains("Caused by: com.google.genai.errors.ClientException: 400 INVALID_ARGUMENT. API key not valid."), e);
        assertTrue(e.contains("\tat "), e);
        assertNoKey();
    }

    @Test
    void withoutDebugNothingGoesToStderr() throws Exception {
        chat(failing(() -> new ClientException(400, "INVALID_ARGUMENT", "bad"), 1));
        assertEquals("", stderr());
    }

    // --- chat --check ---------------------------------------------------------------------------

    @Test
    void checkMakesOneCallWithAllSixToolsAndSaysOk() throws Exception {
        ScriptedLlm model = new ScriptedLlm().reply("ok");
        assertEquals(ChatMain.OK, run(model, "", "--check"));
        assertEquals("Gemini key, model gemini-3.5-flash-lite and DevBuddy's 9 tools: OK\n", stdout());
        assertEquals(1, model.requests.size());
        assertEquals(ChatSession.toolNames().stream().sorted().toList(),
                model.requests.get(0).tools().keySet().stream().sorted().toList());
        assertTrue(ScriptedLlm.contentsText(model.requests.get(0)).contains("connection check"));
        assertFalse(Files.exists(paths.root().resolve("chats")), "a check saves nothing");
        assertNoKey();
    }

    @Test
    void checkNamesTheModelAndAcceptsAGraph() throws Exception {
        assertEquals(ChatMain.OK, run(new ScriptedLlm().reply("ok"), "", "--check", "--model", "gemini-flash-latest",
                "--graph", graph.toString()));
        assertEquals("Gemini key, model gemini-flash-latest and DevBuddy's 9 tools: OK\n", stdout());
    }

    @Test
    void checkGivesTheSameLinesAndCodesAsAChat() throws Exception {
        record Case(Supplier<RuntimeException> error, int times, int code, String line) {}
        List<Case> cases = List.of(
                new Case(() -> new ClientException(400, "INVALID_ARGUMENT", BAD_KEY), 1, 2,
                        "Gemini rejected the key in GOOGLE_API_KEY (HTTP 400 INVALID_ARGUMENT: API key not valid. Please pass a"
                                + " valid API key. (key [hidden]))"),
                new Case(() -> new ClientException(401, "UNAUTHENTICATED", "no"), 1, 2,
                        "Gemini rejected the key in GOOGLE_API_KEY (HTTP 401 UNAUTHENTICATED: no)"),
                new Case(() -> new ClientException(403, "PERMISSION_DENIED", "no"), 1, 2,
                        "Gemini rejected the key in GOOGLE_API_KEY (HTTP 403 PERMISSION_DENIED: no)"),
                new Case(() -> new ClientException(404, "NOT_FOUND", "no"), 1, 2,
                        "Gemini has no model gemini-3.5-flash-lite for this key (HTTP 404 NOT_FOUND); try --model gemini-flash-latest or --model gemini-flash-lite-latest"),
                new Case(() -> new ClientException(400, "INVALID_ARGUMENT", "bad schema"), 1, 1,
                        "Gemini refused the request (HTTP 400 INVALID_ARGUMENT): bad schema (ClientException)"),
                new Case(() -> new ClientException(429, "RESOURCE_EXHAUSTED", "quota"), 4, 5, "Gemini is rate-limiting your key"),
                new Case(() -> new ServerException(503, "UNAVAILABLE", "busy"), 4, 5,
                        "Gemini is not answering right now (server errors) (HTTP 503 UNAVAILABLE)"));
        for (Case c : cases) {
            assertEquals(c.code(), run(failing(c.error(), c.times()), "", "--check"), c.line());
            assertEquals(c.line() + "\n", withoutRetryLines(stdout()));
            assertEquals(c.times() == 4 ? 3 : 0, stdout().split("Gemini is busy, retrying", -1).length - 1, stdout());
            assertNoKey();
        }
    }

    @Test
    void checkNeedsTheKeyAndTakesNoAppOptions() {
        out = new ByteArrayOutputStream();
        err = new ByteArrayOutputStream();
        PrintStream o = new PrintStream(out, true, StandardCharsets.UTF_8);
        PrintStream e = new PrintStream(err, true, StandardCharsets.UTF_8);
        ChatMain.Environment noKey = new ChatMain.Environment(k -> null, new BufferedReader(new StringReader("")), o, e,
                new FakeClock(), paths, name -> new ScriptedLlm(), d -> { }, null);
        assertEquals(ChatMain.USAGE_ERROR, ChatMain.run(new String[] {"chat", "--check"}, noKey));
        assertTrue(stderr().startsWith(ApiKey.MISSING), stderr());
        assertEquals(ChatMain.USAGE_ERROR, run(new ScriptedLlm(), "", "--check", "--base-url", "http://127.0.0.1:8080"));
    }
}
