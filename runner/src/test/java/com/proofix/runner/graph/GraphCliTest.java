package com.proofix.runner.graph;

import ai.relatedb.Database;
import com.proofix.runner.testutil.Fixtures;
import com.proofix.runner.testutil.RunnerHarness;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** scan --graph through the real CLI. */
class GraphCliTest {

    @TempDir
    Path tmp;

    private Path repo() {
        Path repo = tmp.resolve("repo");
        Fixtures.write(repo, "pom.xml", GraphSourcesTest.POM);
        Fixtures.write(repo, "src/main/java/p/A.java", "package p; class A { B b; void a() { b.b(); } }");
        Fixtures.write(repo, "src/main/java/p/B.java", "package p; class B { void b() {} }");
        return repo;
    }

    private static long calls(Path g) {
        try (Database db = Database.openReadOnly(g.toString()); Database.Connection c = db.connect()) {
            return (Long) c.query("MATCH ()-[c:CALLS]->() RETURN count(c)").rows().get(0).get(0);
        }
    }

    @Test
    void scanWritesTheGraphAndNamesItInFacts() {
        Path g = tmp.resolve("out/graph.rl");
        RunnerHarness.Outcome o = RunnerHarness.scan(repo(), tmp.resolve("out"), "--graph", g.toString());
        assertEquals(0, o.exit(), o.stderr());
        assertTrue(Files.isRegularFile(g));
        assertEquals("graph.rl", o.json().get("graph").get("file").asText());
        assertEquals(1, calls(g));
        assertFalse(o.everything().contains(tmp.toString()), "no absolute path in output");
    }

    @Test
    void rescanAfterRemovingACallDropsTheOldEdge() {
        Path repo = repo();
        Path g = tmp.resolve("out/graph.rl");
        assertEquals(0, RunnerHarness.scan(repo, tmp.resolve("out"), "--graph", g.toString()).exit());
        assertEquals(1, calls(g));
        Fixtures.write(repo, "src/main/java/p/A.java", "package p; class A { B b; void a() { } }");
        assertEquals(0, RunnerHarness.scan(repo, tmp.resolve("out"), "--graph", g.toString()).exit());
        assertEquals(0, calls(g));
    }

    @Test
    void graphInsideTheScannedRepositoryIsRefused() throws Exception {
        Path repo = repo();
        for (Path g : List.of(repo.resolve("graph.rl"), repo.resolve("src/../g.rl"), repo.resolve("src/main/g.rl"))) {
            RunnerHarness.Outcome o = RunnerHarness.scan(repo, tmp.resolve("out"), "--graph", g.toString());
            assertEquals(2, o.exit(), g.toString());
            assertTrue(o.stderr().contains("--graph must be outside the scanned repository"));
        }
        try (var s = Files.walk(repo)) {
            assertFalse(s.anyMatch(p -> p.toString().endsWith(".rl")), "nothing was written into the repo");
        }
    }

    @Test
    void graphMustBeARelateFile() {
        RunnerHarness.Outcome o = RunnerHarness.scan(repo(), tmp.resolve("out"), "--graph", tmp.resolve("g.db").toString());
        assertEquals(2, o.exit());
    }

    @Test
    void aFailedScanLeavesThePreviousGraph() throws Exception {
        Path g = tmp.resolve("out/graph.rl");
        assertEquals(0, RunnerHarness.scan(repo(), tmp.resolve("out"), "--graph", g.toString()).exit());
        byte[] before = Files.readAllBytes(g);
        RunnerHarness.Outcome o = RunnerHarness.scan(tmp.resolve("no-such-repo"), tmp.resolve("out"), "--graph", g.toString());
        assertEquals(3, o.exit());
        assertTrue(java.util.Arrays.equals(before, Files.readAllBytes(g)));
    }

    @Test
    void missingGraphDirectoryIsAnOutputError() {
        RunnerHarness.Outcome o = RunnerHarness.scan(repo(), tmp.resolve("out"), "--graph", tmp.resolve("nope/g.rl").toString());
        assertEquals(4, o.exit());
    }
}
