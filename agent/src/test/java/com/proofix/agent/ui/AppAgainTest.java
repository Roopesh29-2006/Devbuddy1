package com.proofix.agent.ui;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.proofix.agent.ScriptedLlm;
import com.proofix.agent.chats.Redact;
import com.proofix.agent.polyglot.LoginProofTest;
import com.proofix.agent.polyglot.PolyglotRepoService;
import com.proofix.agent.questions.QuestionRun;
import io.reactivex.rxjava3.schedulers.Schedulers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A page's times come from a start without tracing, and what is inside its requests from one with it: how often the app is
 * started and logged in to. The app writes that down itself. It has no real tracing packages, it only says it has.
 */
class AppAgainTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    /** Arguments: the port, a folder. Every start and every login is a line of log.txt; "refuse" in the folder: no login works. */
    private static final String SERVER = """
            import glob, os, sys, threading, time, uuid
            from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

            port, folder = int(sys.argv[1]), sys.argv[2]
            traced = "tracers" in getattr(sys.modules.get("sitecustomize"), "HERE", "")
            mode = "traced" if traced else "clean"
            if traced:
                with open(max(glob.glob(folder + "/data/tracers/status/*.txt"), key=os.path.getmtime), "w") as f:
                    f.write("ready\\n")
            sessions = set()
            one = threading.Lock()  # two requests writing at once lose a line

            def note(text):
                with one, open(folder + "/log.txt", "a") as f:
                    f.write(text + " " + mode + "\\n")

            class App(BaseHTTPRequestHandler):
                protocol_version = "HTTP/1.1"

                def log_message(self, *a):
                    pass

                def say(self, status, text, **headers):
                    body = text.encode()
                    self.send_response(status)
                    self.send_header("Content-Type", "text/html")
                    self.send_header("Content-Length", str(len(body)))
                    for k, v in headers.items():
                        self.send_header(k.replace("_", "-"), v)
                    self.end_headers()
                    self.wfile.write(body)

                def do_GET(self):
                    known = any("sid=" + s in (self.headers.get("Cookie") or "") for s in sessions)
                    if self.path == "/login":
                        return self.say(200, "<title>Log in</title><form method=post><input name=user><input type=password name=word><button>Log in</button></form>")
                    if self.path == "/orders" and not known:
                        return self.say(302, "", Location="/login")
                    if self.path in ("/orders", "/about"):
                        note("GET " + self.path)
                        time.sleep(0.02)
                    self.say(200, "ok")

                def do_POST(self):
                    self.rfile.read(int(self.headers.get("Content-Length") or 0))
                    if self.path != "/login":
                        note("POST " + self.path)
                        return self.say(200, "ok")
                    note("login")
                    if os.path.exists(folder + "/refuse"):
                        return self.say(200, "wrong")
                    sid = uuid.uuid4().hex
                    sessions.add(sid)
                    self.say(302, "", Location="/about", Set_Cookie="sid=" + sid + "; Path=/")

            note("start")
            ThreadingHTTPServer(("127.0.0.1", port), App).serve_forever()
            """;

    @TempDir
    Path dir;
    private final Events events = new Events();
    private final TelemetryCollector telemetry = new TelemetryCollector(0);
    private final List<String> asked = new ArrayList<>();
    private boolean yes = true;
    private UiWorkbench wb;
    private String base;
    private Path code;

    @BeforeEach
    void start() throws Exception {
        Path repo = Files.createDirectories(dir.resolve("repo"));
        Files.writeString(repo.resolve("requirements.txt"), "flask\n");
        code = repo.resolve("app.py");
        Files.writeString(code, "from flask import Flask\napp = Flask(__name__)\n@app.get('/about')\ndef about(): pass\n@app.get('/orders')\ndef orders(): pass\n@app.post('/things')\ndef things(): pass\n");
        Files.writeString(repo.resolve("serve.py"), SERVER);
        installed();
        int port = LoginProofTest.freePort();
        base = "http://127.0.0.1:" + port;
        wb = new UiWorkbench(events, telemetry, new PolyglotRepoService(dir.resolve("data")));
        wb.approver(ask -> {
            asked.add(ask.question());
            return yes;
        });
        wb.cloneAndAnalyze(repo.toString());
        Map<String, Object> up = wb.startOrAttach(false, "python serve.py " + port + " \"" + dir.toString().replace('\\', '/') + "\"", base, "/about", "", false);
        assertEquals(true, up.get("ok"), up.toString());
        assertEquals(List.of("traced"), starts());
    }

    /** The folder of DevBuddy's tracing packages exists, so none are installed. */
    private void installed() throws Exception {
        Process p = new ProcessBuilder("python", "-I", "-c", "import sys; print('%d.%d' % sys.version_info[:2])").start();
        String version = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        byte[] pins;
        try (var in = getClass().getResourceAsStream("/tracing/python/requirements.txt")) {
            pins = new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n").getBytes(StandardCharsets.UTF_8);
        }
        String id = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(pins), 0, 4);
        Files.createDirectories(dir.resolve("data/tracers/python").resolve(version + "-" + id).resolve("lib"));
    }

    @AfterEach
    void stop() {
        wb.close();
        telemetry.close();
    }

    private List<String> log() throws Exception {
        return Files.readAllLines(dir.resolve("log.txt"));
    }

    private List<String> of(String what) throws Exception {
        return log().stream().filter(l -> l.startsWith(what + " ")).map(l -> l.substring(l.lastIndexOf(' ') + 1)).toList();
    }

    private List<String> starts() throws Exception {
        return of("start");
    }

    private Map<String, Object> last(String type, int count) throws Exception {
        long until = System.currentTimeMillis() + 90_000;
        while ((events.of(type).size() < count || Boolean.TRUE.equals(wb.state().get("checkRunning"))) && System.currentTimeMillis() < until) Thread.sleep(20);
        assertEquals(count, events.of(type).size(), type);
        return events.of(type).get(count - 1);
    }

    private void begin(String method, String path) {
        assertEquals(true, wb.startQuickCheck(JSON.valueToTree(Map.of("baseUrl", base, "method", method, "path", path, "levels", List.of(1, 2), "secondsPerLevel", 2, "allowWrites", true))).get("accepted"));
    }

    private Map<String, Object> check(String path) throws Exception {
        int n = events.of("quick_check_done").size();
        begin("GET", path);
        return last("quick_check_done", n + 1);
    }

    private void logIn() throws Exception {
        wb.startCheckAll(JSON.valueToTree(Map.of("baseUrl", base, "levels", List.of(1))), null);
        assertEquals(true, last("sweep_done", 1).get("canLogIn"));
        wb.startLogin(JSON.valueToTree(Map.of("user", LoginProofTest.USER, "password", LoginProofTest.PASSWORD, "testAccount", true)));
        assertEquals(true, last("login_done", 1).get("ok"));
        assertEquals(List.of("traced"), of("login"));
    }

    private boolean running() {
        return wb.state().get("runningApp") != null;
    }

    @Test
    void everyCheckStartsTheAppOnceMoreAndTheTimesComeFromTheCleanStart() throws Exception {
        Map<String, Object> done = check("/about");
        assertNull(done.get("error"), done.toString());
        assertEquals(List.of("traced", "clean"), starts());
        long clean = of("GET /about").stream().filter("clean"::equals).count();
        long shown = events.of("level").stream().mapToLong(l -> ((Number) l.get("requests")).longValue()).sum();
        assertTrue(shown > 20 && shown <= clean, shown + " requests shown, " + clean + " without tracing");
        assertTrue(shown > clean - 10, "all of them");
        assertTrue(of("GET /about").stream().filter("traced"::equals).count() > 20, "the look inside had its own load");
        check("/about");
        assertEquals(List.of("traced", "clean", "traced"), starts(), "the running clean app gives the times first");
        assertEquals(List.of(), of("login"));
        assertEquals(List.of(), asked, "no login, no question");
        assertTrue(running());
    }

    @Test
    void oneLoginPerStartAndTheQuestionSaysHowMany() throws Exception {
        logIn();
        yes = false;
        assertEquals("You said no, so nothing was measured.", check("/orders").get("error"));
        assertEquals(List.of("traced"), starts());
        assertEquals(true, wb.state().get("loggedIn"), "a no changes nothing");
        yes = true;
        Map<String, Object> done = check("/orders");
        assertNull(done.get("error"), done.toString());
        assertTrue(asked.get(1).contains("starts your app again once and logs in with the test account once. If a login fails, it stops and never tries again."), asked.toString());
        assertEquals(List.of("traced", "clean"), of("login"));
        assertEquals(true, wb.state().get("loggedIn"), "in the app that runs now");
        // newer code than the running app: both halves must come from it
        Files.setLastModifiedTime(code, FileTime.fromMillis(System.currentTimeMillis() + 60_000));
        assertNull(check("/orders").get("error"));
        assertTrue(asked.get(2).contains("starts your app again 2 times, because your code has changed since the start, and logs in with the test account 2 times, once after each start."), asked.toString());
        assertEquals(List.of("traced", "clean", "traced", "clean"), starts());
        assertEquals(starts(), of("login"));
    }

    @Test
    void aFailedLoginEndsTheCheckAndIsNeverTriedAgain() throws Exception {
        logIn();
        Files.createFile(dir.resolve("refuse"));
        Map<String, Object> done = check("/orders");
        assertTrue(String.valueOf(done.get("error")).startsWith("The login after the new start failed, so there is no result. DevBuddy doesn't try it again."), done.toString());
        assertEquals(List.of("traced", "clean"), of("login"), "tried once");
        assertEquals(List.of("traced", "clean"), starts());
        assertEquals(false, wb.state().get("loggedIn"));
        assertEquals(List.of(), events.of("verdict").stream().filter(v -> "GET /orders".equals(v.get("page"))).toList());
        for (String type : List.of("notice", "repo_progress", "quick_check_done", "error")) assertFalse(events.of(type).toString().contains(LoginProofTest.PASSWORD), type);
    }

    /** A Stop between the two starts is a stop: the app must not come back. */
    @Test
    void afterAStopTheAppIsNotStartedAgain() throws Exception {
        int n = events.of("quick_check_done").size();
        begin("GET", "/about");
        long until = System.currentTimeMillis() + 30_000;
        while (events.of("notice").stream().noneMatch(x -> String.valueOf(x.get("text")).startsWith("Starting your app again")) && System.currentTimeMillis() < until) Thread.sleep(5);
        wb.stopApp();
        assertEquals("You pressed Stop, so the test ended. There is no verdict.", last("quick_check_done", n + 1).get("error"));
        assertFalse(running());
    }

    @Test
    void aStopDuringTheFirstHalfEndsIt() throws Exception {
        begin("GET", "/about");
        while (of("GET /about").size() < 30) Thread.sleep(10);
        wb.stopApp();
        assertEquals("You pressed Stop, so the test ended. There is no verdict.", last("quick_check_done", 1).get("error"));
        assertEquals(List.of("traced"), starts());
    }

    @Test
    void sustainMeasuresWithoutTracingToo() throws Exception {
        assertEquals(true, wb.handleChatQuestion("can it handle 100 users?", JSON.valueToTree(Map.of("baseUrl", base, "method", "GET", "path", "/about"))).get("accepted"));
        Map<String, Object> done = last("quick_check_done", 1);
        assertTrue(String.valueOf(done.get("verdict")).startsWith("CAN SUSTAIN 100 users"), done.toString());
        assertEquals(List.of("traced", "clean"), starts());
        assertTrue(of("GET /about").stream().filter("clean"::equals).count() > 100);
    }

    @Test
    void theQuestionsTimeThePagesInACleanStartWithOneLogin() throws Exception {
        logIn();
        ScriptedLlm ai = new ScriptedLlm();
        ai.reply("{\"suspicious\":[],\"healthy\":[]}");
        wb.questionAi(() -> new QuestionRun.Ai(ai, "some-model", d -> { }, Schedulers.computation(), new Redact("canary-key")));
        assertEquals(true, wb.startQuestions(JSON.createObjectNode()).get("accepted"));
        Map<String, Object> done = last("questions_done", 1);
        assertTrue(asked.get(0).contains("- DevBuddy starts your app again once, because its tracing makes pages slower. It logs in once. If a login fails, it stops and never tries again."), asked.toString());
        assertTrue(asked.get(0).contains("- Each page, once with DevBuddy's tracing and once without: 1 user for 5 s, then 10 users for 5 s."), asked.toString());
        assertEquals(List.of("traced", "clean"), starts());
        assertEquals(List.of("traced", "clean"), of("login"));
        assertEquals(2, ((List<?>) done.get("pages")).size(), done.toString());
        assertTrue(ScriptedLlm.contentsText(ai.requests.get(0)).contains("time with 10 users"));
        assertTrue(running());
    }

    @Test
    void theQuestionsStopWhenTheLoginFails() throws Exception {
        logIn();
        Files.createFile(dir.resolve("refuse"));
        ScriptedLlm ai = new ScriptedLlm();
        wb.questionAi(() -> new QuestionRun.Ai(ai, "some-model", d -> { }, Schedulers.computation(), new Redact("canary-key")));
        wb.startQuestions(JSON.createObjectNode());
        Map<String, Object> done = last("questions_done", 1);
        assertTrue(String.valueOf(done.get("trouble")).startsWith("The login after the new start failed, so there is no result."), done.toString());
        assertEquals(List.of("traced", "clean"), of("login"));
        assertEquals(0, ai.requests.size());
    }
}
