package com.proofix.agent.setup;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DevBuddyConfigTest {

    static final String MIN = """
            target: {mode: local, appDir: app, port: 8080}
            start: {jar: target/*.jar}
            ready: {healthUrl: /actuator/health}
            """;

    static String msg(String yml) {
        return assertThrows(DevBuddyConfig.ConfigException.class, () -> DevBuddyConfig.parse(yml)).getMessage();
    }

    @Test
    void defaultsAreSafe() throws Exception {
        DevBuddyConfig c = DevBuddyConfig.parse(MIN);
        assertEquals(2000, c.load().maxRequestsPerSecond());
        assertEquals(0.20, c.load().stopErrorRate());
        assertEquals(5, c.load().stopErrorSeconds());
        assertEquals(15, c.load().maxTotalMinutes());
        assertEquals(DevBuddyConfig.AuthType.NONE, c.auth().type());
        assertTrue(c.pages().allowWrite().isEmpty());
    }

    @Test
    void targetRateIsUsersOverThinkTime() throws Exception {
        DevBuddyConfig c = DevBuddyConfig.parse(MIN + "load: {targetUsers: 10000, secondsBetweenClicks: 10}\n");
        assertEquals(1000, c.load().targetRate());
        assertEquals("10,000 people, each clicking every 10 seconds, send about 1,000 requests per second (10,000 / 10).",
                c.load().explain());
        assertEquals(1000, c.load().targetP95Ms());
    }

    @Test
    void typosAndBadValuesAreRefusedByName() {
        assertTrue(msg(MIN + "lod: {}\n").contains("unknown field lod"));
        assertTrue(msg(MIN + "load: {targetUser: 5}\n").contains("unknown field load.targetUser"));
        assertTrue(msg(MIN + "load: {maxRequestsPerSecond: 999999}\n").contains("load.maxRequestsPerSecond"));
        assertTrue(msg(MIN.replace("/actuator/health", "actuator")).contains("ready.healthUrl"));
        assertTrue(msg("target: {mode: local}\nready: {healthUrl: /}\n").contains("target.appDir"));
        assertTrue(msg(MIN + "pages: {allowWrite: ['GET /a']}\n").contains("allowWrite"));
        assertTrue(msg(MIN + "target2: 1\n").contains("unknown field"));
    }

    @Test
    void remoteNeedsHttpsUrl() throws Exception {
        String base = "ready: {healthUrl: /health}\n";
        assertTrue(msg("target: {mode: remote, url: 'http://staging.example.com'}\n" + base).contains("https://"));
        DevBuddyConfig c = DevBuddyConfig.parse("target: {mode: remote, url: 'https://staging.example.com/'}\n" + base);
        assertEquals("https://staging.example.com", c.target().baseUrl());
        assertTrue(msg("target: {mode: attach, url: 'https://x.example.com'}\n" + base).contains("only for remote"));
    }

    @Test
    void loginRequestPlaceholdersAreCheckedNotFilled() throws Exception {
        DevBuddyConfig c = DevBuddyConfig.parse(MIN + """
                auth:
                  type: login-request
                  login: {path: /login, body: '{"u":"${env:APP_USER}","p":"${env:APP_PASS}"}', tokenFrom: json, tokenField: jwt}
                """);
        assertEquals(DevBuddyConfig.TokenFrom.JSON, c.auth().login().tokenFrom());
        assertTrue(c.auth().login().body().contains("${env:APP_PASS}"));
        assertTrue(msg(MIN + "auth: {type: login-request, login: {path: /login, body: '${env:1bad}'}}\n").contains("placeholder"));
        assertTrue(msg(MIN + "auth: {type: header, login: {path: /x}}\n").contains("only used with"));
    }

    @Test
    void pagesAreNormalised() throws Exception {
        DevBuddyConfig c = DevBuddyConfig.parse(MIN + "pages: {include: ['get /a/{id}'], allowWrite: ['post /a'], samples: {id: 7}}\n");
        assertEquals("GET /a/{id}", c.pages().include().get(0));
        assertEquals("POST /a", c.pages().allowWrite().get(0));
        assertEquals("7", c.pages().samples().get("id"));
        assertFalse(c.toString().contains("target/*.jar")); // start commands never printed
    }
}
