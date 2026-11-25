package com.proofix.runner.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.proofix.runner.angio.AngioPaths;
import com.proofix.runner.angio.RunMapper;
import com.proofix.runner.graph.store.SampleGraph;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code ask <g> runs} and {@code ask <g> hotspots} on the committed sample run. */
class AskRunsTest {

    @TempDir
    Path tmp;

    Path graph;
    AngioPaths paths;
    final ByteArrayOutputStream out = new ByteArrayOutputStream();
    final ByteArrayOutputStream err = new ByteArrayOutputStream();

    static final String RUN = "20261124-144338-4d7902";
    static final String EARLIER = "20261124-090000-0a0a0a";

    @BeforeEach
    void setUp() throws Exception {
        graph = SampleGraph.write(tmp.resolve("g.rl"));
        paths = new AngioPaths(tmp.resolve("data"));
    }

    Path sample(String id, String startedAt) throws Exception {
        Path dir = Files.createDirectories(paths.runs().resolve(id));
        Path src = Path.of("src/test/resources/angio/sample-run");
        Files.copy(src.resolve("traces.jsonl"), dir.resolve("traces.jsonl"));
        Files.writeString(dir.resolve("load-summary.json"), Files.readString(src.resolve("load-summary.json"))
                .replace("2026-11-24T14:43:38Z", startedAt));
        return dir;
    }

    int ask(String... args) {
        out.reset();
        err.reset();
        String[] full = new String[args.length + 2];
        full[0] = "ask";
        full[1] = graph.toString();
        System.arraycopy(args, 0, full, 2, args.length);
        return AskCommand.run(full, new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    JsonNode json() throws Exception {
        return new ObjectMapper().readTree(out.toString(StandardCharsets.UTF_8));
    }

    String text() {
        return err.toString(StandardCharsets.UTF_8).strip();
    }

    @Test
    void runsListsEveryMappedRun() throws Exception {
        assertEquals(Cli.OK, ask("runs"));
        assertEquals(0, json().get("runs").size(), "a graph without runs answers with an empty list");
        assertEquals("No measured runs on this graph yet (angio measure, then angio map).", text());

        RunMapper.map(graph, sample(RUN, "2026-11-24T14:43:38Z"), paths);
        RunMapper.map(graph, sample(EARLIER, "2026-11-24T14:43:37Z"), paths);
        assertEquals(Cli.OK, ask("runs"));
        JsonNode runs = json().get("runs");
        assertEquals(2, runs.size());
        assertEquals(EARLIER, runs.get(0).get("id").asText(), "oldest first");
        JsonNode r = runs.get(1);
        assertEquals(RUN, r.get("id").asText());
        assertEquals("measure", r.get("kind").asText());
        assertEquals("POST /checkout", r.get("endpoint").asText());
        assertEquals(50, r.get("users").asInt());
        assertEquals(12.5, r.get("avgMs").asDouble());
        assertEquals(21.25, r.get("p95Ms").asDouble());
        assertEquals(4, r.get("tracedRequests").asInt());
        assertEquals("2 measured runs:\n"
                + "  " + EARLIER + "  measure  POST /checkout  50 users, avg 13 ms, slowest 5% 21 ms, 4 sampled requests\n"
                + "  " + RUN + "  measure  POST /checkout  50 users, avg 13 ms, slowest 5% 21 ms, 4 sampled requests", text());
        assertEquals(json().get("summary").asText(), text());
        assertEquals(Cli.USAGE_ERROR, ask("runs", "extra"));
    }

    @Test
    void hotspotsGivesJsonAndPlainEnglish() throws Exception {
        assertEquals(Cli.OK, ask("hotspots", "POST", "/checkout"));
        assertTrue(json().get("run").isNull());
        assertEquals("No measured runs for POST /checkout yet (angio measure, then angio map).", text());

        RunMapper.map(graph, sample(RUN, "2026-11-24T14:43:38Z"), paths);
        RunMapper.map(graph, sample(EARLIER, "2026-11-24T14:43:37Z"), paths);
        assertEquals(Cli.OK, ask("hotspots", "post", "/checkout"));
        JsonNode j = json();
        assertEquals(RUN, j.get("run").get("id").asText(), "latest by start time, not by id");
        assertEquals(0.06, j.get("run").get("unmatchedShare").asDouble());
        assertEquals(0.04, j.get("run").get("unmatchedByKind").get("INTERNAL").asDouble());
        assertEquals(0.04, j.get("endpointSelf").get("selfShare").asDouble());
        JsonNode first = j.get("hotspots").get(0);
        assertEquals("Datastore:POSTGRESQL", first.get("key").asText());
        assertEquals(0.6, first.get("selfShare").asDouble());
        JsonNode repo = j.get("hotspots").get(1);
        assertEquals(SampleGraph.FIND_BY_ID, repo.get("key").asText());
        assertEquals(5.0, repo.get("callsPerRequest").asDouble());
        assertEquals(7.5, repo.get("totalMsPerRequest").asDouble());
        assertEquals("exact", repo.get("match").asText());
        assertEquals("[{\"kind\":\"H2\",\"observedInRun\":false},{\"kind\":\"POSTGRESQL\",\"observedInRun\":true}]", repo.get("uses").toString());
        assertEquals("[{\"kind\":\"H2\",\"certainty\":\"POSSIBLE\"},{\"kind\":\"POSTGRESQL\",\"certainty\":\"POSSIBLE\"}]",
                j.get("mapDatastores").toString());
        assertEquals(List.of("POSTGRESQL"), List.of(j.get("observedDatastores").get(0).asText()));
        String t = text();
        assertEquals(j.get("summary").asText(), t);
        assertTrue(t.startsWith("Where checkout time goes (50 users, Postgres, based on 4 sampled checkouts):\n"
                + "  1. Postgres (database calls): 5 calls per checkout, 60% of the time\n"), t);
        assertTrue(t.endsWith("Unmatched: 6% (by span kind: INTERNAL 4%, CLIENT 2%).\n"
                + "Database: the map said possibly H2 or POSTGRESQL; this run observed POSTGRESQL."), t);

        assertEquals(Cli.OK, ask("hotspots", "POST", "/checkout", "--run", EARLIER));
        assertEquals(EARLIER, json().get("run").get("id").asText());
        assertEquals(Cli.OK, ask("hotspots", "POST", "/checkout", "--run", "latest"));
        assertEquals(RUN, json().get("run").get("id").asText());
    }

    @Test
    void hotspotsUsageErrors() throws Exception {
        assertEquals(Cli.USAGE_ERROR, ask("hotspots", "POST"));
        assertEquals(Cli.USAGE_ERROR, ask("hotspots", "POST", "checkout"));
        assertEquals(Cli.USAGE_ERROR, ask("hotspots", "POST", "/checkout", "--run"));
        assertEquals(Cli.USAGE_ERROR, ask("hotspots", "POST", "/checkout", "--run", "nope"), "unknown run");
        assertEquals(Cli.USAGE_ERROR, ask("hotspots", "GET", "/nope"), "unknown endpoint");
        graph = tmp.resolve("none.rl");
        assertEquals(AskCommand.GRAPH_UNREADABLE, ask("runs"));
    }

    @Test
    void hotspotsShowsThePoolLineFromStoredNumbers() throws Exception {
        graph = SampleGraph.write(tmp.resolve("pool.rl"), true);
        Path dir = Files.createDirectories(paths.runs().resolve(RUN));
        for (String f : List.of("load-summary.json", "traces.jsonl")) {
            Files.copy(Path.of("src/test/resources/angio/sample-run-pool").resolve(f), dir.resolve(f));
        }
        RunMapper.map(graph, dir, paths);
        assertEquals(Cli.OK, ask("hotspots", "POST", "/checkout"));
        JsonNode pool = null;
        for (JsonNode h : json().get("hotspots")) if (h.get("label").asText().equals("ConnectionPool")) pool = h;
        assertEquals("ConnectionPool:HikariCP", pool.get("key").asText());
        assertEquals(0.015, pool.get("selfShare").asDouble());
        assertEquals(10, pool.get("maxSize").asInt());
        assertEquals(50, json().get("run").get("poolSize").asInt());
        assertTrue(text().contains("Waiting for a database connection (pool of 50 in this run, set at start; the code's config: 10, default):"
                + " 2% of the time (1 wait per checkout, 0.2 ms per checkout)\n"), text());
        assertEquals(Cli.OK, ask("runs"));
        assertTrue(text().endsWith("4 sampled requests, pool 50 (set at start)"), text());
    }
}
