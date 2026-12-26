package com.proofix.runner.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.proofix.runner.angio.AngioPaths;
import com.proofix.runner.facts.model.FactEvidence;
import com.proofix.runner.graph.Certainty;
import com.proofix.runner.graph.GraphModel;
import com.proofix.runner.graph.GraphModel.Edge;
import com.proofix.runner.graph.GraphModel.Node;
import com.proofix.runner.graph.store.GraphStore;
import com.proofix.runner.graph.store.RunQueries;
import com.proofix.runner.graph.store.SampleGraph;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AngioCliTest {

    @TempDir
    Path tmp;

    private Path graph;
    private AngioPaths paths;
    private HttpServer server;
    private String base;
    private final AtomicInteger hits = new AtomicInteger();
    /** False: the stand-in agent writes no traces (a level with nothing to map). */
    private volatile boolean writeTraces = true;
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    private static FactEvidence ev() {
        return new FactEvidence("r", "X.java", 1, "abc", "sha");
    }

    private static Node method(String cls, String name) {
        Map<String, Object> p = new HashMap<>();
        String fqn = cls + "." + name + "()";
        p.put("fqn", fqn);
        p.put("name", name);
        p.put("class", cls);
        p.put("file", "X.java");
        p.put("line", 1);
        return new Node(GraphModel.methodKey(fqn), GraphModel.METHOD, p, "method-declaration", List.of(ev()));
    }

    @BeforeEach
    void setUp() throws Exception {
        Map<String, Object> ep = new HashMap<>();
        ep.put("method", "POST");
        ep.put("path", "/checkout");
        ep.put("handler", "shop.C.checkout");
        ep.put("status", "KNOWN");
        Node handler = method("shop.C", "checkout");
        Node repo = method("shop.Repo", "findById");
        Node e = new Node("Endpoint:POST /checkout", GraphModel.ENDPOINT, ep, "endpoint-fact", List.of(ev()));
        graph = tmp.resolve("g.rl");
        GraphStore.write(new GraphModel(List.of(handler, repo, e), List.of(
                new Edge("HANDLED_BY", e.key(), handler.key(), null, "handler-mapping", List.of(ev())),
                new Edge("CALLS", handler.key(), repo.key(), Certainty.CERTAIN, "call", List.of(ev()))),
                0, true, List.of()), graph);
        paths = new AngioPaths(tmp.resolve("data"));

        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/checkout", ex -> {
            ex.getRequestBody().readAllBytes();
            int n = hits.incrementAndGet();
            appendTrace(n);
            ex.sendResponseHeaders(200, -1);
            ex.close();
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    /** Stands in for the agent: one SERVER span and two DB spans per request, appended as one line. */
    private synchronized void appendTrace(int n) {
        if (!writeTraces) return;
        long now = System.currentTimeMillis() * 1_000_000L;
        String trace = String.format("%032x", n);
        String db = "{\"traceId\":\"" + trace + "\",\"kind\":3,\"attributes\":[{\"key\":\"db.system\",\"value\":{\"stringValue\":\"h2\"}}]}";
        String srv = "{\"traceId\":\"" + trace + "\",\"kind\":2,\"startTimeUnixNano\":\"" + now + "\",\"endTimeUnixNano\":\""
                + (now + 1000) + "\",\"attributes\":[{\"key\":\"http.request.method\",\"value\":{\"stringValue\":\"POST\"}},"
                + "{\"key\":\"http.route\",\"value\":{\"stringValue\":\"/checkout\"}}]}";
        String line = "{\"resourceSpans\":[{\"scopeSpans\":[{\"spans\":[" + db + "," + db + "," + srv + "]}]}]}\n";
        try {
            Files.createDirectories(paths.live());
            Files.writeString(paths.liveTraces(), line, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private int run(String... args) {
        return AngioCommand.run(args, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8), paths);
    }

    private String stderr() {
        return err.toString(StandardCharsets.UTF_8);
    }

    @Test
    void usageErrors() {
        assertEquals(Cli.USAGE_ERROR, run("angio"));
        assertEquals(Cli.USAGE_ERROR, run("angio", "bogus"));
        assertEquals(Cli.USAGE_ERROR, run("angio", "aim", "--graph", graph.toString()));
        assertEquals(Cli.USAGE_ERROR, run("angio", "aim", "--graph", graph.toString(), "--endpoint", "checkout"));
        assertEquals(Cli.USAGE_ERROR, run("angio", "aim", "--graph", graph.toString(), "--endpoint", "POST /checkout", "--x", "1"));
        assertEquals(Cli.USAGE_ERROR, run("angio", "measure", "--graph", graph.toString(), "--endpoint", "POST /checkout",
                "--base-url", base, "--users", "2", "--duration", "soon"));
        assertEquals(Cli.USAGE_ERROR, run("angio", "measure", "--graph", graph.toString(), "--endpoint", "POST /checkout",
                "--base-url", base, "--duration", "1s"));
        assertEquals(0, hits.get());
    }

    @Test
    void refusalsSendNothing() {
        assertEquals(AngioCommand.REFUSED, run("angio", "measure", "--graph", graph.toString(), "--endpoint", "POST /checkout",
                "--base-url", "http://example.com", "--users", "1", "--duration", "1s"));
        assertTrue(stderr().contains("refused: load is only sent to this machine"), stderr());
        assertEquals(AngioCommand.REFUSED, run("angio", "measure", "--graph", graph.toString(), "--endpoint", "POST /checkout",
                "--base-url", base, "--users", "201", "--duration", "1s"));
        assertEquals(AngioCommand.REFUSED, run("angio", "measure", "--graph", graph.toString(), "--endpoint", "GET /nope",
                "--base-url", base, "--users", "1", "--duration", "1s"));
        assertEquals(AngioCommand.REFUSED, run("angio", "measure", "--graph", graph.toString(), "--endpoint", "GET /o/{id}",
                "--base-url", base, "--users", "1", "--duration", "1s"));
        assertEquals(AngioCommand.GRAPH_UNREADABLE, run("angio", "measure", "--graph", tmp.resolve("none.rl").toString(),
                "--endpoint", "POST /checkout", "--base-url", base, "--users", "1", "--duration", "1s"));
        assertEquals(0, hits.get());
        assertFalse(Files.exists(paths.runs()), "no run folder for a refused run");
    }

    @Test
    void aimWritesTheAgentConfigIntoTheDataFolder() throws Exception {
        assertEquals(Cli.OK, run("angio", "aim", "--graph", graph.toString(), "--endpoint", "post /checkout"));
        assertEquals("shop.C[checkout];shop.Repo[findById]", out.toString(StandardCharsets.UTF_8).trim());
        String yaml = Files.readString(paths.agentConfig());
        assertTrue(yaml.contains("otlp_file/development") && yaml.contains("- class: shop.Repo"), yaml);
        assertEquals("shop.C[checkout];shop.Repo[findById]\n", Files.readString(paths.live().resolve("include.txt")));
    }

    @Test
    void verifyAgentRefusesAMissingOrWrongJar() throws Exception {
        assertEquals(AngioCommand.REFUSED, run("angio", "verify-agent"));
        Path fake = Files.writeString(tmp.resolve("agent.jar"), "not the agent");
        assertEquals(AngioCommand.REFUSED, run("angio", "verify-agent", fake.toString()));
        assertTrue(stderr().contains("refused: agent jar has the wrong size"), stderr());
    }

    @Test
    void measureSavesARunFolderWithOnlyTheNewTraceLines() throws Exception {
        Files.createDirectories(paths.live());
        Files.writeString(paths.liveTraces(), "{\"old\":\"line from before the run\"}\n");
        Path bodyFile = Files.writeString(tmp.resolve("body.json"), "{\"cartId\":1}");
        int code = run("angio", "measure", "--graph", graph.toString(), "--endpoint", "POST /checkout", "--base-url", base,
                "--users", "3", "--duration", "500ms", "--body-file", bodyFile.toString());
        assertEquals(Cli.OK, code, stderr());

        List<Path> runs;
        try (Stream<Path> s = Files.list(paths.runs())) {
            runs = s.toList();
        }
        assertEquals(1, runs.size());
        assertTrue(runs.get(0).getFileName().toString().matches("\\d{8}-\\d{6}-[0-9a-f]{6}"), runs.get(0).toString());
        String traces = Files.readString(runs.get(0).resolve("traces.jsonl"));
        assertFalse(traces.contains("line from before the run"));
        JsonNode j = new ObjectMapper().readTree(runs.get(0).resolve("load-summary.json").toFile());
        long requests = j.get("requests").asLong();
        assertEquals(hits.get(), requests);
        assertTrue(requests > 0);
        assertEquals(0, j.get("errors").asLong());
        assertEquals(requests, j.get("trace").get("tracedRequests").asLong());
        assertEquals(2.0, j.get("trace").get("dbCallsPerRequest").get("avg").asDouble());
        assertEquals("POST /checkout", j.get("endpoint").asText());
        String summary = out.toString(StandardCharsets.UTF_8).trim();
        assertTrue(summary.startsWith("Sent 3 virtual users to checkout for 500 ms.")
                && summary.matches(".*Each checkout made 2 database calls \\(counted on \\d+ sampled requests, 2% of requests traced\\)\\."), summary);
        assertEquals(0.02, j.get("trace").get("sampleRatio").asDouble());
        assertEquals(summary, j.get("summary").asText());
    }

    // --- stepup -----------------------------------------------------------------------------

    private int stepup(String... extra) {
        String[] head = {"angio", "stepup", "--graph", graph.toString(), "--endpoint", "POST /checkout", "--base-url", base};
        String[] all = new String[head.length + extra.length];
        System.arraycopy(head, 0, all, 0, head.length);
        System.arraycopy(extra, 0, all, head.length, extra.length);
        return run(all);
    }

    @Test
    void stepupUsageErrorsSendNothing() {
        assertEquals(Cli.USAGE_ERROR, stepup("--duration", "1s"));
        assertEquals(Cli.USAGE_ERROR, stepup("--levels", "10,25"));
        assertEquals(Cli.USAGE_ERROR, stepup("--levels", "10,many", "--duration", "1s"));
        assertEquals(Cli.USAGE_ERROR, stepup("--levels", "10,,25", "--duration", "1s"));
        assertEquals(Cli.USAGE_ERROR, stepup("--levels", "-5", "--duration", "1s"));
        assertEquals(Cli.USAGE_ERROR, stepup("--levels", "10", "--duration", "1s", "--warmup", "later"));
        assertEquals(Cli.USAGE_ERROR, stepup("--levels", "10", "--duration", "1s", "--users", "10"));
        assertEquals(Cli.USAGE_ERROR, stepup("--levels", "10", "--duration", "1s", "--body", "{}", "--body-file", "b.json"));
        assertTrue(stderr().contains("angio stepup --graph"), stderr());
        assertEquals(0, hits.get());
        assertFalse(Files.exists(paths.stepups()));
    }

    @Test
    void stepupRefusesLevelsOutsideTheCapsBeforeSendingAnything() {
        assertEquals(AngioCommand.REFUSED, stepup("--levels", "25,10", "--duration", "1s"));
        assertTrue(stderr().contains("levels must go up"), stderr());
        assertEquals(AngioCommand.REFUSED, stepup("--levels", "0,10", "--duration", "1s"));
        assertEquals(AngioCommand.REFUSED, stepup("--levels", "10,201", "--duration", "1s"));
        assertEquals(AngioCommand.REFUSED, stepup("--levels", "1,2,3,4,5,6,7,8,9,10,11", "--duration", "1s"));
        assertEquals(AngioCommand.REFUSED, stepup("--levels", "10", "--duration", "6m"));
        assertEquals(AngioCommand.REFUSED, stepup("--levels", "10", "--duration", "1s", "--warmup", "6m"));
        assertEquals(AngioCommand.REFUSED, stepup("--levels", "10,20,30,40,50,60,70", "--duration", "5m", "--warmup", "0s"));
        assertTrue(stderr().contains("at most 30 minutes"), stderr());
        assertEquals(AngioCommand.REFUSED, stepup("--levels", "10", "--duration", "2s", "--ramp-up", "3s"));
        assertEquals(AngioCommand.REFUSED, run("angio", "stepup", "--graph", graph.toString(), "--endpoint", "POST /checkout",
                "--base-url", "http://example.com", "--levels", "1", "--duration", "1s"));
        assertEquals(AngioCommand.REFUSED, run("angio", "stepup", "--graph", graph.toString(), "--endpoint", "GET /nope",
                "--base-url", base, "--levels", "1", "--duration", "1s"));
        assertEquals(0, hits.get());
        assertFalse(Files.exists(paths.stepups()), "no folder for a refused step-up");
    }

    @Test
    void stepupSavesOneFolderPerLevelAndASummary() throws Exception {
        int code = stepup("--levels", "1,3", "--duration", "400ms", "--warmup", "200ms", "--body", "{\"cartId\":1}");
        assertEquals(Cli.OK, code, stderr());

        List<Path> parents;
        try (Stream<Path> s = Files.list(paths.stepups())) {
            parents = s.toList();
        }
        assertEquals(1, parents.size());
        Path parent = parents.get(0);
        assertTrue(parent.getFileName().toString().matches("\\d{8}-\\d{6}-[0-9a-f]{6}"), parent.toString());
        List<String> names;
        try (Stream<Path> s = Files.list(parent)) {
            names = s.map(x -> x.getFileName().toString()).sorted().toList();
        }
        assertEquals(List.of("stepup-summary.json", "users-001", "users-003"), names);
        for (String level : List.of("users-001", "users-003")) {
            assertTrue(Files.isRegularFile(parent.resolve(level).resolve("load-summary.json")), level);
            assertTrue(Files.isRegularFile(parent.resolve(level).resolve("traces.jsonl")), level);
        }
        assertFalse(Files.exists(paths.runs()), "a step-up does not write measure run folders");

        ObjectMapper om = new ObjectMapper();
        JsonNode j = om.readTree(parent.resolve("stepup-summary.json").toFile());
        assertEquals("POST /checkout", j.get("endpoint").asText());
        assertEquals(2, j.get("levels").size());
        assertEquals(1, j.get("levels").get(0).get("users").asInt());
        assertEquals("users-003", j.get("levels").get(1).get("folder").asText());
        long levelRequests = 0;
        for (JsonNode l : j.get("levels")) levelRequests += l.get("requests").asLong();
        long warm = j.get("warmup").get("requests").asLong();
        assertTrue(warm > 0, "the warm-up ran");
        assertEquals(hits.get(), warm + levelRequests, "every request is either warm-up or a level");
        JsonNode one = om.readTree(parent.resolve("users-003").resolve("load-summary.json").toFile());
        assertEquals(j.get("levels").get(1).get("requests").asLong(), one.get("requests").asLong());
        assertEquals(3, one.get("users").asInt());
        assertEquals("off off", j.get("fullSpeed").asText() + " " + one.get("fullSpeed").asText(), "the runner alone never asks Windows for full speed");

        String text = out.toString(StandardCharsets.UTF_8).trim();
        assertTrue(text.startsWith("Step-up test on checkout (400 ms per level):\n  1 user: avg "), text);
        assertTrue(text.contains("\n  3 users: avg "), text);
        assertTrue(text.endsWith("Each checkout made 2 database calls."), text);
        assertEquals(text, j.get("summary").asText().trim());
    }

    @Test
    void stepupWithoutWarmupSendsOnlyTheLevels() throws Exception {
        assertEquals(Cli.OK, stepup("--levels", "2", "--duration", "300ms", "--warmup", "0s"), stderr());
        Path parent;
        try (Stream<Path> s = Files.list(paths.stepups())) {
            parent = s.findFirst().orElseThrow();
        }
        JsonNode j = new ObjectMapper().readTree(parent.resolve("stepup-summary.json").toFile());
        assertEquals(0, j.get("warmup").get("requests").asLong());
        assertEquals(hits.get(), j.get("levels").get(0).get("requests").asLong());
    }

    @Test
    void mapPrintsWhereTheTimeWentAndRefusesFoldersOutsideTheDataFolder() throws Exception {
        Path g = SampleGraph.write(tmp.resolve("sample.rl"));
        Path run = Files.createDirectories(paths.runs().resolve("20261124-144338-4d7902"));
        for (String f : List.of("load-summary.json", "traces.jsonl")) {
            Files.copy(Path.of("src/test/resources/angio/sample-run").resolve(f), run.resolve(f));
        }
        assertEquals(Cli.USAGE_ERROR, run("angio", "map", "--graph", g.toString()));
        assertEquals(Cli.USAGE_ERROR, run("angio", "map", "--graph", g.toString(), "--run", run.toString(), "--x", "1"));
        assertEquals(AngioCommand.REFUSED, run("angio", "map", "--graph", g.toString(), "--run", tmp.toString()));
        assertEquals(AngioCommand.GRAPH_UNREADABLE, run("angio", "map", "--graph", tmp.resolve("none.rl").toString(), "--run", run.toString()));
        out.reset();
        err.reset();
        assertEquals(Cli.OK, run("angio", "map", "--graph", g.toString(), "--run", run.toString()), stderr());
        String text = out.toString(StandardCharsets.UTF_8);
        assertTrue(text.startsWith("Where checkout time goes (50 users, Postgres, based on 4 sampled checkouts):"), text);
        assertTrue(text.contains("Unmatched: 6% (by span kind: INTERNAL 4%, CLIENT 2%)."), text);
        assertTrue(stderr().contains("map: run 20261124-144338-4d7902 (measure) on POST /checkout: 3 method(s), 1 datastore(s) measured;"
                + " unmatched spans by kind: CLIENT 4, INTERNAL 4"), stderr());
        assertFalse(text.contains("SQLCANARY") || stderr().contains("SQLCANARY"));
    }

    @Test
    void stepupMapsEveryLevelOntoTheGraph() throws Exception {
        assertEquals(Cli.OK, stepup("--levels", "1,3", "--duration", "300ms", "--warmup", "0s"), stderr());
        Path parent;
        try (Stream<Path> s = Files.list(paths.stepups())) {
            parent = s.findFirst().orElseThrow();
        }
        String id = parent.getFileName().toString();
        JsonNode j = new ObjectMapper().readTree(parent.resolve("stepup-summary.json").toFile());
        for (JsonNode l : j.get("levels")) {
            assertTrue(l.get("mapped").asBoolean(), l.toString());
            assertTrue(l.get("mapReason").isNull(), l.toString());
        }
        assertTrue(stderr().contains("stepup: users-001 mapped onto the graph"), stderr());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> runs = (List<Map<String, Object>>) RunQueries.runs(graph).get("runs");
        assertEquals(List.of(id + "-users-001", id + "-users-003"), runs.stream().map(r -> r.get("id")).sorted().toList());
        for (Map<String, Object> r : runs) {
            assertEquals("stepup-level", r.get("kind"));
            assertEquals("POST /checkout", r.get("endpoint"));
        }
        assertEquals(List.of(1L, 3L), runs.stream().map(r -> (Long) r.get("users")).sorted().toList());
    }

    @Test
    void aLevelThatCannotBeMappedStillCompletesTheStepup() throws Exception {
        writeTraces = false;
        byte[] before = Files.readAllBytes(graph);
        assertEquals(Cli.OK, stepup("--levels", "2", "--duration", "300ms", "--warmup", "0s"), stderr());
        Path parent;
        try (Stream<Path> s = Files.list(paths.stepups())) {
            parent = s.findFirst().orElseThrow();
        }
        JsonNode level = new ObjectMapper().readTree(parent.resolve("stepup-summary.json").toFile()).get("levels").get(0);
        assertFalse(level.get("mapped").asBoolean());
        assertEquals("the level has no traced requests", level.get("mapReason").asText());
        assertTrue(stderr().contains("stepup: users-002 not mapped: the level has no traced requests"), stderr());
        org.junit.jupiter.api.Assertions.assertArrayEquals(before, Files.readAllBytes(graph), "the graph is untouched");
    }

    @Test
    void aimSampleIsWrittenAndMeasureReadsItBack() throws Exception {
        assertEquals(Cli.USAGE_ERROR, run("angio", "aim", "--graph", graph.toString(), "--endpoint", "POST /checkout", "--sample", "ten"));
        assertEquals(AngioCommand.REFUSED, run("angio", "aim", "--graph", graph.toString(), "--endpoint", "POST /checkout", "--sample", "2"));
        assertEquals(AngioCommand.REFUSED, run("angio", "aim", "--graph", graph.toString(), "--endpoint", "POST /checkout", "--sample", "0.0001"));
        assertEquals(Cli.OK, run("angio", "aim", "--graph", graph.toString(), "--endpoint", "POST /checkout", "--sample", "0.1"), stderr());
        assertTrue(Files.readString(paths.agentConfig()).contains("ratio: 0.1\n"));
        assertEquals("{\"schemaVersion\":1,\"sampleRatio\":0.1}\n", Files.readString(paths.live().resolve("agent-settings.json")));
        assertTrue(stderr().contains("aim: sample ratio 0.1 (10% of requests traced)"), stderr());

        assertEquals(Cli.OK, run("angio", "measure", "--graph", graph.toString(), "--endpoint", "POST /checkout", "--base-url", base,
                "--users", "1", "--duration", "300ms"), stderr());
        JsonNode s = onlyRun();
        assertEquals(0.1, s.get("trace").get("sampleRatio").asDouble());
        assertEquals("aim", s.get("trace").get("sampleRatioSource").asText());
        assertEquals("unknown", s.get("app").get("poolSizeSource").asText());
        assertTrue(s.get("app").get("poolSize").isNull());
        assertTrue(s.get("summary").asText().contains("10% of requests traced"), s.get("summary").asText());
    }

    @Test
    void theStartScriptsMetadataWinsAndStatesThePoolSize() throws Exception {
        Files.createDirectories(paths.live());
        Files.writeString(paths.live().resolve("agent-settings.json"), "{\"schemaVersion\":1,\"sampleRatio\":0.2}");
        Files.writeString(paths.live().resolve("app-start.json"),
                "\uFEFF{\"db\":\"postgres\",\"sampleRatio\":0.1,\"poolSizeOverride\":50,\"poolEnvOverride\":false}");
        assertEquals(Cli.OK, run("angio", "measure", "--graph", graph.toString(), "--endpoint", "POST /checkout", "--base-url", base,
                "--users", "1", "--duration", "300ms"), stderr());
        JsonNode s = onlyRun();
        assertEquals(0.1, s.get("trace").get("sampleRatio").asDouble());
        assertEquals("start-script", s.get("trace").get("sampleRatioSource").asText());
        assertEquals(50, s.get("app").get("poolSize").asInt());
        assertEquals("start-script override", s.get("app").get("poolSizeSource").asText());
        assertEquals("postgres", s.get("app").get("db").asText());
        assertTrue(stderr().contains("measure: warning: the app was started with sample ratio 0.1 but aim has since written 0.2"), stderr());
    }

    private JsonNode onlyRun() throws Exception {
        Path run;
        try (Stream<Path> st = Files.list(paths.runs())) {
            run = st.findFirst().orElseThrow();
        }
        return new ObjectMapper().readTree(run.resolve("load-summary.json").toFile());
    }
}
