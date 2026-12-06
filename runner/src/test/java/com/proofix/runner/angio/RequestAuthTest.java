package com.proofix.runner.angio;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** auth header and login-request flows; values never appear in messages or descriptions. */
class RequestAuthTest {

    static final String USER = "alice-user";
    static final String PASS = "s3cret-Passw0rd";
    static final Map<String, String> ENV = Map.of("APP_USER", USER, "APP_PASS", PASS, "DEVBUDDY_AUTH_TOKEN", "tok-abcdef123");

    HttpServer server;
    final AtomicReference<String> lastBody = new AtomicReference<>();
    final AtomicInteger session = new AtomicInteger();
    VerifiedTarget target;
    final HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/login", x -> {
            String body = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            lastBody.set(body);
            boolean ok = body.contains(USER) && body.contains(PASS);
            int n = session.incrementAndGet();
            if (!ok) {
                x.sendResponseHeaders(401, -1);
            } else if (x.getRequestURI().getQuery() != null && x.getRequestURI().getQuery().contains("json")) {
                byte[] b = ("{\"data\":{\"jwt\":\"jwt-value-" + n + "\"}}").getBytes(StandardCharsets.UTF_8);
                x.sendResponseHeaders(200, b.length);
                x.getResponseBody().write(b);
            } else {
                x.getResponseHeaders().add("Set-Cookie", "SESSION=sess-value-" + n + "; Path=/; HttpOnly");
                x.getResponseHeaders().add("Location", "/");
                x.sendResponseHeaders(302, -1);
            }
            x.close();
        });
        server.start();
        target = VerifiedTarget.loopback("http://127.0.0.1:" + server.getAddress().getPort());
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    static String headerOf(RequestAuth a, String name) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1/"));
        a.apply(b);
        return b.build().headers().firstValue(name).orElse(null);
    }

    static RequestAuth.LoginSpec spec(String path, RequestAuth.TokenFrom from) {
        return new RequestAuth.LoginSpec("POST", path, "application/json",
                "{\"u\":\"${env:APP_USER}\",\"p\":\"${env:APP_PASS}\"}", from, "data.jwt", "Authorization", "Bearer ");
    }

    @Test
    void headerComesFromTheEnvironment() throws Exception {
        Secrets s = new Secrets();
        RequestAuth a = RequestAuth.header("Authorization", "Bearer ", "DEVBUDDY_AUTH_TOKEN", ENV::get, s);
        assertEquals("Bearer tok-abcdef123", headerOf(a, "Authorization"));
        assertEquals("header Authorization", a.describe());
        assertFalse(a.toString().contains("tok-"));
        assertEquals("x [hidden] y", s.redact("x Bearer tok-abcdef123 y"));
        String why = assertThrows(AngioException.class, () -> RequestAuth.header("X", "", "MISSING_VAR", ENV::get, new Secrets())).getMessage();
        assertTrue(why.contains("MISSING_VAR"));
    }

    @Test
    void loginKeepsTheCookieAndLogsInAgainOnceAfter401() throws Exception {
        Secrets s = new Secrets();
        RequestAuth a = RequestAuth.login(spec("/login", RequestAuth.TokenFrom.COOKIE), ENV::get, s, client, target);
        assertEquals("SESSION=sess-value-1", headerOf(a, "Cookie"));
        assertEquals(1, a.logins());
        assertTrue(a.onUnauthorized());
        assertEquals("SESSION=sess-value-2", headerOf(a, "Cookie"));
        assertFalse(a.onUnauthorized(), "only one re-login per run");
        assertEquals(2, session.get());
        String everything = "body " + lastBody.get() + " cookie sess-value-2 user " + USER + " pass " + PASS;
        String red = s.redact(everything);
        assertFalse(red.contains(PASS) || red.contains(USER) || red.contains("sess-value-2"), red);
        assertFalse(a.describe().contains(PASS));
    }

    @Test
    void loginTakesATokenFromJson() throws Exception {
        RequestAuth a = RequestAuth.login(spec("/login?json", RequestAuth.TokenFrom.JSON), ENV::get, new Secrets(), client, target);
        assertEquals("Bearer jwt-value-1", headerOf(a, "Authorization"));
    }

    @Test
    void aFailedLoginSaysWhyWithoutValues() {
        Map<String, String> wrong = Map.of("APP_USER", USER, "APP_PASS", "wrong-password");
        String why = assertThrows(AngioException.class,
                () -> RequestAuth.login(spec("/login", RequestAuth.TokenFrom.COOKIE), wrong::get, new Secrets(), client, target)).getMessage();
        assertTrue(why.contains("HTTP 401"), why);
        assertFalse(why.contains("wrong-password"));
        String missing = assertThrows(AngioException.class,
                () -> RequestAuth.login(spec("/login", RequestAuth.TokenFrom.COOKIE), Map.<String, String>of()::get, new Secrets(), client, target)).getMessage();
        assertTrue(missing.contains("APP_USER"), missing);
    }
}
