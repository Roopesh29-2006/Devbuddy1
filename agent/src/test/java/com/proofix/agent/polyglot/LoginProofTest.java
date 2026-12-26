package com.proofix.agent.polyglot;

import com.proofix.agent.approval.Approver;
import com.proofix.agent.proof.TempRepo;
import com.proofix.runner.polyglot.PolyglotAnalyzer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** "Test a fix" on a page behind a login. As in {@link RepoProofTest}, the app is a one-file Java server. */
public class LoginProofTest {

    public static final String USER = "ann";
    public static final String PASSWORD = "Zq7&k%4\"+ v'<9";
    /** Arguments: the port, a file that gets a line for every login. The login page and /health are for everybody. */
    private static final String SERVER = """
            import com.sun.net.httpserver.*;
            import java.net.*;
            import java.nio.charset.StandardCharsets;
            import java.nio.file.*;
            import java.util.*;
            public class Server {
                static final Set<String> in = java.util.concurrent.ConcurrentHashMap.newKeySet();
                static final java.util.concurrent.atomic.AtomicInteger opened = new java.util.concurrent.atomic.AtomicInteger();
                static void send(HttpExchange x, int status, String text) throws java.io.IOException {
                    byte[] b = text.getBytes();
                    x.sendResponseHeaders(status, b.length == 0 ? -1 : b.length);
                    if (b.length > 0) x.getResponseBody().write(b);
                    x.close();
                }
                public static void main(String[] a) throws Exception {
                    HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", Integer.parseInt(a[0])), 0);
                    s.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
                    s.createContext("/", x -> {
                        String path = x.getRequestURI().getPath();
                        String cookie = String.valueOf(x.getRequestHeaders().getFirst("Cookie"));
                        if (path.equals("/health")) { send(x, 200, "ok"); return; }
                        if (path.equals("/login") && x.getRequestMethod().equals("GET")) {
                            send(x, 200, "<title>Log in</title><form method=post><input name=user><input type=password name=word><button>Log in</button></form>");
                            return;
                        }
                        if (path.equals("/login")) {
                            String form = new String(x.getRequestBody().readAllBytes());
                            System.out.println("form " + URLDecoder.decode(form, StandardCharsets.UTF_8));
                            Files.writeString(Path.of(a[1]), "login\\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                            if (LOGIN_OK) {
                                String sid = "sid-" + UUID.randomUUID();
                                in.add(sid);
                                System.out.println("session " + sid);
                                x.getResponseHeaders().add("Set-Cookie", "sid=" + sid + "; Path=/");
                                x.getResponseHeaders().add("Location", "/health");
                                send(x, 302, "");
                            } else send(x, 200, "wrong");
                            return;
                        }
                        boolean known = in.stream().anyMatch(cookie::contains);
                        if (!known || CLOSED && path.startsWith("/items")) {
                            x.getResponseHeaders().add("Location", "/login");
                            send(x, 302, "");
                            return;
                        }
                        if (opened.incrementAndGet() == LOSES) in.clear();
                        int id = path.endsWith("/2") ? 2 : 1;
                        try { Thread.sleep(path.startsWith("/items") ? WAIT : 0); } catch (InterruptedException e) { }
                        send(x, 200, "{\\"total\\":" + (TOTAL) + "}");
                    });
                    s.start();
                }
            }
            """;

    @TempDir
    Path dir;

    public static String server(int wait, String total, boolean loginOk, boolean closed, int loses) {
        return SERVER.replace("WAIT", String.valueOf(wait)).replace("TOTAL", total).replace("LOGIN_OK", String.valueOf(loginOk))
                .replace("CLOSED", String.valueOf(closed)).replace("LOSES", String.valueOf(loses));
    }

    public static TempRepo repo(Path at) throws Exception {
        TempRepo r = new TempRepo(at);
        r.write("go.mod", "module shop\n\ngo 1.25\n")
                .write("main.go", "package main\n\nimport \"net/http\"\n\nfunc main() {\n\thttp.HandleFunc(\"GET /items/{id}\", nil)\n\thttp.HandleFunc(\"GET /orders\", nil)\n\thttp.HandleFunc(\"GET /health\", nil)\n}\n")
                .write("Server.java", server(60, "id * 10", true, false, -1))
                .write("Check.java", "public class Check { public static void main(String[] a) { } }\n");
        r.commit("first");
        r.branch("fix/good", c -> c.write("Server.java", server(5, "id * 10", true, false, -1)));
        r.branch("fix/wrong", c -> c.write("Server.java", server(5, "10", true, false, -1)));
        r.branch("fix/loses", c -> c.write("Server.java", server(5, "id * 10", true, false, 60)));
        r.branch("fix/closed", c -> c.write("Server.java", server(5, "id * 10", true, true, -1)));
        r.branch("fix/no-login", c -> c.write("Server.java", server(5, "id * 10", false, false, -1)));
        return r;
    }

    public static int freePort() throws Exception {
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return s.getLocalPort();
        }
    }

    private final List<String> asked = new ArrayList<>();
    private final List<String> said = new ArrayList<>();

    private long logins() throws Exception {
        Path f = dir.resolve("logins.txt");
        return Files.exists(f) ? Files.readAllLines(f).size() : 0;
    }

    private Map<String, Object> prove(String ref, boolean login) throws Exception {
        TempRepo r = repo(dir.resolve("shop"));
        int port = freePort();
        String base = "http://127.0.0.1:" + port;
        Approver yes = ask -> asked.add(ask.question());
        TestLogin account = login ? new TestLogin(base, USER, PASSWORD).knows(List.of(base + "/login?next=/orders"), List.of("/items/1", "/orders")) : null;
        try (PolyglotRepoService service = new PolyglotRepoService(dir.resolve("data"))) {
            String start = "java Server.java " + port + " " + dir.resolve("logins.txt").toString().replace('\\', '/');
            RepoProof.Request q = new RepoProof.Request(ref, "GET", "/items/{id}", List.of("/items/1", "/items/2"), List.of(2), 2, 1000,
                    start, base, "/health", "java Check.java", account, false);
            Map<String, Object> out = new RepoProof(service, yes, said::add, System.getenv(), Clock.systemUTC()).run(PolyglotAnalyzer.analyze(r.dir), q, () -> { });
            nothingLeaks(out);
            return out;
        }
    }

    /** The server prints the login form and the session, as a careless app does. */
    private void nothingLeaks(Map<String, Object> out) throws Exception {
        String told = out + "\n" + said + asked;
        assertFalse(told.contains(PASSWORD) || told.contains("sid-"), told);
        try (Stream<Path> files = Files.walk(dir.resolve("data"))) {
            for (Path f : files.filter(Files::isRegularFile).toList()) {
                String text = Files.readString(f, java.nio.charset.StandardCharsets.ISO_8859_1);
                assertFalse(text.contains(PASSWORD) || text.contains("Zq7&") || text.matches("(?s).*sid-[0-9a-f]{8}.*"), f.toString());
            }
        }
    }

    @Test
    void aGoodFixIsProvenWithOneLoginAfterEveryStart() throws Exception {
        Map<String, Object> good = prove("fix/good", true);
        assertEquals("PROVEN", good.get("result"), good + "\n" + said);
        assertTrue(asked.get(0).contains("logs in with your test account once after every start of a copy: at most 4 times, or 6 when the first runs leave a doubt. "), asked.get(0));
        assertTrue(logins() == 4 || logins() == 6, "logins: " + logins());
        assertEquals((int) logins(), good.get("logins"));
        assertTrue(good.get("lines").toString().contains("All users shared one test account. DevBuddy logged in " + logins() + " times"), good.toString());
    }

    @Test
    void aWrongFixIsNot() throws Exception {
        Map<String, Object> wrong = prove("fix/wrong", true);
        assertEquals("BROKE SOMETHING", wrong.get("result"), wrong.toString());
        assertTrue(wrong.get("lines").toString().contains("values changed: total (at /items/2"), wrong.toString());
    }

    @Test
    void aLoginLostInOneCopyGivesNoVerdict() throws Exception {
        Map<String, Object> lost = prove("fix/loses", true);
        assertEquals("NOT RUN", lost.get("result"), lost.toString());
        assertTrue(lost.get("why").toString().matches("The login was lost on .*fix/loses.*\\. The app asked for it again, so there is no verdict"), lost.toString());
        assertNull(lost.get("afterP95Ms"));
        assertNull(lost.get("lines"));
        assertEquals(2, logins(), "one for each start, never a second try");
    }

    /** The login works on the fixed app, but the page is closed to this account now: the fix did that. */
    @Test
    void aFixThatClosesThePageBreaksIt() throws Exception {
        Map<String, Object> closed = prove("fix/closed", true);
        assertEquals("BROKE SOMETHING", closed.get("result"), closed + "\n" + said);
        assertTrue(closed.get("lines").toString().contains("asks for a login"), closed.toString());
    }

    @Test
    void aFixOnWhichTheLoginFailsGivesNoVerdict() throws Exception {
        Map<String, Object> no = prove("fix/no-login", true);
        assertEquals("NOT RUN", no.get("result"), no.toString());
        assertTrue(no.get("why").toString().startsWith("DevBuddy couldn't log in on "), no.toString());
        assertEquals(2, logins());
    }

    @Test
    void withoutALoginTwoLoginRedirectsAreNeverCompared() throws Exception {
        Map<String, Object> none = prove("fix/good", false);
        assertEquals("NOT RUN", none.get("result"), none.toString());
        assertEquals(LoginGate.ONE, none.get("why"));
        assertEquals(0, logins());
        assertFalse(asked.get(0).contains("log in") || asked.get(0).contains("logs in"));
    }
}
