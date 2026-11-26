package com.proofix.agent;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ApiKeyTest {

    static final String CANARY = "AIzaSyCANARY-0123456789-never-print-me";

    @Test
    void missingOrBlankIsEmpty() {
        assertTrue(ApiKey.read(k -> null).isEmpty());
        assertTrue(ApiKey.read(k -> "  ").isEmpty());
        assertTrue(ApiKey.read(Map.of("GEMINI_API_KEY", CANARY)::get).isEmpty(), "only GOOGLE_API_KEY is read");
        assertEquals(CANARY, ApiKey.read(Map.of("GOOGLE_API_KEY", CANARY)::get).orElseThrow().value());
    }

    @Test
    void theValueNeverAppearsInItsText() {
        ApiKey key = ApiKey.read(Map.of("GOOGLE_API_KEY", CANARY)::get).orElseThrow();
        assertEquals("GOOGLE_API_KEY=[hidden]", key.toString());
        assertFalse(String.valueOf(key).contains("CANARY"));
    }

    @Test
    void aMissingKeyGivesOneLineNamingTheVariableAndExitsTwo() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        boolean[] modelBuilt = {false};
        ChatMain.Environment env = new ChatMain.Environment(Map.of("GEMINI_API_KEY", CANARY)::get,
                new java.io.BufferedReader(new java.io.StringReader("")), new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8), java.time.Clock.systemUTC(), null,
                name -> {
                    modelBuilt[0] = true;
                    return null;
                }, d -> { }, null);
        int code = ChatMain.run(new String[] {"chat", "--graph", "g.rl", "--base-url", "http://127.0.0.1:8080"}, env);
        assertFalse(modelBuilt[0], "no model is built without a key");
        String e = err.toString(StandardCharsets.UTF_8);
        assertEquals(ChatMain.USAGE_ERROR, code);
        assertEquals(ApiKey.MISSING + System.lineSeparator(), e);
        assertEquals(1, e.lines().count());
        assertTrue(ApiKey.MISSING.contains("GOOGLE_API_KEY"));
        assertEquals("", out.toString(StandardCharsets.UTF_8));
        assertFalse(e.contains(CANARY));
    }
}
