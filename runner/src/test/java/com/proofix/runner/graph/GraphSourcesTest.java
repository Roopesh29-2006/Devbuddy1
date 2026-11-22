package com.proofix.runner.graph;

import com.proofix.runner.config.ConfigFactsExtractor;
import com.proofix.runner.detect.MarkerReader;
import com.proofix.runner.detect.StackDetector;
import com.proofix.runner.detect.model.Detection;
import com.proofix.runner.scan.Limits;
import com.proofix.runner.scan.Scanner;
import com.proofix.runner.scan.model.ScanResult;
import com.proofix.runner.scan.model.Warning;
import com.proofix.runner.source.JavaSources;
import com.proofix.runner.testutil.Fixtures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The graph's source pass, through the real scanner and extractor. */
class GraphSourcesTest {

    @TempDir
    Path tmp;

    static final String POM = """
            <project><modelVersion>4.0.0</modelVersion><groupId>g</groupId><artifactId>a</artifactId><version>1</version>
            <dependencies><dependency><groupId>org.postgresql</groupId><artifactId>postgresql</artifactId></dependency></dependencies>
            </project>
            """;

    private int repos;

    private Path repo() {
        Path repo = tmp.resolve("repo" + repos++);
        Fixtures.write(repo, "pom.xml", POM);
        Fixtures.write(repo, "src/main/java/p/A.java", "package p; class A { B b; void a() { b.b(); } }");
        Fixtures.write(repo, "src/main/java/p/B.java", "package p; class B { void b() {} }");
        return repo;
    }

    static ConfigFactsExtractor.Result extract(Path repo, int maxGraph) {
        try {
            ScanResult scan = Scanner.forRepo(Limits.DEFAULTS).scan(repo);
            Detection d = new StackDetector(Limits.DEFAULTS.maxMarkerBytes()).detect(scan);
            return ConfigFactsExtractor.extract(scan, d, new MarkerReader(scan.root(), Limits.DEFAULTS.maxMarkerBytes()),
                    JavaSources.MAX_PARSED, maxGraph);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<String> codes(ConfigFactsExtractor.Result r) {
        return r.warnings().stream().map(w -> w.code() + (w.path() == null ? "" : " " + w.path())).toList();
    }

    @Test
    void completeGraphOfACleanModule() {
        ConfigFactsExtractor.Result r = extract(repo(), GraphSources.MAX_PARSED);
        assertTrue(r.graph().complete());
        assertEquals(List.of(), codes(r));
        assertTrue(r.graph().edges().stream().anyMatch(e -> e.type().equals("CALLS")
                && e.from().equals("Method:p.A.a()") && e.to().equals("Method:p.B.b()")));
        assertTrue(r.graph().nodes().stream().anyMatch(n -> n.key().equals("Datastore:POSTGRESQL")));
    }

    @Test
    void asyncEventAndReflectionMakeTheGraphIncomplete() {
        for (String token : List.of("@Async", "@EventListener", "@TransactionalEventListener", "@Scheduled", "@Aspect")) {
            Path repo = repo();
            Fixtures.write(repo, "src/main/java/p/E.java", "package p;\nclass E {\n " + token + "\n void on() {} }");
            ConfigFactsExtractor.Result r = extract(repo, GraphSources.MAX_PARSED);
            assertFalse(r.graph().complete(), token);
            assertEquals(List.of("GRAPH_NOT_COVERED src/main/java/p/E.java"), codes(r), token);
        }
        Path repo = repo();
        Fixtures.write(repo, "src/main/java/p/P.java",
                "package p; import org.springframework.context.ApplicationEventPublisher; class P { ApplicationEventPublisher pub; }");
        Fixtures.write(repo, "src/main/java/p/R.java", "package p; class R { void x(java.lang.reflect.Method m) throws Exception { m.invoke(null); } }");
        assertEquals(List.of("GRAPH_NOT_COVERED src/main/java/p/P.java", "GRAPH_NOT_COVERED src/main/java/p/R.java"),
                codes(extract(repo, GraphSources.MAX_PARSED)));
    }

    @Test
    void limitHitMakesTheGraphIncomplete() {
        ConfigFactsExtractor.Result r = extract(repo(), 1);
        assertFalse(r.graph().complete());
        assertEquals(List.of("GRAPH_LIMIT_HIT"), codes(r));
        assertFalse(r.graph().nodes().stream().anyMatch(n -> n.key().startsWith("Method:p.B")), "B.java was not parsed");
    }

    @Test
    void unparseableSourceIsWarnedOnceAndMakesTheGraphIncomplete() {
        Path repo = repo();
        Fixtures.write(repo, "src/main/java/p/Bad.java", "package p; class Bad { void x( }");
        ConfigFactsExtractor.Result r = extract(repo, GraphSources.MAX_PARSED);
        assertFalse(r.graph().complete());
        assertEquals(List.of("SOURCE_UNPARSEABLE src/main/java/p/Bad.java"), codes(r));
        Warning w = r.warnings().get(0);
        assertFalse(w.message().contains("void x"), "parser messages are never kept");
    }

    @Test
    void kotlinSourcesAreNotCovered() {
        Path repo = repo();
        Fixtures.write(repo, "src/main/kotlin/p/K.kt", "class K");
        ConfigFactsExtractor.Result r = extract(repo, GraphSources.MAX_PARSED);
        assertFalse(r.graph().complete());
        assertTrue(codes(r).contains("GRAPH_NOT_COVERED src/main/kotlin/p/K.kt"));
    }

    @Test
    void testSourcesAreNeverInTheGraph() {
        Path repo = repo();
        Fixtures.write(repo, "src/test/java/p/ATest.java", "package p; class ATest { A a; void t() { a.a(); } }");
        ConfigFactsExtractor.Result r = extract(repo, GraphSources.MAX_PARSED);
        assertFalse(r.graph().nodes().stream().anyMatch(n -> n.key().contains("ATest")));
    }

    @Test
    void factsJsonHasTheGraphBlock() {
        com.proofix.runner.testutil.RunnerHarness.Outcome o =
                com.proofix.runner.testutil.RunnerHarness.scan(repo(), tmp.resolve("out"));
        assertEquals(0, o.exit());
        com.fasterxml.jackson.databind.JsonNode g = o.json().get("graph");
        List<String> keys = new java.util.ArrayList<>();
        g.fieldNames().forEachRemaining(keys::add);
        assertEquals(List.of("nodes", "edges", "unresolvedCalls", "complete", "file"), keys);
        assertTrue(g.get("nodes").asInt() > 0);
        assertEquals(1, g.get("edges").asInt());
        assertTrue(g.get("complete").asBoolean());
        assertTrue(g.get("file").isNull());
    }

    @Test
    void noBackendModuleMeansAnEmptyIncompleteGraph() {
        Path repo = tmp.resolve("node");
        Fixtures.write(repo, "package.json", "{\"name\":\"x\"}");
        ConfigFactsExtractor.Result r = extract(repo, GraphSources.MAX_PARSED);
        assertFalse(r.graph().complete());
        assertEquals(0, r.graph().nodes().size());
    }
}
