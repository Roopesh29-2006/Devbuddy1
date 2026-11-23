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
                && summary.matches(".*Each checkout made 2 database calls \\(counted on \\d+ sampled requests\\)\\."), summary);
        assertEquals(0.02, j.get("trace").get("sampleRatio").asDouble());
        assertEquals(summary, j.get("summary").asText());
    }
}
