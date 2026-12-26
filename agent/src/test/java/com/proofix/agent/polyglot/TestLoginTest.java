package com.proofix.agent.polyglot;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A login counts only when a page that asked for one opens; it is sent once, and only to the app itself. */
class TestLoginTest {

    LoginApp app;

    @BeforeEach
    void start() throws Exception {
        app = new LoginApp();
    }

    @AfterEach
    void stop() {
        app.close();
    }

    private String logIn(TestLogin l, String... asked) throws Exception {
        return l.logIn(List.of(app.loginAddress + "?next=/orders"), List.of(asked));
    }

    private TestLogin right() throws Exception {
        return new TestLogin(app.base, LoginApp.USER, LoginApp.PASSWORD);
    }

    @Test
    void theRightPasswordOpensAPage() throws Exception {
        TestLogin l = right();
        assertNull(logIn(l, "/orders"));
        assertEquals(1, app.posts());
        try (HttpClient http = TestLogin.client()) {
            assertTrue(l.works(http));
            assertTrue(l.look(http, "/orders").opens());
            assertEquals(403, l.look(http, "/staff").status());
            app.sessions.clear();
            assertFalse(l.works(http), "the app forgot the login");
            assertTrue(l.look(http, "/orders").asks());
        }
    }

    @Test
    void aWrongPasswordIsSaidThoughTheAppAnswers200AndIsNeverTriedAgain() throws Exception {
        assertEquals(TestLogin.WRONG, logIn(new TestLogin(app.base, LoginApp.USER, "wrong"), "/orders", "/profile"));
        assertEquals(1, app.posts());
    }

    @Test
    void aDebugToolbarThatAnswers200ToEverythingIsNoObstacle() throws Exception {
        app.toolbar = true;
        assertEquals(TestLogin.WRONG, logIn(new TestLogin(app.base, LoginApp.USER, "wrong"), "/orders"));
        assertNull(logIn(right(), "/orders"));
    }

    @Test
    void aPageThatOpensForEverybodyProvesNothing() throws Exception {
        assertEquals(TestLogin.WRONG, logIn(new TestLogin(app.base, LoginApp.USER, "wrong"), "/about"));
    }

    @Test
    void anAccountThatMayOpenNothingIsNotCalledAWrongPassword() throws Exception {
        assertTrue(logIn(right(), "/staff").startsWith("The app may have accepted the login"));
    }

    @Test
    void anotherSiteGetsNothing() throws Exception {
        try (LoginApp other = new LoginApp()) {
            assertEquals(TestLogin.OTHER_SITE, right().logIn(List.of("https://login.example.test/oauth2/authorize"), List.of("/orders")));
            assertEquals(TestLogin.OTHER_SITE, right().logIn(List.of(other.base + "/accounts/login/"), List.of("/orders")));
            app.formAction = other.base + "/accounts/login/";
            assertEquals(TestLogin.OTHER_SITE, logIn(right(), "/orders"));
            assertEquals(List.of(), other.seen);
            assertEquals(0, app.posts());
        }
    }

    @Test
    void cookiesGoOnlyToTheAppsOwnAddressAndPort() throws Exception {
        TestLogin l = right();
        assertNull(logIn(l, "/orders"));
        int port = URI.create(app.base).getPort();
        assertTrue(cookie(l, app.base + "/orders").contains("sid="));
        assertTrue(cookie(l, "http://localhost:" + port + "/orders").contains("sid="));
        for (String to : List.of("http://127.0.0.1:" + (port == 65535 ? 1 : port + 1) + "/orders", "https://127.0.0.1:" + port + "/orders", "http://example.test:" + port + "/orders",
                "http://127.0.0.1/orders", "http://127.0.0.1.example.test:" + port + "/")) {
            assertEquals("", cookie(l, to), to);
        }
        l.forget();
        assertEquals("", cookie(l, app.base + "/orders"));
        assertTrue(l.ended());
    }

    private static String cookie(TestLogin l, String to) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(to));
        l.apply(b, URI.create(to));
        return b.build().headers().firstValue("Cookie").orElse("");
    }

    /** Most pages may lead to one that only asks a known person for the password again. */
    @Test
    void everyLoginPageTheAppNamesIsReadButOnlyOneLoginIsSent() throws Exception {
        assertTrue(right().logIn(List.of("/reauth"), List.of("/orders")).startsWith("DevBuddy found no login form"));
        assertEquals(0, app.posts());
        assertNull(right().logIn(List.of("/reauth?next=/x", "https://id.example.test/login", "/accounts/login/"), List.of("/orders")));
        assertEquals(1, app.posts());
    }

    @Test
    void aCaptchaIsNotTried() throws Exception {
        app.extra = "<div class='g-recaptcha' data-sitekey='x'></div>";
        assertEquals("This login has a captcha. DevBuddy can't pass it.", logIn(right(), "/orders"));
        assertEquals(0, app.posts());
    }

    @Test
    void cookiesAreKeptAndDroppedAsInABrowser() throws Exception {
        TestLogin l = right();
        URI from = URI.create(app.base + "/shop/login");
        set(l, from, "a=1; Path=/", "b=2; Path=/shop", "c=3; Domain=example.test", "d=4", "e=5; Path=/; Secure", "f=6; Path=/shopping");
        assertEquals("a=1; b=2; d=4; e=5", cookie(l, app.base + "/shop/x"));
        assertEquals("a=1; e=5", cookie(l, app.base + "/"));
        set(l, from, "a=; Path=/; Max-Age=0", "e=x; Path=/; expires=Thu, 01-Jan-1970 00:00:00 GMT", "b=7; Path=/shop; Max-Age=60");
        assertEquals("b=7; d=4", cookie(l, app.base + "/shop/x"));
    }

    private static void set(TestLogin l, URI from, String... lines) {
        l.learn(from, java.net.http.HttpHeaders.of(java.util.Map.of("Set-Cookie", List.of(lines)), (a, b) -> true));
    }

    @Test
    void nothingSecretIsInATextAboutIt() throws Exception {
        TestLogin l = right();
        assertNull(logIn(l, "/orders"));
        assertEquals("TestLogin", l.toString());
        for (String c : app.cookiesGiven) assertEquals("x ***", l.clean("x " + c));
        assertEquals("pw=*** ", l.clean("pw=" + LoginApp.PASSWORD + " "));
    }
}
