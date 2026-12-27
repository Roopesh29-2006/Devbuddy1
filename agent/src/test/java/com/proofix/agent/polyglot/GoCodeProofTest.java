package com.proofix.agent.polyglot;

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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** "Test a fix" with a real Go app that may not be built from the copy's own code. Skipped where Go is not installed. */
class GoCodeProofTest {

    private static final String MAIN = """
            package main

            import (
            	"fmt"
            	"net/http"
            	"os"
            	"time"
            	%s
            )

            func main() {
            	http.HandleFunc("GET /items", func(w http.ResponseWriter, r *http.Request) {
            		time.Sleep(%d * time.Millisecond)
            		fmt.Fprintf(w, "{\\"total\\":%%d}", %s)
            	})
            	http.HandleFunc("GET /health", func(w http.ResponseWriter, r *http.Request) { fmt.Fprint(w, "ok") })
            	fmt.Println(http.ListenAndServe("127.0.0.1:"+os.Args[1], nil))
            }
            """;
    private static final String PRICES = "package prices\n\nfunc Total() int { return 10 }\n";

    @TempDir
    Path dir;
    private TempRepo shop;
    private final List<String> said = new ArrayList<>();

    @BeforeEach
    void needGo() throws Exception {
        RepoProofTest.needGo();
        shop = new TempRepo(dir.resolve("shop"));
    }

    /** {@code replaced}: the folder go.mod points to for the package "prices"; null: the app has one package. */
    private void repo(String replaced) throws Exception {
        String more = replaced == null ? "" : "\"prices\"";
        String total = replaced == null ? "10" : "prices.Total()";
        shop.write("go.mod", "module shop\n\ngo 1.22\n" + (replaced == null ? "" : "\nrequire prices v0.0.0\n\nreplace prices => " + replaced + "\n"))
                .write("main.go", MAIN.formatted(more, 80, total)).write(".gitignore", "*.exe\nshop-app\n");
    }

    private void branch() throws Exception {
        String slow = Files.readString(shop.dir.resolve("main.go"));
        shop.commit("first");
        shop.branch("fix/good", c -> c.write("main.go", slow.replace("Sleep(80", "Sleep(5")));
    }

    private Map<String, Object> prove(String start) throws Exception {
        int port = LoginProofTest.freePort();
        try (PolyglotRepoService service = new PolyglotRepoService(dir.resolve("data"))) {
            RepoProof.Request q = new RepoProof.Request("fix/good", "GET", "/items", List.of("/items"), List.of(1), 1, 1000,
                    start + " " + port, "http://127.0.0.1:" + port, "/health", "go version");
            return new RepoProof(service, ask -> true, said::add, System.getenv(), Clock.systemUTC()).run(PolyglotAnalyzer.analyze(shop.dir), q, () -> { });
        }
    }

    private void stopped(String why, Map<String, Object> out) {
        assertEquals("NOT RUN", out.get("result"), out + "\n" + said);
        assertEquals(why, out.get("why"), said.toString());
        assertNull(out.get("lines"));
        assertFalse(said.stream().anyMatch(s -> s.contains("slowest 5%")), "no load on the wrong code: " + said);
    }

    private String build(String... more) throws Exception {
        String name = File.separatorChar == '\\' ? "shop-app.exe" : "shop-app";
        List<String> w = new ArrayList<>(List.of("go", "build", "-o", name));
        w.addAll(List.of(more));
        w.add(".");
        assertEquals(0, new ProcessBuilder(w).directory(shop.dir.toFile()).inheritIO().start().waitFor());
        return "./" + name;
    }

    @Test
    void aReadyBuiltProgramGetsNoVerdict() throws Exception {
        repo(null);
        branch();
        stopped("This copy is running a program that wasn't built from its own code, so DevBuddy can't compare. "
                + "Use \"go run .\" as the start command, so each copy builds its own code.", prove(build()));
        assertTrue(said.stream().anyMatch(s -> s.contains("main.go") && s.contains("shop")), "the page says which folder: " + said);
    }

    @Test
    void aProgramThatHidesItsFoldersGetsNoVerdict() throws Exception {
        repo(null);
        branch();
        stopped("DevBuddy couldn't check which code this copy was built from, so it can't compare. "
                + "Use \"go run .\" as the start command, without -trimpath.", prove(build("-trimpath")));
    }

    /** Total() is so small that Go copies it into main: no path of that folder is left in the program. */
    @Test
    void goModPointingToAnotherFolderGetsNoVerdict() throws Exception {
        Path other = Files.createDirectories(dir.resolve("prices"));
        Files.writeString(other.resolve("go.mod"), "module prices\n\ngo 1.22\n");
        Files.writeString(other.resolve("prices.go"), PRICES);
        repo(other.toString().replace('\\', '/'));
        branch();
        stopped("This copy is running code from another folder, so DevBuddy can't compare. go.mod or go.work points to a folder outside this project. "
                + "Put that code inside the project, or use a published version of it.", prove("go run ."));
        assertTrue(said.stream().anyMatch(s -> s.contains("prices")), said.toString());
    }

    @Test
    void aNormalAppIsJudgedAsBefore() throws Exception {
        repo(null);
        branch();
        Map<String, Object> out = prove("go run .");
        assertEquals("PROVEN", out.get("result"), out + "\n" + said);
    }

    /** A folder inside the project comes with every copy. */
    @Test
    void goModPointingInsideTheProjectIsFine() throws Exception {
        repo("./internal/prices");
        shop.write("internal/prices/go.mod", "module prices\n\ngo 1.22\n").write("internal/prices/prices.go", PRICES);
        branch();
        Map<String, Object> out = prove("go run .");
        assertEquals("PROVEN", out.get("result"), out + "\n" + said);
    }
}
