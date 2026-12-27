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

/** "Test a fix" on a page behind a login. As in {@link RepoProofTest}, the app is a small Go server. */
public class LoginProofTest {

    public static final String USER = "ann";
    public static final String PASSWORD = "Zq7&k%4\"+ v'<9";
    /** Arguments: the port, a file that gets a line for every login. The login page and /health are for everybody. */
    private static final String SERVER = """
            package main

            import (
            	"crypto/rand"
            	"fmt"
            	"io"
            	"net/http"
            	"net/url"
            	"os"
            	"strings"
            	"sync"
            	"time"
            )

            var mu sync.Mutex
            var in = map[string]bool{}
            var opened = 0

            func toLogin(w http.ResponseWriter) {
            	w.Header().Set("Location", "/login")
            	w.WriteHeader(302)
            }

            func page(w http.ResponseWriter, r *http.Request) {
            	sid, closed := "", CLOSED
            	if c, err := r.Cookie("sid"); err == nil {
            		sid = c.Value
            	}
            	mu.Lock()
            	known := in[sid] && !(closed && strings.HasPrefix(r.URL.Path, "/items"))
            	if known {
            		opened++
            		if opened == LOSES {
            			in = map[string]bool{}
            		}
            	}
            	mu.Unlock()
            	if !known {
            		toLogin(w)
            		return
            	}
            	id := 1
            	if strings.HasSuffix(r.URL.Path, "/2") {
            		id = 2
            	}
            	_ = id
            	if strings.HasPrefix(r.URL.Path, "/items") {
            		time.Sleep(WAIT * time.Millisecond)
            	}
            	fmt.Fprintf(w, "{\\"total\\":%d}", TOTAL)
            }

            func login(w http.ResponseWriter, r *http.Request) {
            	body, _ := io.ReadAll(r.Body)
            	form, _ := url.QueryUnescape(string(body))
            	fmt.Println("form " + form)
            	f, _ := os.OpenFile(os.Args[2], os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0o600)
            	f.WriteString("login\\n")
            	f.Close()
            	if ok := LOGIN_OK; !ok {
            		fmt.Fprint(w, "wrong")
            		return
            	}
            	b := make([]byte, 16)
            	rand.Read(b)
            	sid := fmt.Sprintf("sid-%x", b)
            	mu.Lock()
            	in[sid] = true
            	mu.Unlock()
            	fmt.Println("session " + sid)
            	w.Header().Set("Set-Cookie", "sid="+sid+"; Path=/")
            	w.Header().Set("Location", "/health")
            	w.WriteHeader(302)
            }

            func main() {
            	http.HandleFunc("GET /items/{id}", page)
            	http.HandleFunc("GET /orders", page)
            	http.HandleFunc("/", page)
            	http.HandleFunc("GET /health", func(w http.ResponseWriter, r *http.Request) { fmt.Fprint(w, "ok") })
            	http.HandleFunc("GET /login", func(w http.ResponseWriter, r *http.Request) {
            		w.Header().Set("Content-Type", "text/html")
            		fmt.Fprint(w, "<title>Log in</title><form method=post><input name=user><input type=password name=word><button>Log in</button></form>")
            	})
            	http.HandleFunc("POST /login", login)
            	fmt.Println(http.ListenAndServe("127.0.0.1:"+os.Args[1], nil))
            }
            """;

    @TempDir
    Path dir;

    public static String server(int wait, String total, boolean loginOk, boolean closed, int loses) {
        return SERVER.replace("WAIT", String.valueOf(wait)).replace("TOTAL", total).replace("LOGIN_OK", String.valueOf(loginOk))
                .replace("CLOSED", String.valueOf(closed)).replace("LOSES", String.valueOf(loses));
    }

    public static TempRepo repo(Path at) throws Exception {
        RepoProofTest.needGo();
        TempRepo r = new TempRepo(at);
        r.write("go.mod", "module shop\n\ngo 1.22\n").write("main.go", server(60, "id * 10", true, false, -1));
        r.commit("first");
        r.branch("fix/good", c -> c.write("main.go", server(5, "id * 10", true, false, -1)));
        r.branch("fix/wrong", c -> c.write("main.go", server(5, "10", true, false, -1)));
        r.branch("fix/loses", c -> c.write("main.go", server(5, "id * 10", true, false, 60)));
        r.branch("fix/closed", c -> c.write("main.go", server(5, "id * 10", true, true, -1)));
        r.branch("fix/no-login", c -> c.write("main.go", server(5, "id * 10", false, false, -1)));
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
            String start = "go run . " + port + " " + dir.resolve("logins.txt").toString().replace('\\', '/');
            RepoProof.Request q = new RepoProof.Request(ref, "GET", "/items/{id}", List.of("/items/1", "/items/2"), List.of(2), 2, 1000,
                    start, base, "/health", "go vet .", account, false);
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
