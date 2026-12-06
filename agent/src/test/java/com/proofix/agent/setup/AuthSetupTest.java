package com.proofix.agent.setup;

import com.proofix.agent.chats.Redact;
import com.proofix.runner.angio.AngioException;
import com.proofix.runner.angio.RequestAuth;
import com.proofix.runner.angio.Secrets;
import com.proofix.runner.angio.VerifiedTarget;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AuthSetupTest {

    static DevBuddyConfig cfg(String auth) throws Exception {
        return DevBuddyConfig.parse("target: {mode: attach, port: 8080}\nready: {healthUrl: /health}\nauth: " + auth + "\n");
    }

    @Test
    void headerFromConfigAndEnvAndRedactedEverywhere() throws Exception {
        Secrets s = new Secrets();
        RequestAuth a = AuthSetup.from(cfg("{type: header, headerName: X-Api-Key, headerValueEnv: MY_KEY}").auth(),
                Map.of("MY_KEY", "key-9f8e7d6c")::get, s, HttpClient.newHttpClient(), VerifiedTarget.loopback("http://localhost:8080"));
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:8080/"));
        a.apply(b);
        assertEquals("key-9f8e7d6c", b.build().headers().firstValue("X-Api-Key").orElseThrow());
        String red = new Redact(null, s).text("sent X-Api-Key: key-9f8e7d6c to the app");
        assertFalse(red.contains("key-9f8e7d6c"));
        assertTrue(red.contains("[hidden]"));
    }

    @Test
    void noneSendsNothingAndAMissingVariableIsNamed() throws Exception {
        assertEquals("none", AuthSetup.from(cfg("{type: none}").auth(), k -> null, new Secrets(), null, null).describe());
        String why = assertThrows(AngioException.class, () -> AuthSetup.from(cfg("{type: header}").auth(), k -> null,
                new Secrets(), null, null)).getMessage();
        assertTrue(why.contains(DevBuddyConfig.TOKEN_ENV), why);
    }
}
