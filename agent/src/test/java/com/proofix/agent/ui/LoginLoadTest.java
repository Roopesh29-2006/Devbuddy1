package com.proofix.agent.ui;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.proofix.agent.polyglot.LoginApp;
import com.proofix.agent.polyglot.LoginGate;
import com.proofix.agent.polyglot.PolyglotRepoService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Quick Check and "can it handle N users?" with a test account. */
class LoginLoadTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String LOST = "The login was lost. The app asked for it again, so there is no verdict. "
            + "Press Check All Endpoints to log in again, then repeat the test.";

    @TempDir
    Path dir;
    LoginApp app;
    Events events;
    TelemetryCollector telemetry;
    UiWorkbench wb;

    @BeforeEach
    void start() throws Exception {
        app = new LoginApp();
        Path repo = Files.createDirectories(dir.resolve("repo"));
        Files.writeString(repo.resolve("requirements.txt"), "flask\n");
        String pages = List.of("/", "/orders", "/profile", "/staff").stream()
                .map(p -> "@app.get('" + p + "')\ndef p" + Integer.toHexString(p.hashCode()) + "(): pass\n").collect(Collectors.joining());
        Files.writeString(repo.resolve("app.py"), "from flask import Flask\napp = Flask(__name__)\n" + pages);
        events = new Events();
        telemetry = new TelemetryCollector(0);
        wb = new UiWorkbench(events, telemetry, new PolyglotRepoService(dir.resolve("data")));
        wb.cloneAndAnalyze(repo.toString());
        wb.startOrAttach(true, "", app.base, "/");
    }

    @AfterEach
    void stop() {
        wb.close();
        telemetry.close();
        app.close();
    }

    private Map<String, Object> last(String type, int count) throws Exception {
        long until = System.currentTimeMillis() + 90_000;
        while ((events.of(type).size() < count || Boolean.TRUE.equals(wb.state().get("checkRunning"))) && System.currentTimeMillis() < until) Thread.sleep(20);
        assertEquals(count, events.of(type).size(), type);
        return events.of(type).get(count - 1);
    }

    private void logIn() throws Exception {
        wb.startCheckAll(JSON.valueToTree(Map.of("baseUrl", app.base, "levels", List.of(1))), null);
        assertEquals(true, last("sweep_done", 1).get("canLogIn"));
        wb.startLogin(JSON.valueToTree(Map.of("user", LoginApp.USER, "password", LoginApp.PASSWORD, "testAccount", true)));
        Map<String, Object> done = last("login_done", 1);
        assertEquals(true, done.get("ok"), done.toString());
        app.seen.clear();
        for (String t : SAID) before.put(t, events.of(t).size());
    }

    private static final List<String> SAID = List.of("agent", "notice", "verdict", "quick_check_done", "level", "error");
    private final Map<String, Integer> before = new java.util.HashMap<>();

    /** Since the login: Check All has its own results. */
    private List<Map<String, Object>> since(String type) {
        return events.of(type).subList(before.getOrDefault(type, 0), events.of(type).size());
    }

    private Map<String, Object> check(String path) throws Exception {
        int n = events.of("quick_check_done").size();
        assertEquals(true, wb.startQuickCheck(JSON.valueToTree(Map.of("baseUrl", app.base, "method", "GET", "path", path, "levels", List.of(2, 4), "secondsPerLevel", 2))).get("accepted"));
        return last("quick_check_done", n + 1);
    }

    private Map<String, Object> ask(String question, String path) throws Exception {
        int n = events.of("quick_check_done").size();
        assertEquals(true, wb.handleChatQuestion(question, JSON.valueToTree(Map.of("baseUrl", app.base, "method", "GET", "path", path))).get("accepted"));
        return last("quick_check_done", n + 1);
    }

    private String everythingSaid() {
        return SAID.stream().flatMap(t -> since(t).stream()).map(String::valueOf).collect(Collectors.joining("\n"));
    }

    @Test
    void aPageBehindTheLoginIsMeasured() throws Exception {
        assertEquals(LoginGate.ONE, check("/orders").get("error"));
        logIn();
        Map<String, Object> done = check("/orders");
        assertNull(done.get("error"));
        assertTrue(String.valueOf(done.get("summary")).endsWith("All users shared one test account."), done.toString());
        assertTrue(app.seen.stream().filter(s -> s.startsWith("GET /orders +cookie")).count() > 20, "load with the login");
        assertTrue(String.valueOf(wb.generateProofCard().get("card")).contains("All users shared one test account."));
        assertEquals(0, app.posts(), "no second login");
        assertFalse(everythingSaid().contains(LoginApp.PASSWORD));
        app.cookiesGiven.forEach(c -> assertFalse(everythingSaid().contains(c)));
    }

    @Test
    void sustainUsesTheLoginToo() throws Exception {
        logIn();
        Map<String, Object> done = ask("can it handle 100 users?", "/orders");
        assertTrue(String.valueOf(done.get("verdict")).startsWith("CAN SUSTAIN 100 users"), done.toString());
        assertTrue(String.valueOf(done.get("summary")).contains("All users shared one test account."), done.toString());
        assertEquals(1, app.seen.stream().filter(s -> s.equals("GET /orders")).count(), "only the one look as a stranger has no login");
    }

    private void lost(Map<String, Object> done) {
        assertEquals(LOST, done.get("error"));
        assertNull(done.get("verdict"));
        assertEquals(true, done.get("lost"));
        assertTrue(since("verdict").isEmpty() && since("level").isEmpty(), "no verdict and no numbers");
        assertEquals(false, wb.generateProofCard().get("ok"));
        assertEquals(false, wb.state().get("loggedIn"));
        assertEquals(0, app.posts(), "never logs in again by itself");
        assertFalse(everythingSaid().matches("(?s).*(HEALTHY|SUSTAIN|FAST ENOUGH).*"), everythingSaid());
    }

    @Test
    void aLoginLostInTheMiddleGivesNoVerdict() throws Exception {
        logIn();
        app.forgetsAfter = app.opened.get() + 60;
        lost(check("/orders"));
        assertTrue(app.seen.stream().filter(s -> s.startsWith("GET /orders")).count() < 100, "it stopped at once");
        assertFalse(everythingSaid().contains("NOT KNOWN"));
    }

    @Test
    void sustainStopsToo() throws Exception {
        logIn();
        app.forgetsAfter = app.opened.get() + 60;
        lost(ask("can it handle 100 users?", "/orders"));
    }

    /** The home page opens for everybody, so only another page can show that the login is gone. */
    @Test
    void aLoginLostBehindAPublicPageIsNoticedToo() throws Exception {
        logIn();
        app.sessions.clear();
        lost(check("/"));
    }

    @Test
    void aLoginPageThatAnswers200IsNeverAGoodResult() throws Exception {
        app.inPlace = true;
        assertEquals(LoginGate.ONE, check("/orders").get("error"), "without a login");
        assertTrue(app.seen.stream().filter(s -> s.startsWith("GET /orders")).count() < 5, "no load was sent");
        logIn();
        assertNull(check("/orders").get("error"));
        int verdicts = events.of("verdict").size();
        app.forgetsAfter = app.opened.get() + 60;
        Map<String, Object> done = check("/orders");
        assertEquals(LOST, done.get("error"));
        assertEquals(verdicts, events.of("verdict").size());
    }

    @Test
    void aPageForOthersIsNotTested() throws Exception {
        logIn();
        assertEquals("This test account may not open this page.", check("/staff").get("error"));
        assertEquals(true, wb.state().get("loggedIn"), "the login itself still works");
    }

    /** Stop forgets the account, also in the middle of a test, and that is not called a lost login. */
    @Test
    void stopEndsATestWithTheLogin() throws Exception {
        logIn();
        int n = events.of("quick_check_done").size();
        wb.startQuickCheck(JSON.valueToTree(Map.of("baseUrl", app.base, "method", "GET", "path", "/orders", "levels", List.of(2), "secondsPerLevel", 20)));
        while (app.seen.stream().filter(s -> s.startsWith("GET /orders")).count() < 50) Thread.sleep(10);
        wb.stopApp();
        Map<String, Object> done = last("quick_check_done", n + 1);
        assertEquals("You pressed Stop, so the test ended. There is no verdict.", done.get("error"));
        assertTrue(since("verdict").isEmpty());
    }

    /** What DevBuddy sends to a public page of an app without a login has no cookie. */
    @Test
    void withoutALoginThereIsNone() throws Exception {
        Map<String, Object> done = check("/");
        assertNull(done.get("error"));
        assertFalse(String.valueOf(done.get("summary")).contains("test account"));
        assertTrue(app.seen.stream().noneMatch(s -> s.contains("+cookie")));
    }
}
