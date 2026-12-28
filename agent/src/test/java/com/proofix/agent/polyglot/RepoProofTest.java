package com.proofix.agent.polyglot;

import com.proofix.agent.approval.Approver;
import com.proofix.agent.proof.AnswerCheck;
import com.proofix.agent.proof.ProofVerdict;
import com.proofix.agent.proof.TempRepo;
import com.proofix.runner.polyglot.PolyglotAnalyzer;
import com.proofix.runner.polyglot.PolyglotEndpoint;
import com.proofix.runner.polyglot.RepoAnalysis;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Proofs of an opened repo. The end-to-end cases start a small Go app and are skipped
 * where Go is not installed; the real shops are checked by hand (demo/SHOPS.md).
 */
class RepoProofTest {

    @TempDir
    Path dir;

    private static final String CANARY = "canary-value-from-dot-env";
    private static final String SERVER = """
            package main

            import (
            	"fmt"
            	"net/http"
            	"os"
            	"strings"
            	"time"
            )

            func main() {
            	_, missing := os.Stat(".env")
            	http.HandleFunc("GET /items/{id}", func(w http.ResponseWriter, r *http.Request) {
            		id := 1
            		if strings.HasSuffix(r.URL.Path, "/2") {
            			id = 2
            		}
            		_ = id
            		time.Sleep(WAIT * time.Millisecond)
            		fmt.Fprintf(w, "{\\"total\\":%d,\\"env\\":%t}", TOTAL, missing == nil)
            	})
            	http.HandleFunc("GET /health", func(w http.ResponseWriter, r *http.Request) { fmt.Fprint(w, "ok") })
            	fmt.Println(http.ListenAndServe("127.0.0.1:"+os.Args[1], nil))
            }
            """;

    /** The end-to-end proofs start a real Go app; nothing is downloaded. */
    static void needGo() {
        boolean there = false;
        try {
            Process p = new ProcessBuilder("go", "version").redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            there = p.waitFor(20, java.util.concurrent.TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            // no Go here
        }
        assumeTrue(there, "Go is not installed");
    }

    private static String server(int wait, String total) {
        return SERVER.replace("WAIT", String.valueOf(wait)).replace("TOTAL", total);
    }

    private TempRepo repo() throws Exception {
        TempRepo r = new TempRepo(dir.resolve("shop"));
        r.write("go.mod", "module shop\n\ngo 1.22\n").write("main.go", server(60, "id * 10"))
                .write("check_test.go", "package main\n\nimport \"testing\"\n\nfunc TestNothing(t *testing.T) {}\n")
                .write(".gitignore", ".env\n");
        r.commit("first");
        r.write(".env", "PASSWORD=" + CANARY + "\n");
        return r;
    }

    private Map<String, Object> prove(TempRepo r, String ref, String tests, List<String> said, List<String> asked, boolean yes) throws Exception {
        int port;
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            port = s.getLocalPort();
        }
        RepoAnalysis a = PolyglotAnalyzer.analyze(r.dir);
        Approver approver = ask -> {
            asked.add(ask.question());
            return yes;
        };
        try (PolyglotRepoService service = new PolyglotRepoService(dir.resolve("data"))) {
            RepoProof.Request q = new RepoProof.Request(ref, "GET", "/items/{id}", List.of("/items/1", "/items/2"), List.of(2), 2, 1000,
                    "go run . " + port, "http://127.0.0.1:" + port, "/health", tests);
            Map<String, Object> out = new RepoProof(service, approver, said::add, System.getenv(), Clock.systemUTC()).run(a, q, () -> { });
            Path trees = service.paths().root().resolve("worktrees");
            if (Files.isDirectory(trees)) {
                try (Stream<Path> left = Files.list(trees)) {
                    assertEquals(List.of(), left.filter(p -> p.getFileName().toString().startsWith("repo-") && p.toString().contains("shop")).toList());
                }
            }
            return out;
        }
    }

    @Test
    void aGoodFixIsProvenAndAWrongOneIsNot() throws Exception {
        needGo();
        TempRepo r = repo();
        r.branch("fix/good", c -> c.write("main.go", server(5, "id * 10")));
        r.branch("fix/wrong", c -> c.write("main.go", server(5, "10"))); // right for /items/1, wrong for /items/2
        Map<String, String> files = r.files();
        String head = r.head();

        List<String> said = new ArrayList<>();
        List<String> asked = new ArrayList<>();
        Map<String, Object> good = prove(r, "fix/good", "go vet .", said, asked, true);
        assertEquals("PROVEN", good.get("result"), good + "\n" + said);
        assertEquals(1, asked.size());
        assertTrue(asked.get(0).contains("deletes those copies afterwards: .env."), asked.get(0));
        assertFalse((good + "" + said + asked).contains(CANARY), "only the file's name is ever shown");
        assertTrue(good.get("lines").toString().contains("no tracing for Go yet"), good.toString());

        Map<String, Object> wrong = prove(r, "fix/wrong", "go vet .", said, asked, true);
        assertEquals("BROKE SOMETHING", wrong.get("result"), wrong.toString());
        assertTrue(wrong.get("lines").toString().contains("values changed: total (at /items/2; 1 of 2 addresses changed)"), wrong.toString());

        assertEquals(files, r.files(), "the person's folder is untouched");
        assertEquals(head, r.head());
        assertFalse(r.git("worktree", "list").contains("-before"));
    }

    @Test
    void withoutTestsItIsNeverProven_andAFixThatDoesNotStartBreaks() throws Exception {
        needGo();
        TempRepo r = repo();
        r.branch("fix/good", c -> c.write("main.go", server(5, "id * 10")));
        r.branch("fix/dead", c -> c.write("main.go", "this is not Go"));
        Map<String, Object> noTests = prove(r, "fix/good", "", new ArrayList<>(), new ArrayList<>(), true);
        assertEquals("IMPROVED", noTests.get("result"), noTests.toString());
        assertTrue(noTests.get("lines").toString().contains("Tests not run"), noTests.toString());

        Map<String, Object> dead = prove(r, "fix/dead", "go vet .", new ArrayList<>(), new ArrayList<>(), true);
        assertEquals("BROKE SOMETHING", dead.get("result"), dead.toString());
        com.proofix.agent.proof.PrProofCard.Card card = com.proofix.agent.proof.PrProofCard.generate(com.proofix.agent.proof.PrProofCard.fromProofMap(dead, 1000));
        assertFalse((card.markdown() + card.svg() + dead.get("lines")).contains(dir.toString()), "no local path on a card for a pull request");
    }

    @Test
    void nothingRunsWithoutAYesOrOnAFolderWithChanges() throws Exception {
        TempRepo r = repo();
        r.branch("fix/good", c -> c.write("main.go", server(5, "id * 10")));
        List<String> said = new ArrayList<>();
        Map<String, Object> no = prove(r, "fix/good", "", said, new ArrayList<>(), false);
        assertEquals("NOT RUN", no.get("result"));
        assertEquals("you said no to the proof", no.get("why"));
        assertEquals(List.of(), said);
        r.write("check_test.go", "changed\n");
        List<String> asked = new ArrayList<>();
        Map<String, Object> dirty = prove(r, "fix/good", "", said, asked, true);
        assertEquals("NOT RUN", dirty.get("result"));
        assertTrue(dirty.get("why").toString().toLowerCase().contains("commit"), dirty.toString());
        assertEquals(List.of(), asked);
    }

    @Test
    void changesACopyCantShowAreRefused() {
        for (String f : List.of("shop/migrations/0002_x.py", "migrations/versions/a.py", "alembic/versions/b.py", "db/migrations/1.sql")) {
            assertTrue(assertThrows(RepoProof.Refused.class, () -> RepoProof.refuseChange("M\ta.py\nA\t" + f, false)).getMessage().contains(f));
        }
        for (String f : List.of("requirements.txt", "requirements-dev.txt", "requirements/base.txt", "pyproject.toml", "api/poetry.lock")) {
            assertThrows(RepoProof.Refused.class, () -> RepoProof.refuseChange("M\t" + f, true), f);
        }
        assertDoesNotThrow(() -> RepoProof.refuseChange("M\tshop/views.py\nA\tshop/migrations/__init__.py\nM\tdocs/migration.md\nM\tnotes.txt", true));
        assertDoesNotThrow(() -> RepoProof.refuseChange("M\tgo.mod\nM\tgo.sum", false));
    }

    @Test
    void addressesMustBelongToTheChosenPage() throws Exception {
        RepoAnalysis a = PolyglotAnalyzer.analyze(repo().dir).withPages(List.of(new PolyglotEndpoint("GET", "/carts/<int:id>", "", 0, "flask", ""),
                new PolyglotEndpoint("GET", "/products", "", 0, "flask", ""), new PolyglotEndpoint("POST", "/orders", "", 0, "flask", "")), "x");
        assertEquals(List.of("/carts/1"), RepoProof.addresses(a, ask("/carts/<int:id>")));
        assertEquals(List.of("/carts/1", "/carts/7?full=1"), RepoProof.addresses(a, ask("/x", "/carts/1", "/carts/7?full=1", "/carts/1", " ")));
        for (String bad : List.of("http://example.com/", "//example.com/a", "/orders", "/nothing", "/carts/<int:id>", "/carts/1 2", "/carts/%zz")) {
            assertThrows(RepoProof.Refused.class, () -> RepoProof.addresses(a, ask("/x", bad)), bad);
        }
        assertThrows(RepoProof.Refused.class, () -> RepoProof.addresses(a, ask("/x", "/carts/1", "/products")));
        assertThrows(RepoProof.Refused.class, () -> RepoProof.addresses(a, ask("/x", "/carts/1", "/carts/2", "/carts/3", "/carts/4", "/carts/5", "/carts/6")));
    }

    private static RepoProof.Request ask(String page, String... addresses) {
        return new RepoProof.Request("x", "GET", page, List.of(addresses), List.of(1), 2, 1000, "", "http://127.0.0.1:1", "/", "");
    }

    /** The same code measured 478 ms and then 341 ms on a real laptop: such a spread must not decide a verdict. */
    @Test
    void runsThatOverlapAreNoChange() {
        ProofVerdict.Result faster = verdict(ProofVerdict.Kind.PROVEN);
        assertEquals(ProofVerdict.Kind.NO_REAL_CHANGE, RepoProof.careful(faster, List.of(478.0, 341.0), List.of(300.0, 290.0), true).kind());
        assertEquals(ProofVerdict.Kind.PROVEN, RepoProof.careful(faster, List.of(478.0, 341.0), List.of(101.0, 89.0), true).kind());
        assertEquals(ProofVerdict.Kind.IMPROVED, RepoProof.careful(faster, List.of(478.0, 341.0), List.of(101.0, 89.0), false).kind());
        ProofVerdict.Result noise = RepoProof.careful(verdict(ProofVerdict.Kind.WORSE), List.of(341.0, 478.0), List.of(490.0, 560.0), true);
        assertEquals(ProofVerdict.Kind.NO_REAL_CHANGE, noise.kind());
        assertTrue(noise.headline().endsWith("NO REAL CHANGE"));
        assertTrue(noise.lines().toString().contains("before 341 ms and 478 ms, after 490 ms and 560 ms"), noise.lines().toString());
        assertEquals(ProofVerdict.Kind.BROKE_SOMETHING, RepoProof.careful(verdict(ProofVerdict.Kind.BROKE_SOMETHING), List.of(9.0), List.of(1.0), false).kind());
    }

    /** Found on CTFd: a fix with 4 calls instead of 53 took 106 ms, then 357 ms while the laptop was busy. */
    @Test
    void doubtfulRunsAreMeasuredAgain() {
        assertTrue(RepoProof.doubt(List.of(230.0, 229.0), List.of(106.0, 357.0)));
        assertTrue(RepoProof.doubt(List.of(456.0, 1143.0), List.of(376.0, 439.0)), "the old code disagrees with itself");
        assertFalse(RepoProof.doubt(List.of(230.0, 229.0), List.of(106.0, 110.0)), "clearly faster");
        assertFalse(RepoProof.doubt(List.of(367.0, 390.0), List.of(357.0, 386.0)), "clearly no change");
        assertTrue(RepoProof.doubt(List.of(400.0, 412.0), List.of(980.0, 1000.0)), "a comment-only change, called WORSE: its runs follow each other");
        assertEquals(ProofVerdict.Kind.NO_REAL_CHANGE, RepoProof.careful(verdict(ProofVerdict.Kind.WORSE), List.of(400.0, 412.0), List.of(980.0, 405.0), true).kind(), "after the third run");
    }

    @Test
    void longListsOfLengthsAreShort() {
        AnswerCheck.Answers many = new AnswerCheck.Answers(new java.util.TreeSet<>(List.of("200")), new java.util.TreeSet<>(), true, 0, java.util.Map.of(), java.util.Map.of("data[].fields", java.util.Collections.nCopies(50, 0).toString()), new java.util.TreeSet<>());
        AnswerCheck.Answers few = new AnswerCheck.Answers(new java.util.TreeSet<>(List.of("200")), new java.util.TreeSet<>(), true, 0, java.util.Map.of(), java.util.Map.of("data[].fields", java.util.Collections.nCopies(10, 0).toString()), new java.util.TreeSet<>());
        assertEquals("changed: row count changed: data[].fields [50 times 0] -> [10 times 0]", AnswerCheck.compare(many, few).line());
    }

    private static ProofVerdict.Result verdict(ProofVerdict.Kind k) {
        return new ProofVerdict.Result(k, 10, 400.0, 100.0, null, null, List.of(), "Proof - branch x: " + k.label, List.of("a", "b"));
    }

    @Test
    void onlyEnvFilesAndSqliteDatabasesAreCopied() throws Exception {
        Path f = Files.createDirectories(dir.resolve("app"));
        Files.createDirectories(f.resolve("instance"));
        Files.createDirectories(f.resolve(".venv/Lib"));
        Files.write(f.resolve("instance/shop.db"), "SQLite format 3\0rest".getBytes(StandardCharsets.US_ASCII));
        Files.write(f.resolve(".venv/Lib/x.db"), "SQLite format 3\0rest".getBytes(StandardCharsets.US_ASCII));
        for (String n : List.of(".env", ".env.local", ".env.example", "Thumbs.db", "big.log")) Files.writeString(f.resolve(n), "x");
        List<String> found = LocalFiles.find(f, List.of(".env", ".env.local", ".env.example", "Thumbs.db", "big.log", "instance/", ".venv/", "../outside"));
        assertEquals(List.of(".env", ".env.local", "instance/shop.db"), found);
        Path copy = Files.createDirectories(dir.resolve("copy"));
        List<Path> made = LocalFiles.copy(f, found, copy);
        assertEquals(3, made.size());
        assertTrue(Files.exists(copy.resolve("instance/shop.db")));
        assertTrue(LocalFiles.delete(made));
        assertFalse(Files.exists(copy.resolve(".env")));
        assertTrue(Files.exists(f.resolve(".env")));
    }

    @Test
    void anAppInstalledAsALinkToTheFolderIsRefused() throws Exception {
        Path top = Files.createDirectories(dir.resolve("My App"));
        Path env = Files.createDirectories(top.resolve(".venv"));
        Files.writeString(env.resolve("pyvenv.cfg"), "");
        String python = Files.createDirectories(env.resolve("Scripts")).resolve("python.exe").toString();
        Path site = Files.createDirectories(env.resolve("Lib/site-packages"));
        Files.writeString(site.resolve("other.pth"), "C:\\somewhere\\else\n");
        Files.writeString(site.resolve("env.pth"), site + "\n");
        assertEquals(List.of(), LinkedInstall.find(python, top).roots(), "the environment itself is inside the folder");

        String sep = java.io.File.separator;
        String mine = top.toString().replace("\\", "\\\\");
        String in = java.io.File.separator.replace("\\", "\\\\");
        Files.writeString(site.resolve("__editable__.app.pth"), top + sep + "src\n");
        LinkedInstall linked = LinkedInstall.find(python, top);
        assertEquals(List.of(Path.of("src")), linked.roots());
        Path copy = dir.resolve("copy");
        assertEquals(copy.resolve("src").toString(), linked.first(copy));
        assertEquals(copy.resolve("src") + java.io.File.pathSeparator + "own", linked.env(copy, Map.of("PYTHONPATH", "own")).get("PYTHONPATH"));

        Files.writeString(site.resolve("__editable___app_finder.py"), "MAPPING: dict[str, str] = {'app': '" + mine + in + "lib" + in + "app'}");
        assertEquals(java.util.Set.of(Path.of("src"), Path.of("lib")), java.util.Set.copyOf(LinkedInstall.find(python, top).roots()));
        Files.writeString(site.resolve("__editable___app_finder.py"), "MAPPING = {'app': '" + mine + in + "code'}");
        assertThrows(RepoProof.Refused.class, () -> LinkedInstall.find(python, top), "the folder has another name than the package");
    }

    /** With a real Python: the copy's code is used, and a module only the person's folder has is refused. */
    @Test
    void pythonIsAskedWhereItFindsTheCode() throws Exception {
        Path top = Files.createDirectories(dir.resolve("mine"));
        Path copy = Files.createDirectories(dir.resolve("copied"));
        for (Path p : List.of(top, copy)) Files.writeString(Files.createDirectories(p.resolve("src/shop")).resolve("__init__.py"), "");
        try {
            assumeTrue(new ProcessBuilder("python", "-m", "venv", "--without-pip", top.resolve(".venv").toString()).start().waitFor() == 0);
        } catch (java.io.IOException e) {
            assumeTrue(false, "no Python on this computer");
        }
        boolean windows = java.io.File.separatorChar == '\\';
        Path python = top.resolve(windows ? ".venv/Scripts/python.exe" : ".venv/bin/python");
        Path site;
        try (var all = Files.walk(top.resolve(".venv"), 5)) {
            site = all.filter(p -> p.endsWith("site-packages")).findFirst().orElseThrow();
        }
        Files.writeString(site.resolve("shop.pth"), top.resolve("src") + "\n");
        LinkedInstall linked = LinkedInstall.find(python.toString(), top);
        assertDoesNotThrow(() -> linked.check(copy, copy, System.getenv()));
        Files.writeString(top.resolve("src/extra.py"), "");
        RepoProof.Refused r = assertThrows(RepoProof.Refused.class, () -> linked.check(copy, copy, System.getenv()));
        assertTrue(r.getMessage().contains("a copy would still use extra from your folder"), r.getMessage());
    }

    /** Debug toolbars turn a redirect to the login into a normal page with a link. */
    @Test
    void aHeldBackLoginRedirectIsSeen() {
        String flask = "<html><head>\n<title>Redirect intercepted</title></head><p>Location: <a href=\"%s\">x</a>";
        String django = "<title>Django Debug Toolbar Redirects Panel: 302 Found</title><a id=\"redirect_to\" href=\"%s\">x</a>";
        for (String page : List.of(flask, django)) {
            assertTrue(LoginGate.asksForLogin(200, null, page.formatted("/auth/login?a=1&amp;next=%2Fadmin")));
            assertFalse(LoginGate.asksForLogin(200, null, page.formatted("/basket/")));
        }
        assertFalse(LoginGate.asksForLogin(200, null, "<title>Shop</title><a href=\"/login\">Log in</a>"), "a page with a login link");
        assertTrue(LoginGate.asksForLogin(302, "/login", ""));
        assertTrue(LoginGate.asksForLogin(302, "/auth/reauth?next=%2Fadmin", ""));
        assertFalse(LoginGate.asksForLogin(302, "/authors/1", ""));
    }

    @Test
    void aNewPythonEnvironmentIsNoChange() throws Exception {
        TempRepo repo = new TempRepo(dir.resolve("fresh"));
        com.proofix.agent.proof.Git git = new com.proofix.agent.proof.Git(repo.dir, dir.resolve("hooks"), System.getenv());
        assertEquals(List.of(), com.proofix.agent.proof.Copies.changed(git, repo.dir));
        Files.writeString(Files.createDirectories(repo.dir.resolve("env1")).resolve("pyvenv.cfg"), "");
        assertEquals(List.of(), com.proofix.agent.proof.Copies.changed(git, repo.dir));
        Files.writeString(repo.dir.resolve("notes.txt"), "x");
        assertEquals(List.of("notes.txt"), com.proofix.agent.proof.Copies.changed(git, repo.dir));
    }

    /** Known security tokens are taken out; everything around them is still compared, also far down a long page. */
    @Test
    void securityTokensAreNotAChange() {
        for (String t : List.of("<input type=\"hidden\" name=\"csrfmiddlewaretoken\" value=\"%s\">", "<input id='csrf_token' value='%s' name='csrf_token'/>",
                "<meta name=\"csrf-token\" content=\"%s\" />", "<body hx-headers='{\"X-CSRFToken\": \"%s\"}'>", "<script nonce=\"%s\">")) {
            String one = AnswerCheck.withoutTokens(t.formatted("aB1"));
            assertEquals(one, AnswerCheck.withoutTokens(t.formatted("zZ9")), t);
            assertFalse(one.contains("aB1"), one);
            assertFalse(one.equals(AnswerCheck.withoutTokens(t.formatted(""))), "a lost token is a change");
        }
        for (String t : List.of("<input name=\"total\" value=\"10\">", "<input name=\"reset_token_count\" value=\"10\">", "<p>csrf_token 10</p>")) {
            assertEquals(t, AnswerCheck.withoutTokens(t));
        }
        String page = "<input name=\"csrf_token\" value=\"%s\"><b>%s</b>";
        assertFalse(AnswerCheck.withoutTokens(page.formatted("a", "10")).equals(AnswerCheck.withoutTokens(page.formatted("b", "9"))), "the same line");
    }

    /** Found on django-oscar, whose pages show the minute they were made. */
    @Test
    void onlyATimeOrADateMayBeAClock() throws Exception {
        String page = "<meta name='created' content='%s'><b>%s</b>";
        AnswerCheck.Answers old = html(page.formatted("24th Dec 2026 04:29", "10"), false);
        AnswerCheck.Answers later = html(page.formatted("24th Dec 2026 04:31", "10"), false);
        assertEquals(java.util.Set.of("text line 2"), AnswerCheck.clockOnly(old, later));
        assertFalse(AnswerCheck.compare(old, later).same(), "on its own it stays a change");
        assertTrue(AnswerCheck.compare(old.without(AnswerCheck.clockOnly(old, later)), later).same());
        assertEquals(java.util.Set.of(), AnswerCheck.clockOnly(old, html(page.formatted("24th Dec 2026 04:31", "9"), false)), "more than the time changed");
        assertEquals(java.util.Set.of(), AnswerCheck.clockOnly(old, old));
        for (String[] t : new String[][] {{"2026-12-24T04:29:01.5Z", "2026-12-25T00:01:02Z"}, {"Dec. 24, 2026, 4:29 p.m.", "Dec. 25, 2026, 4:30 a.m."},
                {"24/12/2026", "25/12/2026"}, {"1 minute ago", "3 minutes ago"}}) {
            assertEquals(1, AnswerCheck.clockOnly(html(t[0], false), html(t[1], false)).size(), t[0]);
        }
        for (String[] t : new String[][] {{"10.50", "10.60"}, {"Total 10", "Total 9"}, {"3 minutes", "4 minutes"}, {"1.2.3", "1.2.4"}}) {
            assertEquals(0, AnswerCheck.clockOnly(html(t[0], false), html(t[1], false)).size(), t[0]);
        }
    }

    @Test
    void theEndOfALongPageIsCompared() throws Exception {
        String many = "<p>row</p>\n".repeat(3000);
        AnswerCheck.Diff d = AnswerCheck.compare(html(many + "<p>Total 10</p>", false), html(many + "<p>Total 9</p>", false));
        assertEquals("changed: values changed: text line 3002", d.line());
    }

    /** HTML pages are compared line by line; a line with a new token every time doesn't count, a changed total does. */
    @Test
    void htmlAnswersAreCompared() throws Exception {
        AnswerCheck.Answers ten = html("<p>Total 10</p>", false);
        assertTrue(AnswerCheck.compare(ten, html("<p>Total 10</p>", false)).same());
        AnswerCheck.Diff d = AnswerCheck.compare(ten, html("<p>Total 9</p>", false));
        assertEquals("changed: values changed: text line 2", d.line());
        assertFalse(html("<p>Total 10</p>", true).comparable(), "one line that is new every time: nothing to compare");
        assertTrue(ten.comparable());
    }

    private static AnswerCheck.Answers html(String line, boolean oneLine) throws Exception {
        HttpServer s = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        s.createContext("/", x -> {
            byte[] b = ("<input value=\"" + System.nanoTime() + "\">" + (oneLine ? "" : "\n") + line).getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(200, b.length);
            x.getResponseBody().write(b);
            x.close();
        });
        s.start();
        try {
            return AnswerCheck.check("http://127.0.0.1:" + s.getAddress().getPort(), "GET", "/", null);
        } finally {
            s.stop(0);
        }
    }

    /** Tracing made Flask and Django pages up to 44% slower: it counts in starts of its own, and no time comes from those. */
    @Test
    void theTimesComeFromStartsWithoutTracing() {
        List<RepoProof.Start> go = RepoProof.order(false);
        assertEquals(List.of(false, true, true, false), go.stream().map(RepoProof.Start::fix).toList());
        assertTrue(go.stream().noneMatch(RepoProof.Start::look), "Go as before");
        List<RepoProof.Start> python = RepoProof.order(true);
        assertEquals(List.of(new RepoProof.Start(false, true), new RepoProof.Start(true, true)), python.subList(0, 2));
        assertEquals(go, python.subList(2, 6), "the same four timed starts");
        com.proofix.agent.proof.ChangeChecks.Change change = com.proofix.agent.proof.ChangeChecks.of("M\ta.py", " 1 file changed, 1 insertion(+)");
        String q = new RepoProof.Proposal("branch x", "abc", change, true, List.of("/a"), List.of(5), 4, java.time.Duration.ofSeconds(38), List.of(), true, false, true).question();
        assertTrue(q.contains("each copy runs once for a short look that counts its database calls; the times are measured without tracing."), q);
        assertTrue(q.contains("at most 6 times, or 8 when the first runs leave a doubt"), q);
    }
}
