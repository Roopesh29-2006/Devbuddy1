package com.proofix.agent.polyglot;

import com.proofix.agent.approval.Approver;
import com.proofix.agent.proof.TempRepo;
import com.proofix.runner.polyglot.PolyglotAnalyzer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * "Test a fix" with a real Flask app whose code may come from another folder than the copy. The page's work is in the
 * package "shop" under src/, as in django-oscar. Skipped where Flask is not installed; nothing is downloaded.
 */
class OwnCodeProofTest {

    private static final String STOPPED = "This copy is running code from another folder, so DevBuddy can't compare.";
    private static final boolean WINDOWS = File.separatorChar == '\\';
    private static final String PYTHON = WINDOWS ? "python" : "python3";
    /** Imports the package when the app starts, or only when the page is opened. */
    private static final String APP = """
            import sys
            from flask import Flask
            %s
            app = Flask(__name__)
            @app.get("/items")
            def items():
                from shop.work import total
                return {"total": total()}
            @app.get("/health")
            def health(): return "ok"
            """;
    private static final String WORK = "import time\ndef total():\n    time.sleep(%s)\n    return 10\n";

    @TempDir
    Path dir;
    private TempRepo shop;
    private final List<String> said = new ArrayList<>();

    @BeforeEach
    void needFlask() {
        boolean there = false;
        try {
            Process p = new ProcessBuilder(PYTHON, "-c", "import flask").redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            there = p.waitFor(20, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            // no Python here
        }
        assumeTrue(there, "Flask is not installed");
    }

    private void repo(String atStart) throws Exception {
        shop = new TempRepo(dir.resolve("shop"));
        shop.write("requirements.txt", "flask\n").write("app.py", APP.formatted(atStart))
                .write("src/shop/__init__.py", "").write("src/shop/work.py", WORK.formatted("0.08")).write(".gitignore", "__pycache__/\n");
        shop.commit("first");
        shop.branch("fix/good", c -> c.write("src/shop/work.py", WORK.formatted("0.005")));
    }

    /** The same package in a folder that is not the repository: an older checkout. */
    private Path elsewhere() throws Exception {
        Path other = dir.resolve("old checkout/src");
        Files.createDirectories(other.resolve("shop"));
        Files.writeString(other.resolve("shop/__init__.py"), "");
        Files.writeString(other.resolve("shop/work.py"), WORK.formatted("0.08"));
        return other;
    }

    /** A Python environment with the app installed as a link to {@code src}. */
    private String linked(Path src) throws Exception {
        Path env = dir.resolve("env");
        assertEquals(0, new ProcessBuilder(PYTHON, "-m", "venv", "--without-pip", "--system-site-packages", env.toString()).start().waitFor());
        Path site;
        try (Stream<Path> all = Files.walk(env, 5)) {
            site = all.filter(p -> p.endsWith("site-packages")).findFirst().orElseThrow();
        }
        Files.writeString(site.resolve("__editable__.shop-1.0.pth"), src + "\n");
        return env.resolve(WINDOWS ? "Scripts/python.exe" : "bin/python").toString();
    }

    private Map<String, Object> prove(String python, String setting) throws Exception {
        int port = LoginProofTest.freePort();
        Approver noPackages = ask -> !(ask instanceof Approver.InstallProposal);
        try (PolyglotRepoService service = new PolyglotRepoService(dir.resolve("data"))) {
            String start = (setting.isEmpty() ? "" : "\"" + setting + "\" ") + "\"" + python + "\" -m flask --app app run --port " + port;
            RepoProof.Request q = new RepoProof.Request("fix/good", "GET", "/items", List.of("/items"), List.of(1), 1, 1000,
                    start, "http://127.0.0.1:" + port, "/health", "\"" + python + "\" -c pass");
            Map<String, Object> out = new RepoProof(service, noPackages, said::add, System.getenv(), Clock.systemUTC()).run(PolyglotAnalyzer.analyze(shop.dir), q, () -> { });
            Path left = dir.resolve("data/code-check/asked");
            if (Files.isDirectory(left)) try (Stream<Path> files = Files.list(left)) {
                assertEquals(List.of(), files.toList(), "nothing of the check stays");
            }
            return out;
        }
    }

    private void stopped(Map<String, Object> out) {
        assertEquals("NOT RUN", out.get("result"), out + "\n" + said);
        assertEquals(STOPPED, out.get("why"), said.toString());
        assertNull(out.get("lines"));
        assertNull(out.get("afterP95Ms"));
        assertTrue(said.stream().anyMatch(s -> s.contains("shop") && s.contains("old checkout")), "the page says which code and which folder: " + said);
        assertFalse(said.stream().anyMatch(s -> s.contains("slowest 5%")), "no load on the wrong code: " + said);
    }

    private void proven(Map<String, Object> out) {
        assertEquals("PROVEN", out.get("result"), out + "\n" + said);
    }

    @Test
    void anAppInstalledAsALinkToAnotherFolderGetsNoVerdict() throws Exception {
        repo("import shop.work");
        stopped(prove(linked(elsewhere()), ""));
    }

    @Test
    void aPythonPathToAnotherFolderGetsNoVerdict() throws Exception {
        repo("import shop.work");
        stopped(prove(PYTHON, "PYTHONPATH=" + elsewhere()));
    }

    /** The page imports the package only when it is opened: seen before the load test. */
    @Test
    void codeThatIsLoadedLaterIsSeenToo() throws Exception {
        repo("");
        stopped(prove(linked(elsewhere()), ""));
    }

    @Test
    void aNormalAppIsJudgedAsBefore() throws Exception {
        repo("import shop.work");
        proven(prove(PYTHON, "PYTHONPATH=src"));
    }

    /** A link to the opened folder itself: DevBuddy puts the copy's code first, as before. */
    @Test
    void aLinkToTheOpenedFolderIsStillJudged() throws Exception {
        repo("import shop.work");
        proven(prove(linkedToTheShop(), ""));
    }

    private String linkedToTheShop() throws Exception {
        return linked(shop.dir.resolve("src"));
    }

    /** "python -E" ignores the environment, so the app can't be asked. */
    @Test
    void anAppThatCantBeAskedGetsNoVerdict() throws Exception {
        repo("sys.path.insert(0, 'src')");
        int port = LoginProofTest.freePort();
        try (PolyglotRepoService service = new PolyglotRepoService(dir.resolve("data"))) {
            RepoProof.Request q = new RepoProof.Request("fix/good", "GET", "/items", List.of("/items"), List.of(1), 1, 1000,
                    PYTHON + " -E -m flask --app app run --port " + port, "http://127.0.0.1:" + port, "/health", "");
            Map<String, Object> out = new RepoProof(service, ask -> !(ask instanceof Approver.InstallProposal), said::add, System.getenv(), Clock.systemUTC())
                    .run(PolyglotAnalyzer.analyze(shop.dir), q, () -> { });
            assertEquals("NOT RUN", out.get("result"), out.toString());
            assertTrue(out.get("why").toString().startsWith("DevBuddy couldn't check which folder this copy's code comes from"), out.toString());
        }
    }
}
