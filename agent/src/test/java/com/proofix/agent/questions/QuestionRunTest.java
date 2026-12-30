package com.proofix.agent.questions;

import com.proofix.agent.ScriptedLlm;
import com.proofix.agent.chats.Redact;
import com.proofix.agent.polyglot.AppAgain;
import com.proofix.agent.polyglot.InsideLook;
import com.proofix.agent.polyglot.LoginApp;
import com.proofix.agent.polyglot.PageLook;
import com.proofix.agent.polyglot.PolyglotRepoService;
import com.proofix.agent.polyglot.TestLogin;
import com.proofix.runner.polyglot.PolyglotEndpoint;
import io.reactivex.rxjava3.schedulers.Schedulers;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** From the approval to the saved result, on a small app with a login. */
@SuppressWarnings("unchecked")
class QuestionRunTest {

    @TempDir
    Path dir;
    private final ScriptedLlm ai = new ScriptedLlm();
    private final List<String> asked = new ArrayList<>();
    private boolean yes = true;

    private static PolyglotEndpoint page(String method, String path) {
        return new PolyglotEndpoint(method, path, "secret_file.py", 7, "flask", "handler");
    }

    private static final List<PolyglotEndpoint> PAGES = List.of(page("GET", "/about"), page("GET", "/orders/<ref>/"), page("GET", "/staff"), page("GET", "/logout"),
            page("GET", "/orders/<ref>/delete"), page("POST", "/orders"), page("GET", "/hook/sk9f8a7b6c5d4e3f"));

    private Map<String, Object> run(LoginApp app, TestLogin login, boolean withAi, boolean namesOnly) throws Exception {
        try (PolyglotRepoService service = new PolyglotRepoService(dir)) {
            return new QuestionRun(service, AppAgain.asItRuns(null, login), app.base, login, ask -> {
                asked.add(ask.question());
                return yes;
            }, new QuestionRun.Ai(withAi ? ai : null, "some-model", d -> { }, Schedulers.computation(), new Redact("canary-key")), Clock.systemDefaultZone(), () -> false,
                    t -> t.contains("127.0.0.1"), (type, e) -> { }).run(PAGES, namesOnly);
        }
    }

    private static List<String> texts(Object list, String key) {
        return ((List<Map<String, Object>>) list).stream().map(m -> String.valueOf(m.get(key))).sorted().toList();
    }

    @Test
    void withoutALoginItOpensOnlyWhatItMayAndSaysTheRest() throws Exception {
        try (LoginApp app = new LoginApp()) {
            ai.reply("{\"suspicious\":[],\"healthy\":[]}");
            Map<String, Object> done = run(app, null, true, false);
            assertTrue(asked.get(0).contains("up to 4 of its 7 pages") && asked.get(0).contains("Is this a test database, not real customers' data?") && asked.get(0).contains("2 pages whose names say so stay closed")
                    && asked.get(0).contains("at most 10 calls"), asked.toString());
            assertEquals(List.of("GET /about"), texts(done.get("pages"), "page"));
            assertEquals(List.of("never opened: it may change something", "never opened: it may change something", "not looked at, needs login", "not looked at, needs login", "not looked at, needs login"),
                    texts(done.get("notLooked"), "why"));
            assertTrue(app.seen.stream().noneMatch(s -> s.contains("logout") || s.contains("delete") || s.startsWith("POST")), app.seen.toString());
            String facts = ((List<Map<String, Object>>) done.get("pages")).get(0).get("facts").toString();
            assertTrue(facts.contains("database calls per request: not measured"), facts);
            assertTrue(facts.matches("(?s).*time with 10 users: usually .* ms \\(from \\d+ requests\\).*"), facts);
            assertEquals(QuestionRun.BLIND, done.get("blind"), "no look inside: said, not hidden");
            assertTrue(asked.get(0).startsWith("The questions will be weak: DevBuddy can't look inside your app"), "said before the run");
            assertEquals(1, asked.size(), "asked once");
            assertTrue(((String) done.get("trouble")).startsWith("The AI picked no suspicious page"), "never an empty result");
            assertEquals(3, ((List<Map<String, Object>>) done.get("fixed")).stream().filter(q -> q.get("fixed").equals(true) && q.get("fact").equals(FixedQuestions.NOTE)).count());
            assertEquals("some-model", done.get("model"));
            assertTrue(Files.readString(Path.of((String) done.get("saved"))).contains("\"model\" : \"some-model\""));
        }
    }

    /** [SEC] What leaves this computer, on an app full of things that must not. */
    @Test
    void nothingSecretIsSent() throws Exception {
        try (LoginApp app = new LoginApp()) {
            TestLogin login = new TestLogin(app.base, LoginApp.USER, LoginApp.PASSWORD);
            assertEquals(null, login.logIn(List.of("/accounts/login/"), List.of("/orders/A7/")));
            ai.reply("{\"suspicious\":[],\"healthy\":[]}");
            Map<String, Object> done = run(app, login, true, false);
            assertEquals(List.of("GET /about", "GET /hook/sk9f8a7b6c5d4e3f", "GET /orders/<ref>/"), texts(done.get("pages"), "page"));
            assertTrue(texts(done.get("notLooked"), "why").contains("This test account may not open this page."));
            assertEquals(1, app.posts(), "only the person's own login");
            String sent = ScriptedLlm.contentsText(ai.requests.get(0));
            assertTrue(sent.contains("GET /orders/<ref>/"), sent);
            List<String> never = new ArrayList<>(app.cookiesGiven);
            never.addAll(app.sessions);
            never.addAll(List.of(LoginApp.PASSWORD, LoginApp.USER, "A7", "sk9f8a7b", "127.0.0.1", app.base, "secret_file", "handler", "canary-key", dir.toString()));
            for (String s : never) assertFalse(sent.contains(s), s);
            try (Stream<Path> files = Files.walk(dir)) {
                for (Path f : files.filter(Files::isRegularFile).toList()) {
                    String text = Files.readString(f, java.nio.charset.StandardCharsets.ISO_8859_1);
                    for (String s : List.of(LoginApp.PASSWORD, LoginApp.USER, "canary-key", app.sessions.iterator().next())) assertFalse(text.contains(s), f + " " + s);
                }
            }
        }
    }

    @Test
    void aLostLoginGivesNoQuestions() throws Exception {
        try (LoginApp app = new LoginApp()) {
            TestLogin login = new TestLogin(app.base, LoginApp.USER, LoginApp.PASSWORD);
            login.logIn(List.of("/accounts/login/"), List.of("/orders/A7/"));
            app.forgetsAfter = app.opened.get() + 12;
            Map<String, Object> done = run(app, login, true, false);
            assertTrue(((String) done.get("trouble")).startsWith("The login was lost. Nothing was sent to the AI."));
            assertEquals(0, ai.requests.size());
            assertEquals(1, app.posts(), "never logged in again");
        }
    }

    /** Seen on FlaskBB: five suspicious pages, and not one question. */
    @Test
    void whenNoQuestionIsAcceptedItSaysWhy() throws Exception {
        try (LoginApp app = new LoginApp()) {
            ai.reply("{\"suspicious\":[{\"page\":\"P1\",\"fact\":\"P1.F1\",\"why\":\"It takes time.\"}],\"healthy\":[]}").reply("{\"questions\":[]}");
            Map<String, Object> done = run(app, null, true, false);
            assertEquals(List.of(), done.get("questions"));
            assertEquals("The AI picked 1 page, but no question of it could be used. Most often: the AI wrote no question for this page. Here are 3 fixed questions. They are the same for every app.",
                    done.get("trouble"));
            assertEquals(3, ((List<?>) done.get("fixed")).size());
        }
    }

    @Test
    void missingPackagesAreSaidInTheOneQuestion() {
        String no = new QuestionRun.Proposal(8, 3, 0, false, "m", java.time.Duration.ofMinutes(1), false, InsideLook.off("you said no to installing the tracing packages").off(), 0).question();
        assertTrue(no.startsWith("The questions will be weak: DevBuddy can't look inside your app, because you said no to installing the tracing packages."), no);
        assertTrue(no.contains("start the app again and say yes to installing the tracing packages") && no.contains("Is this a test database"), no);
        assertTrue(new QuestionRun.Proposal(8, 3, 0, false, "m", java.time.Duration.ofMinutes(1), false, null, 0).question().startsWith("What could break your app?"));
    }

    /** Seen on the page: one long text, with "about 15 min, at most 15 min". */
    @Test
    void theApprovalIsShortLinesWithOneTime() {
        String q = new QuestionRun.Proposal(121, 59, 11, false, "m", java.time.Duration.ofMinutes(15), false, null, 0).question();
        assertEquals(List.of("What could break your app?", "- DevBuddy opens up to 59 of its 121 pages, without a login.", "- Each page: 1 user for 5 s, then 10 users for 5 s.",
                "- It takes up to 15 minutes.", "- Opening a page can write something, for example a visit. 11 pages whose names say so stay closed.",
                "- Google's AI gets page names, function names and numbers (m, at most 10 calls).", "- It never gets your code, SQL, values, cookies or passwords.",
                "Is this a test database, not real customers' data?", "Yes: start. No: stop. [y/n] "), List.of(q.split("\n")));
        assertTrue(new QuestionRun.Proposal(3, 3, 0, true, "m", java.time.Duration.ofSeconds(108), false, null, 0).question().contains("up to 2 minutes."));
    }

    @Test
    void aNoStopsBeforeAnythingIsOpened() throws Exception {
        yes = false;
        try (LoginApp app = new LoginApp()) {
            assertEquals("You said no, so nothing was opened and nothing was sent.", run(app, null, true, false).get("trouble"));
            assertEquals(List.of(), app.seen);
        }
    }

    @Test
    void withoutAKeyThereAreThreeFixedQuestions() throws Exception {
        try (LoginApp app = new LoginApp()) {
            Map<String, Object> done = run(app, null, false, false);
            assertTrue(((String) done.get("trouble")).startsWith("There is no key"));
            assertEquals(3, ((List<?>) done.get("fixed")).size());
            assertEquals(List.of(), app.seen);
            assertEquals(List.of(), asked);
        }
    }

    /** Seen on FlaskBB's login page: 429 for most requests, and still facts and questions. */
    @Test
    void aPageThatMostlyRefusedIsNotReliable() {
        PolyglotRepoService.LevelSummary good = new PolyglotRepoService.LevelSummary(1, 40, 40, 0, 0, 0, 8, 100, 95, 120, 130, 140);
        assertTrue(FactCollector.mostRefused(List.of(good, new PolyglotRepoService.LevelSummary(10, 80, 39, 0, 41, 0, 16, 620, 610, 900, 950, 990))));
        PolyglotRepoService.LevelSummary half = new PolyglotRepoService.LevelSummary(10, 80, 40, 0, 40, 0, 16, 620, 610, 900, 950, 990);
        assertFalse(FactCollector.mostRefused(List.of(good, half)), "half is not most");
        assertTrue(FactCollector.sheet(1, page("GET", "/a"), new PageLook(200, false, false, 1, 1), List.of(good, half), null, null, false).facts().stream().map(Fact::text).toList()
                .contains("time with 10 users: usually 610 ms, the slowest 5% 900 ms (from 40 requests)"), "refused ones have no time");
    }

    /** The clean start is faster than the traced one: taking traced parts from clean times would be wrong, even below 0. */
    @Test
    void cleanTimesAndTracedPartsAreNeverMixed() {
        InsideLook.Inside many = new InsideLook.Inside(80, 52.0, List.of(), 0.0, 100.0, 80, 300.0, 450, 1);
        List<PolyglotRepoService.LevelSummary> clean = List.of(new PolyglotRepoService.LevelSummary(1, 50, 50, 0, 0, 0, 10, 41, 40, 45, 50, 55), new PolyglotRepoService.LevelSummary(10, 200, 200, 0, 0, 0, 40, 250, 240, 300, 320, 330));
        List<PolyglotRepoService.LevelSummary> traced = List.of(new PolyglotRepoService.LevelSummary(1, 30, 30, 0, 0, 0, 6, 61, 60, 65, 70, 75), new PolyglotRepoService.LevelSummary(10, 120, 120, 0, 0, 0, 24, 460, 455, 500, 520, 530));
        FactSheet s = FactCollector.sheet(1, page("GET", "/a"), new PageLook(200, false, false, 1, 1), clean, traced, null, many, false);
        List<String> said = s.facts().stream().map(Fact::text).toList();
        assertTrue(said.contains("time with 10 users: usually 240 ms, the slowest 5% 300 ms (from 200 requests)"), said.toString());
        assertTrue(said.contains("waiting for anything else, such as its turn or another service, per request with 10 users: 60 ms, measured with tracing"), said.toString());
        assertTrue(said.contains("database calls per request: 52, measured with tracing"), said.toString());
        assertTrue(s.json().toString().contains("note=measured with tracing"), "the AI is told too");
        assertEquals(7, s.facts().stream().filter(f -> f.measured() && f.traced()).count(), said.toString());
    }

    @Test
    void theApprovalSaysHowOftenTheAppStartsAndLogsIn() {
        String once = new QuestionRun.Proposal(3, 3, 0, false, "m", java.time.Duration.ofSeconds(108), false, null, 1).question();
        assertTrue(once.contains("- DevBuddy starts your app again once, because its tracing makes pages slower.\n"), once);
        String twice = new QuestionRun.Proposal(3, 3, 0, true, "m", java.time.Duration.ofSeconds(108), false, null, 2).question();
        assertTrue(twice.contains("- DevBuddy starts your app again 2 times, because its tracing makes pages slower and your code has changed since the start. "
                + "It logs in 2 times, once after each start. If a login fails, it stops and never tries again.\n"), twice);
    }

    @Test
    void theFactsOfAPage() {
        InsideLook.Inside one = new InsideLook.Inside(20, 52.0, List.of(new InsideLook.Repeat("cart_lines", "app.py line 37", 50)), 0.0, 12.3, 20, 60.0, 90, 1);
        InsideLook.Inside many = new InsideLook.Inside(8, 52.0, List.of(), 200.0, 15.0, 3, 300.0, 600, 2);
        List<PolyglotRepoService.LevelSummary> levels = List.of(new PolyglotRepoService.LevelSummary(1, 3, 3, 0, 0, 0, 1, 100, 95, 120, 130, 140),
                new PolyglotRepoService.LevelSummary(10, 80, 78, 2, 0, 2.5, 16, 620, 610, 900, 950, 990));
        FactSheet s = FactCollector.sheet(2, page("GET", "/carts/<int:cart_id>/summary"), new PageLook(200, false, false, 4100, 90), levels, one, many, true);
        assertEquals(List.of("time with 1 user: usually 95 ms, the slowest 5% 120 ms (from 3 requests, too few to rely on)",
                "time with 10 users: usually 610 ms, the slowest 5% 900 ms (from 80 requests)", "failed requests with 10 users: 2 of 80 requests",
                "where the time goes with 1 user: calculating 14%, database 67%, waiting for a connection 0%, other 19% (from 20 requests), measured with tracing",
                "database calls per request: 52, measured with tracing", "calls of the same query again and again in one request: 50 in cart_lines (app.py line 37), measured with tracing",
                "waiting for a free database connection, per request with 10 users: 200 ms, measured with tracing", "calculating, per request with 1 user: 12 ms (from 20 requests), measured with tracing",
                "calculating, per request with 10 users: 15 ms (from 3 requests, too few to rely on), measured with tracing", "in the database, with the wait for its turn after each call, per request with 10 users: 300 ms, measured with tracing",
                "waiting for anything else, such as its turn or another service, per request with 10 users: 105 ms, measured with tracing", "processes of the app that answered: 2, measured with tracing", "answer size: 4100 bytes",
                "names of values in the address: cart_id", "opened with a login: yes"), s.facts().stream().map(Fact::text).toList());
        assertEquals(List.of("the page usually takes 95 ms with 1 user, and the slowest 5% take 120 ms or more (from 3 requests, too few to rely on).",
                "the page usually takes 610 ms with 10 users, and the slowest 5% take 900 ms or more (from 80 requests).", "2 of 80 requests failed with 10 users.",
                "where the time of one request goes with 1 user: calculating 14%, database 67%, waiting for a connection 0%, other 19% (from 20 requests), measured with tracing.",
                "one request makes 52 database calls, measured with tracing.", "one request runs the same query 50 times, in cart_lines (app.py line 37), measured with tracing.",
                "one request waits 200 ms for a free database connection with 10 users, measured with tracing.", "one request calculates for 12 ms with 1 user (from 20 requests), measured with tracing.",
                "one request calculates for 15 ms with 10 users (from 3 requests, too few to rely on), measured with tracing.",
                "one request spends 300 ms in the database with 10 users, with the wait for its turn after each call, measured with tracing.",
                "one request waits 105 ms for anything else with 10 users, such as its turn or another service, measured with tracing.", "2 processes of the app answered, measured with tracing.", "the answer has 4100 bytes.",
                "the address takes cart_id.", "the page was opened with a login."), s.facts().stream().map(Fact::said).toList());
        assertFalse(s.json().toString().contains("app.py"), "the place in the code stays here");
        assertFalse(s.json().toString().contains("cause"), "shares, never a cause");
        FactSheet half = FactCollector.sheet(1, page("GET", "/a"), new PageLook(200, false, false, 1, 1), List.of(), new InsideLook.Inside(6, null, null, null, 45.0, 6, null, 50, 0), null, false);
        assertTrue(half.facts().stream().map(Fact::text).toList().contains("where the time goes with 1 user: calculating 90%, database not measured, waiting for a connection not measured, "
                + "other not measured (from 6 requests), measured with tracing"), half.facts().toString());
        // seen on FlaskBB: SQLite's time was also in the calculating, and the shares were more than 100%
        FactSheet full = FactCollector.sheet(1, page("GET", "/a"), new PageLook(200, false, false, 1, 1), List.of(), new InsideLook.Inside(6, 1.0, List.of(), 0.0, 97.0, 6, 5.0, 100, 1), null, false);
        assertTrue(full.facts().stream().map(Fact::text).toList().contains("where the time goes with 1 user: calculating 95%, database 5%, waiting for a connection 0%, other 0% (from 6 requests), measured with tracing"), full.facts().toString());
        FactSheet none = FactCollector.sheet(1, page("GET", "/a"), new PageLook(200, false, false, 1, 1), List.of(), null, null, false);
        assertTrue(none.facts().stream().map(Fact::text).toList().contains("where the time goes with 1 user: not measured"));
        assertTrue(none.facts().stream().filter(f -> f.kind() == Fact.Kind.CALCULATING).noneMatch(Fact::measured), "not measured is not 0");
    }
}
