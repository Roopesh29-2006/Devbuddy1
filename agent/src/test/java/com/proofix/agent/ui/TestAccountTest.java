package com.proofix.agent.ui;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.proofix.agent.polyglot.LoginApp;
import com.proofix.agent.polyglot.PolyglotRepoService;
import com.proofix.agent.polyglot.TestLogin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.ServerSocket;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** "Use a test account?" on DevBuddy's page: the pages are looked at again, and the password is never written anywhere. */
class TestAccountTest {

    private static final ObjectMapper JSON = new ObjectMapper();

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
        String pages = List.of("/", "/about", "/orders", "/orders/<ref>/", "/profile", "/staff", "/logout").stream()
                .map(p -> "@app.get('" + p + "')\ndef p" + Integer.toHexString(p.hashCode()) + "(ref=0): pass\n").collect(Collectors.joining());
        Files.writeString(repo.resolve("app.py"), "from flask import Flask\napp = Flask(__name__)\n" + pages + "@app.post('/orders')\ndef add(): pass\n");
        events = new Events();
        telemetry = new TelemetryCollector(0);
        wb = new UiWorkbench(events, telemetry, new PolyglotRepoService(dir.resolve("data")));
        wb.cloneAndAnalyze(repo.toString());
    }

    @AfterEach
    void stop() {
        wb.close();
        telemetry.close();
        app.close();
    }

    private Map<String, Object> last(String type, int count) throws Exception {
        long until = System.currentTimeMillis() + 60_000;
        while (events.of(type).size() < count && System.currentTimeMillis() < until) Thread.sleep(30);
        assertEquals(count, events.of(type).size(), type);
        return events.of(type).get(count - 1);
    }

    private void idle() throws Exception {
        long until = System.currentTimeMillis() + 10_000;
        while (Boolean.TRUE.equals(wb.state().get("checkRunning")) && System.currentTimeMillis() < until) Thread.sleep(20);
    }

    private Map<String, Object> checkAll(String base) throws Exception {
        int n = events.of("sweep_done").size();
        assertEquals(true, wb.startCheckAll(JSON.valueToTree(Map.of("baseUrl", base, "levels", List.of(1))), null).get("accepted"));
        Map<String, Object> done = last("sweep_done", n + 1);
        idle();
        return done;
    }

    private Map<String, Object> logIn(String password) throws Exception {
        int n = events.of("login_done").size();
        assertEquals(Map.of("accepted", true), wb.startLogin(JSON.valueToTree(Map.of("user", LoginApp.USER, "password", password, "testAccount", true))));
        Map<String, Object> done = last("login_done", n + 1);
        idle();
        return done;
    }

    private void attached() throws Exception {
        wb.startOrAttach(true, "", app.base, "/about");
    }

    @Test
    @SuppressWarnings("unchecked")
    void theLoginOpensThePagesThatAskedForOne() throws Exception {
        attached();
        Map<String, Object> before = checkAll(app.base);
        assertEquals("4 pages need a login. Use a test account?", before.get("loginNote"));
        assertEquals(true, before.get("canLogIn"));

        Map<String, Object> done = logIn(LoginApp.PASSWORD);
        assertEquals(true, done.get("ok"), done.toString());
        assertEquals("Logged in with the test account.\n5 pages work with this account, 3 more than before.\n1 page is only for staff or other users.\n"
                + "1 page was skipped for safety: opening it may change something.", done.get("text"));
        assertEquals(List.of("Work with this account: 5", "Only for staff or other users: 1", "Skipped for safety, opening it may change something: 1", "Would change data, not opened: 1"),
                groups(done), "the working pages first");
        Map<Object, Object> status = ((List<Map<String, Object>>) done.get("rows")).stream().filter(r -> "GET".equals(r.get("method")))
                .collect(Collectors.toMap(r -> r.get("path"), r -> r.get("status")));
        assertEquals(Map.of("/", "PASS", "/about", "PASS", "/orders", "PASS", "/orders/A7/", "PASS", "/profile", "PASS", "/staff", "AUTH", "/logout", "SKIPPED"), status);
        assertEquals(1, app.posts());
        assertTrue(app.seen.stream().noneMatch(s -> s.contains("/logout")), app.seen.toString());

        checkAll(app.base); // still logged in: no second login, no second question
        assertEquals(true, last("login_done", 2).get("ok"));
        assertEquals(false, last("sweep_done", 2).get("canLogIn"));
        assertEquals(1, app.posts());

        assertEquals(true, wb.stopApp().get("forgot"));
        assertEquals(false, wb.state().get("loggedIn"));
        app.seen.clear();
        checkAll(app.base);
        assertTrue(app.seen.stream().noneMatch(s -> s.contains("+cookie")), "nothing of the login is left: " + app.seen);
    }

    /** A debug toolbar answers 200 to a page the account may not see: that page was not opened. */
    @Test
    void aRedirectThatAToolbarHoldsBackIsNoOpenedPage() throws Exception {
        app.toolbar = true;
        attached();
        assertEquals("4 pages need a login. Use a test account?", checkAll(app.base).get("loginNote"));
        assertEquals("Logged in with the test account.\n5 pages work with this account, 3 more than before.\n1 page only redirects.\n"
                + "1 page was skipped for safety: opening it may change something.", logIn(LoginApp.PASSWORD).get("text"));
    }

    /** Every page is in one group, so the numbers add up. */
    @Test
    void aPageWithoutARealAddressHasItsOwnGroup() throws Exception {
        app.noLinks = true;
        attached();
        checkAll(app.base);
        Map<String, Object> done = logIn(LoginApp.PASSWORD);
        assertEquals("Logged in with the test account.\n4 pages work with this account, 2 more than before.\n1 page is only for staff or other users.\n"
                + "1 page needs a real address.\n1 page was skipped for safety: opening it may change something.", done.get("text"));
        assertEquals(List.of("Work with this account: 4", "Only for staff or other users: 1", "Need a real address: 1",
                "Skipped for safety, opening it may change something: 1", "Would change data, not opened: 1"), groups(done));
    }

    @SuppressWarnings("unchecked")
    private static List<String> groups(Map<String, Object> done) {
        Map<Object, Long> n = ((List<Map<String, Object>>) done.get("rows")).stream()
                .collect(Collectors.groupingBy(r -> r.get("group"), java.util.LinkedHashMap::new, Collectors.counting()));
        return n.entrySet().stream().map(e -> e.getKey() + ": " + e.getValue()).toList();
    }

    @Test
    void aWrongPasswordTestsNothing() throws Exception {
        attached();
        checkAll(app.base);
        Map<String, Object> done = logIn("wrong");
        assertEquals("The app didn't accept this email or password. Nothing was tested.", done.get("text"));
        assertEquals(false, done.get("ok"));
        assertNull(done.get("rows"));
        assertEquals(false, wb.state().get("loggedIn"));
        assertEquals(1, app.posts());
    }

    @Test
    void aLoginThatIsLostGivesNoResult() throws Exception {
        attached();
        checkAll(app.base);
        app.forgetsAfter = 3;
        Map<String, Object> done = logIn(LoginApp.PASSWORD);
        assertTrue(String.valueOf(done.get("text")).startsWith(TestLogin.LOST), done.toString());
        assertNull(done.get("rows"));
        assertNull(done.get("opened"));
        assertEquals(1, app.posts(), "never logged in again by itself");
        assertEquals(false, wb.state().get("loggedIn"));
    }

    @Test
    void nothingIsSentWithoutTheTickOrBeforeACheck() throws Exception {
        attached();
        Map<String, Object> full = Map.of("user", "a", "password", "b", "testAccount", true);
        assertTrue(String.valueOf(wb.startLogin(JSON.valueToTree(full)).get("why")).startsWith("Check all pages first"));
        checkAll(app.base);
        assertTrue(String.valueOf(wb.startLogin(JSON.valueToTree(Map.of("user", "a", "password", "b"))).get("why")).startsWith("Tick"));
        assertTrue(String.valueOf(wb.startLogin(JSON.valueToTree(Map.of("user", "a", "password", "b", "testAccount", "true"))).get("why")).startsWith("Tick"));
        assertEquals(0, app.posts());
    }

    @Test
    void aLoginAtAnotherSiteIsSaidInsteadOfAsked() throws Exception {
        app.loginAddress = "https://id.example.test/oauth2/authorize";
        attached();
        Map<String, Object> done = checkAll(app.base);
        assertEquals("4 pages need a login. This app logs in through another site. DevBuddy can't do that yet.", done.get("loginNote"));
        assertEquals(false, done.get("canLogIn"));
    }

    /** A careless app prints the password and its cookies in every form, before and after the login, and until its last line. */
    @Test
    void noSecretIsSavedShownOrLogged() throws Exception {
        int port;
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        String base = "http://127.0.0.1:" + port;
        String classes = Path.of(LoginApp.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString().replace('\\', '/');
        Map<String, Object> started = wb.startOrAttach(false, "java -cp \"" + classes + "\" " + LoginApp.class.getName() + " " + port, base, "/about", "", false);
        assertEquals(true, started.get("ok"), started.toString());
        checkAll(base);
        assertEquals(false, logIn("other-" + LoginApp.PASSWORD + "-x9").get("ok"));
        assertEquals(true, logIn(LoginApp.PASSWORD).get("ok"));
        checkAll(base);
        String shown = JSON.writeValueAsString(events.after(0)) + wb.state();
        assertEquals(true, wb.stopApp().get("stopped"));

        List<String> forms = new ArrayList<>();
        String p = LoginApp.PASSWORD;
        String form = URLEncoder.encode(p, StandardCharsets.UTF_8);
        String json = JSON.writeValueAsString(p);
        forms.addAll(List.of(p, form, form.replace("+", "%20"), "Zq7&amp;k", json.substring(1, json.length() - 1), "Zq7", "csrf-", "sid-"));
        int files = 0;
        boolean printed = false;
        try (var all = Files.walk(dir)) {
            for (Path f : all.filter(Files::isRegularFile).toList()) {
                String text = Files.readString(f, StandardCharsets.ISO_8859_1);
                files++;
                printed |= text.contains("PRINTED plain=***") && text.contains("json={\"p\":\"***\"}");
                for (String s : forms) assertFalse(text.contains(s), s + " is in " + f);
            }
        }
        assertTrue(files > 2 && printed, "the app's lines are there, without the secrets");
        assertTrue(shown.contains("PRINTED plain=***"), "the page shows them clean too");
        for (String s : forms) assertFalse(shown.contains(s), s + " is on the page");
        assertFalse(shown.contains(LoginApp.USER));
    }
}
