package com.proofix.runner.graph;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.proofix.runner.cli.Cli;
import com.proofix.runner.testutil.Fixtures;
import com.proofix.runner.testutil.RunnerHarness;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** `ask` through the real CLI over a graph written by `scan --graph`. */
class GraphAskTest {

    @TempDir
    Path tmp;

    Path graph;

    record Asked(int exit, byte[] stdout, String stderr) {
        JsonNode json() {
            try {
                return new ObjectMapper().readTree(stdout);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        List<String> endpoints() {
            List<String> out = new ArrayList<>();
            json().get("answers").forEach(a -> out.add(a.get("endpoint").get("method").asText() + " "
                    + a.get("endpoint").get("path").asText()));
            return out;
        }
    }

    static Asked ask(String... args) {
        ByteArrayOutputStream so = new ByteArrayOutputStream();
        ByteArrayOutputStream se = new ByteArrayOutputStream();
        List<String> all = new ArrayList<>(List.of("ask"));
        all.addAll(List.of(args));
        int exit = new Cli().run(all.toArray(String[]::new), new PrintStream(so, true, StandardCharsets.UTF_8),
                new PrintStream(se, true, StandardCharsets.UTF_8));
        return new Asked(exit, so.toByteArray(), se.toString(StandardCharsets.UTF_8));
    }

    @BeforeEach
    void scan() {
        Path repo = tmp.resolve("repo");
        Fixtures.write(repo, "pom.xml", GraphSourcesTest.POM);
        Fixtures.write(repo, "src/main/java/p/C.java", """
                package p;
                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.RestController;
                @RestController
                class C {
                    private Notifier notifier;
                    private Ping ping;
                    private Deep deep;
                    @GetMapping("/notify")
                    void notifyAll2() { notifier.send(); }
                    @GetMapping("/loop")
                    void loop() { ping.ping(); }
                    @GetMapping("/deep")
                    void deep() { deep.m0(); }
                }
                """);
        Fixtures.write(repo, "src/main/java/p/Notifier.java", "package p; interface Notifier { void send(); }");
        Fixtures.write(repo, "src/main/java/p/HttpNotifier.java", """
                package p;
                import org.springframework.web.client.RestTemplate;
                class HttpNotifier implements Notifier { private RestTemplate http; public void send() { http.postForObject(null, null, null); } }
                """);
        Fixtures.write(repo, "src/main/java/p/LogNotifier.java", "package p; class LogNotifier implements Notifier { public void send() { } }");
        Fixtures.write(repo, "src/main/java/p/Ping.java", "package p; class Ping { Pong pong; void ping() { pong.pong(); } }");
        Fixtures.write(repo, "src/main/java/p/Pong.java", """
                package p;
                class Pong { Ping ping; void pong() { ping.ping(); System.getenv("LOOP_SETTING"); } }
                """);
        StringBuilder deep = new StringBuilder("package p;\nclass Deep {\n");
        for (int i = 0; i < 30; i++) {
            deep.append("    void m").append(i).append("() { ");
            if (i == 24) deep.append("System.getenv(\"NEAR_LIMIT\"); ");
            if (i == 25) deep.append("System.getenv(\"TOO_DEEP\"); ");
            if (i < 29) deep.append("m").append(i + 1).append("(); ");
            deep.append("}\n");
        }
        Fixtures.write(repo, "src/main/java/p/Deep.java", deep.append("}\n").toString());
        graph = tmp.resolve("out/graph.rl");
        RunnerHarness.Outcome o = RunnerHarness.scan(repo, tmp.resolve("out"), "--graph", graph.toString());
        assertEquals(0, o.exit(), o.stderr());
    }

    @Test
    void usesThroughAnInterfaceIsPossible() {
        Asked a = ask(graph.toString(), "uses", "HTTP_OUT");
        assertEquals(0, a.exit());
        assertEquals(List.of("GET /notify"), a.endpoints());
        JsonNode answer = a.json().get("answers").get(0);
        assertEquals("POSSIBLE", answer.get("certainty").asText());
        assertEquals(3, answer.get("length").asInt());
        List<String> path = new ArrayList<>();
        answer.get("path").forEach(el -> path.add(el.has("node") ? el.get("node").get("key").asText()
                : el.get("edge").get("type").asText() + "/" + el.get("edge").get("certainty").asText()));
        assertEquals(List.of("Endpoint:GET /notify p.C.notifyAll2", "HANDLED_BY/null", "Method:p.C.notifyAll2()",
                "CALLS/POSSIBLE", "Method:p.HttpNotifier.send()", "USES/CERTAIN", "ExternalService:HTTP_OUT"), path);
        JsonNode calls = answer.get("path").get(3).get("edge");
        assertEquals("call-implementation", calls.get("rule").asText());
        assertEquals(2, calls.get("evidence").size(), "the call line and the implements line");
    }

    @Test
    void aCycleTerminates() {
        Asked a = ask(graph.toString(), "needs", "LOOP_SETTING");
        assertEquals(0, a.exit());
        assertEquals(List.of("GET /loop"), a.endpoints());
        assertEquals("CERTAIN", a.json().get("answers").get(0).get("certainty").asText());
    }

    @Test
    void depthIsCappedAt25CallsAndReported() {
        Asked near = ask(graph.toString(), "needs", "NEAR_LIMIT");
        assertEquals(List.of("GET /deep"), near.endpoints());
        assertEquals(27, near.json().get("answers").get(0).get("length").asInt(), "HANDLED_BY + 25 CALLS + NEEDS");
        Asked far = ask(graph.toString(), "needs", "TOO_DEEP");
        assertEquals(List.of(), far.endpoints());
        assertTrue(far.json().get("depthLimitReached").asBoolean());
        assertEquals("Endpoint:GET /deep p.C.deep", far.json().get("depthLimitedEndpoints").get(0).asText());
    }

    @Test
    void impactedByIsUsesOrNeeds() {
        assertEquals(ask(graph.toString(), "uses", "HTTP_OUT").json().get("answers"),
                ask(graph.toString(), "impacted-by", "HTTP_OUT").json().get("answers"));
        assertEquals(ask(graph.toString(), "needs", "LOOP_SETTING").json().get("answers"),
                ask(graph.toString(), "impacted-by", "LOOP_SETTING").json().get("answers"));
        assertTrue(ask(graph.toString(), "impacted-by", "HTTP_OUT").json().get("meaning").asText().contains("break"));
    }

    @Test
    void traceListsEverythingReachable() {
        Asked a = ask(graph.toString(), "trace", "get", "/loop");
        assertEquals(0, a.exit());
        List<String> targets = new ArrayList<>();
        a.json().get("answers").forEach(x -> targets.add(x.get("target").get("key").asText()));
        assertEquals(List.of("Method:p.C.loop()", "Method:p.Ping.ping()", "Method:p.Pong.pong()", "Setting:LOOP_SETTING"),
                targets);
    }

    @Test
    void answersAreByteIdenticalAndTheGraphIsNotWritten() throws Exception {
        byte[] before = Files.readAllBytes(graph);
        Asked a = ask(graph.toString(), "trace", "GET", "/notify");
        Asked b = ask(graph.toString(), "trace", "GET", "/notify");
        assertArrayEquals(a.stdout(), b.stdout());
        assertArrayEquals(before, Files.readAllBytes(graph));
        assertFalse(new String(a.stdout(), StandardCharsets.UTF_8).contains("\r"));
    }

    @Test
    void outputCarriesGraphCompletenessAndNoAbsolutePaths() {
        Asked a = ask(graph.toString(), "uses", "HTTP_OUT");
        assertTrue(a.json().get("graph").get("complete").asBoolean());
        assertTrue(a.json().get("graph").has("unresolvedCalls"));
        assertFalse(new String(a.stdout(), StandardCharsets.UTF_8).contains(tmp.toString()));
        assertFalse(a.json().get("truncated").asBoolean());
    }

    @Test
    void unknownTargetsGiveNoAnswers() {
        Asked a = ask(graph.toString(), "uses", "NOPE");
        assertEquals(0, a.exit());
        assertEquals(0, a.json().get("answers").size());
    }

    @Test
    void usageAndGraphErrors() throws Exception {
        assertEquals(2, ask(graph.toString(), "why", "X").exit());
        assertEquals(2, ask(graph.toString(), "uses").exit());
        assertEquals(2, ask(graph.toString(), "trace", "GET").exit());
        assertEquals(2, ask(graph.toString()).exit());
        assertEquals(3, ask(tmp.resolve("missing.rl").toString(), "uses", "X").exit());
        Path junk = Files.writeString(tmp.resolve("junk.rl"), "not a graph");
        Asked j = ask(junk.toString(), "uses", "X");
        assertEquals(3, j.exit());
        assertFalse(j.stderr().contains("not a graph\n"), "file content is never echoed");
    }
}
