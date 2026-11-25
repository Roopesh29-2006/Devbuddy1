package com.proofix.runner.angio;

import com.proofix.runner.facts.FactsWriter;
import com.proofix.runner.graph.store.GraphStore;
import com.proofix.runner.graph.store.RunQueries;
import com.proofix.runner.graph.store.RunStore;
import com.proofix.runner.graph.store.SampleGraph;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RunMapperTest {

    @TempDir
    Path tmp;

    static final Path SAMPLE = Path.of("src/test/resources/angio/sample-run");
    static final String RUN_ID = "20261124-144338-4d7902";
    /** Values the sample spans carry in attributes that must never be read. */
    static final List<String> CANARIES = List.of("SQLCANARY", "hostcanary", "UACANARY", "CMDCANARY", "USERCANARY", "select ci.");

    AngioPaths paths;
    Path graph;

    static Path copySample(Path into) throws IOException {
        Files.createDirectories(into);
        for (String f : List.of("load-summary.json", "traces.jsonl")) Files.copy(SAMPLE.resolve(f), into.resolve(f));
        return into;
    }

    @BeforeEach
    void setUp() throws Exception {
        paths = new AngioPaths(tmp.resolve("data"));
        graph = SampleGraph.write(tmp.resolve("g.rl"));
    }

    @Test
    void mapsTheSampleRunWithExactNumbers() throws Exception {
        Path run = copySample(paths.runs().resolve(RUN_ID));
        RunMapper.Mapped m = RunMapper.map(graph, run, paths);
        RunStore.RunData d = m.run();
        assertEquals(RUN_ID, d.id());
        assertEquals("measure", d.kind());
        assertEquals(4, d.tracedRequests(), "the other endpoint and the trace before the run are left out");
        assertEquals(50, d.users());
        assertEquals("2026-11-24T14:43:38Z", d.startedAt());
        assertEquals(0.04, d.endpointSelfShare());
        assertEquals(0.4, d.endpointSelfMsPerRequest());
        Map<String, RunStore.Measured> byKey = new java.util.TreeMap<>();
        d.measured().forEach(x -> byKey.put(x.methodKey(), x));
        RunStore.Measured repo = byKey.get(SampleGraph.FIND_BY_ID);
        assertEquals(5.0, repo.callsPerRequest());
        assertEquals(7.5, repo.totalMsPerRequest());
        assertEquals(1.5, repo.selfMsPerRequest());
        assertEquals(0.15, repo.selfShare());
        assertEquals(20, repo.spanCount());
        assertEquals(0.11, byKey.get(SampleGraph.SERVICE).selfShare(), "matched through code.function.name");
        assertEquals(0.04, byKey.get(SampleGraph.CONTROLLER).selfShare());
        assertEquals(List.of(new RunStore.Observed("Datastore:POSTGRESQL", 5.0, 6.0, 0.6)), d.observed());
        assertEquals(0.06, d.unmatchedShare());
        assertEquals(Map.of("INTERNAL", 0.04, "CLIENT", 0.02), d.unmatchedByKind());
        double sum = d.endpointSelfShare() + d.unmatchedShare() + d.observed().get(0).selfShare()
                + d.measured().stream().mapToDouble(RunStore.Measured::selfShare).sum();
        assertEquals(1.0, sum, 0.005);
        assertEquals(Map.of("CLIENT", 4L, "INTERNAL", 4L), m.metrics().unmatchedSpansByKind());
    }

    /** [SEC] SQL text, host names, user names and command lines in the spans reach neither the graph nor any output. */
    @Test
    void forbiddenAttributeValuesReachNeitherTheGraphNorTheOutput() throws Exception {
        Path run = copySample(paths.runs().resolve(RUN_ID));
        String traces = Files.readString(run.resolve("traces.jsonl"));
        for (String c : CANARIES) assertTrue(traces.contains(c), "the sample carries " + c);
        RunMapper.map(graph, run, paths);
        String graphBytes = new String(Files.readAllBytes(graph), StandardCharsets.ISO_8859_1);
        String answers = new String(FactsWriter.toBytesInOrder(RunQueries.hotspots(graph, "POST", "/checkout", "latest")), StandardCharsets.UTF_8)
                + new String(FactsWriter.toBytesInOrder(RunQueries.runs(graph)), StandardCharsets.UTF_8);
        assertTrue(graphBytes.contains("angio-measured") && graphBytes.contains(RUN_ID), "control: stored text is visible in the file");
        for (String c : CANARIES) {
            assertFalse(graphBytes.contains(c), "graph holds " + c);
            assertFalse(answers.contains(c), "answer holds " + c);
        }
        String dataDir = tmp.toString();
        assertFalse(answers.contains(dataDir) || answers.contains(dataDir.replace('\\', '/')), "no absolute path in answers");
        assertFalse(graphBytes.contains(dataDir), "no absolute path in the graph");
    }

    @Test
    void hotspotsSummaryComesFromTheStoredNumbers() throws Exception {
        RunMapper.map(graph, copySample(paths.runs().resolve(RUN_ID)), paths);
        String text = (String) RunQueries.hotspots(graph, "POST", "/checkout", RUN_ID).get("summary");
        assertEquals("""
                Where checkout time goes (50 users, Postgres, based on 4 sampled checkouts):
                  1. Postgres (database calls): 5 calls per checkout, 60% of the time
                  2. CartItemRepository.findById: 5 calls per checkout, 15% of the time on its own (7.5 ms per checkout including what it calls) -> H2 (possible, not seen in this run), Postgres (observed)
                  3. CheckoutService.checkout: 1 call per checkout, 11% of the time on its own (9.2 ms per checkout including what it calls)
                  4. CheckoutController.checkout: 1 call per checkout, 4% of the time on its own (9.6 ms per checkout including what it calls)
                  5. The request itself, outside every traced call: 4% of the time
                Unmatched: 6% (by span kind: INTERNAL 4%, CLIENT 2%).
                Database: the map said possibly H2 or POSTGRESQL; this run observed POSTGRESQL.""", text);
    }

    @Test
    void stepupLevelFoldersGetTheParentAndLevelName() throws Exception {
        Path level = Files.createDirectories(paths.stepups().resolve("20261124-144836-348ebd").resolve("users-050"));
        RunMapper.Located at = RunMapper.locate(level, paths);
        assertEquals("20261124-144836-348ebd-users-050", at.id());
        assertEquals("stepup-level", at.kind());
    }

    @Test
    void onlyRunFoldersInTheDataFolderAreAccepted() throws Exception {
        Path outside = copySample(tmp.resolve("elsewhere").resolve(RUN_ID));
        assertThrows(AngioException.class, () -> RunMapper.map(graph, outside, paths));
        Path badName = Files.createDirectories(paths.runs().resolve("my-run"));
        assertThrows(AngioException.class, () -> RunMapper.locate(badName, paths));
        Path deep = Files.createDirectories(paths.runs().resolve(RUN_ID).resolve(RUN_ID));
        assertThrows(AngioException.class, () -> RunMapper.locate(deep, paths));
        Path levelInRuns = Files.createDirectories(paths.runs().resolve(RUN_ID).resolve("users-050"));
        assertThrows(AngioException.class, () -> RunMapper.locate(levelInRuns, paths));
        assertThrows(AngioException.class, () -> RunMapper.locate(paths.runs().resolve("20261124-144338-aaaaaa"), paths), "missing");
    }

    @Test
    void aLinkedRunFolderIsRefused() throws Exception {
        Path real = copySample(tmp.resolve("real").resolve(RUN_ID));
        Files.createDirectories(paths.runs());
        Path link = paths.runs().resolve("20261124-144338-bbbbbb");
        try {
            Files.createSymbolicLink(link, real);
        } catch (IOException | UnsupportedOperationException e) {
            Assumptions.abort("symbolic links are not available here");
        }
        assertThrows(AngioException.class, () -> RunMapper.locate(link, paths));
    }

    @Test
    void aRunWithoutTracedRequestsIsNotMapped() throws Exception {
        Path run = copySample(paths.runs().resolve(RUN_ID));
        Files.writeString(run.resolve("traces.jsonl"), "");
        byte[] before = Files.readAllBytes(graph);
        AngioException e = assertThrows(AngioException.class, () -> RunMapper.map(graph, run, paths));
        assertTrue(e.getMessage().contains("no traced requests"), e.getMessage());
        org.junit.jupiter.api.Assertions.assertArrayEquals(before, Files.readAllBytes(graph));
    }

    @Test
    void anUnknownEndpointIsRefused() throws Exception {
        Path run = copySample(paths.runs().resolve(RUN_ID));
        Files.writeString(run.resolve("load-summary.json"), Files.readString(run.resolve("load-summary.json"))
                .replace("POST /checkout", "GET /nope"));
        assertThrows(com.proofix.runner.graph.store.DyeAim.AimException.class, () -> RunMapper.map(graph, run, paths));
        assertThrows(GraphStore.GraphStoreException.class, () -> RunMapper.map(tmp.resolve("none.rl"), run, paths));
    }

    @Test
    void poolSpansMapToTheConnectionPoolAndSharesStillSumToHundred() throws Exception {
        Path g = SampleGraph.write(tmp.resolve("pool.rl"), true);
        Path run = Files.createDirectories(paths.runs().resolve(RUN_ID));
        for (String f : List.of("load-summary.json", "traces.jsonl")) {
            Files.copy(Path.of("src/test/resources/angio/sample-run-pool").resolve(f), run.resolve(f));
        }
        RunStore.RunData d = RunMapper.map(g, run, paths).run();
        assertEquals(List.of(new RunStore.Pooled(SampleGraph.POOL, 1.0, 0.15, 0.15, 0.015, 4)), d.pooled());
        assertEquals(50L, d.poolSize());
        assertEquals("start-script override", d.poolSizeSource());
        assertEquals(0.1, d.sampleRatio());
        RunStore.Measured controller = d.measured().stream().filter(x -> x.methodKey().equals(SampleGraph.CONTROLLER)).findFirst().orElseThrow();
        assertEquals(0.25, controller.selfMsPerRequest(), "the wait moved out of the controller's own time");
        double sum = d.endpointSelfShare() + d.unmatchedShare() + d.observed().get(0).selfShare() + d.pooled().get(0).selfShare()
                + d.measured().stream().mapToDouble(RunStore.Measured::selfShare).sum();
        assertEquals(1.0, sum, 0.005);
    }

    @Test
    void poolSpansOnAGraphWithoutAPoolNodeAreUnmatchedNotLost() throws Exception {
        Path run = Files.createDirectories(paths.runs().resolve(RUN_ID));
        for (String f : List.of("load-summary.json", "traces.jsonl")) {
            Files.copy(Path.of("src/test/resources/angio/sample-run-pool").resolve(f), run.resolve(f));
        }
        RunStore.RunData d = RunMapper.map(graph, run, paths).run();
        assertEquals(List.of(), d.pooled());
        assertEquals(0.055, d.unmatchedByKind().get("INTERNAL"), 1e-9, "helper 4% + getConnection 1.5%");
    }

    @Test
    void anOldRunOnAPoolGraphHasNoPoolLineAndAnUnknownPoolSize() throws Exception {
        Path g = SampleGraph.write(tmp.resolve("pool.rl"), true);
        RunMapper.map(g, copySample(paths.runs().resolve(RUN_ID)), paths);
        Map<String, Object> hot = RunQueries.hotspots(g, "POST", "/checkout", RUN_ID);
        assertFalse(((String) hot.get("summary")).contains("Waiting for a database connection"));
        assertEquals("unknown", ((Map<?, ?>) hot.get("run")).get("poolSizeSource"));
    }
}
