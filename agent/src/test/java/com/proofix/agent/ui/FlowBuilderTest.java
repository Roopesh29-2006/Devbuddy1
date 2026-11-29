package com.proofix.agent.ui;

import com.proofix.agent.TestMap;
import com.proofix.runner.graph.store.GraphQueries;
import com.proofix.runner.graph.store.RunQueries;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The flow event of a level: nodes, edges, calls per request, shares, colour bands, the caps and the dot scale. */
class FlowBuilderTest {

    @TempDir
    Path tmp;

    static Map<?, ?> nodeOf(Map<String, Object> flow, String id) {
        for (Object o : (List<?>) flow.get("nodes")) if (id.equals(((Map<?, ?>) o).get("id"))) return (Map<?, ?>) o;
        return null;
    }

    static Map<String, Object> e(String from, Object calls) {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("from", from);
        if (calls != null) m.put("callsPerRequest", calls);
        return m;
    }

    @Test
    void theHeaviestEdgeIsTheOneWithTheMostCallsPerRequestAboveOne() {
        List<Map<String, Object>> edges = List.of(e("a", 1.0), e("b", 50.0), e("c", null), e("d", 50.0), e("f", 12.0));
        FlowBuilder.markHeaviest(edges);
        assertEquals(List.of("b"), edges.stream().filter(x -> Boolean.TRUE.equals(x.get("heaviest"))).map(x -> x.get("from")).toList(),
                "the first of equals");
        List<Map<String, Object>> once = List.of(e("a", 1.0), e("b", 1.0), e("c", null));
        FlowBuilder.markHeaviest(once);
        assertTrue(once.stream().noneMatch(x -> x.containsKey("heaviest")), "one call per request is nobody's heaviest");
    }

    static List<String> edges(Map<String, Object> flow) {
        List<String> out = new ArrayList<>();
        for (Object o : (List<?>) flow.get("edges")) {
            Map<?, ?> e = (Map<?, ?>) o;
            out.add(e.get("from") + " -> " + e.get("to") + (e.get("callsPerRequest") == null ? "" : " x" + e.get("callsPerRequest")));
        }
        return out;
    }

    @Test
    void aMeasuredLevelFromTheRunAndTheMap() throws Exception {
        Path graph = TestMap.write(tmp.resolve("map.rl"));
        String run = "20261128-120000-aaaaaa-users-050";
        TestMap.addRun(graph, TestMap.freshLevel(run, 50));
        Map<String, Object> hot = RunQueries.hotspots(graph, "POST", "/checkout", run);
        Map<String, Object> trace = GraphQueries.ask(graph, "trace", List.of("POST", "/checkout"));
        Map<String, Object> f = FlowBuilder.measured("POST /checkout", "stepup", 50, hot, trace);

        assertEquals(true, f.get("measured"));
        assertEquals("Level 50 users, measured", f.get("label"));
        assertEquals(0.1, f.get("sampleRatio"));
        assertEquals(109.7, f.get("requestsPerSecond"), "3290 requests in 30 s");
        assertEquals(List.of("page", TestMap.SERVICE, TestMap.REPO, TestMap.POOL, TestMap.POSTGRES, "unmapped"),
                ((List<?>) f.get("nodes")).stream().map(n -> ((Map<?, ?>) n).get("id")).toList(), "1% of the time is not on the map");
        // the controller was not traced: the page calls the service; the repository reaches the database through the pool
        assertEquals(List.of("page -> " + TestMap.SERVICE + " x1.0", TestMap.SERVICE + " -> " + TestMap.REPO + " x50.0",
                TestMap.REPO + " -> " + TestMap.POOL + " x50.0", TestMap.POOL + " -> " + TestMap.POSTGRES + " x53.0"), edges(f),
                "no edge to time not on the map: no caller or rate is measured for it");
        assertEquals(List.of(TestMap.POOL + " -> " + TestMap.POSTGRES), ((List<?>) f.get("edges")).stream().map(o -> (Map<?, ?>) o)
                .filter(e -> Boolean.TRUE.equals(e.get("heaviest"))).map(e -> e.get("from") + " -> " + e.get("to")).toList(),
                "the one edge with the most calls per request");
        Map<?, ?> repo = nodeOf(f, TestMap.REPO);
        assertEquals("CartItemRepository.findById", repo.get("name"));
        assertEquals("shop.CartItemRepository.findById", repo.get("full"));
        assertEquals(1.4, repo.get("msPerCall"), "70 ms per request over 50 calls");
        Map<?, ?> pool = nodeOf(f, TestMap.POOL);
        assertEquals(0.8, pool.get("waitShare"));
        assertEquals("bad", pool.get("band"));
        Map<?, ?> db = nodeOf(f, TestMap.POSTGRES);
        assertEquals("Postgres", db.get("name"));
        assertEquals(53.0, db.get("callsPerRequest"));
        assertEquals("warn", db.get("band"), "18% of the time");
        assertEquals("neutral", nodeOf(f, TestMap.SERVICE).get("band"));
        assertEquals(List.of(0, 1, 2, 3, 4, 4), ((List<?>) f.get("nodes")).stream().map(n -> ((Map<?, ?>) n).get("col")).toList(),
                "left to right by call order");
        int scale = (int) f.get("dotScale");
        double load = 0;
        for (Object o : (List<?>) f.get("edges")) {
            Map<?, ?> e = (Map<?, ?>) o;
            load += ((Number) e.get("rate")).doubleValue() * ((Number) e.get("travelSeconds")).doubleValue();
        }
        assertTrue(load / scale <= 400 && (scale == 1 || load / (scale - 1) > 400), "the smallest scale under 400 dots: " + scale);
        assertEquals(400, f.get("maxDots"));
        assertEquals(12, f.get("maxNodes"));
    }

    @Test
    void beforeTheFirstLevelThePathFromTheMapAlone() throws Exception {
        Path graph = TestMap.write(tmp.resolve("map.rl"));
        Map<String, Object> f = FlowBuilder.fromMap("POST /checkout", "stepup", GraphQueries.ask(graph, "trace", List.of("POST", "/checkout")));
        assertEquals(false, f.get("measured"));
        assertEquals("waiting for the first level", f.get("label"));
        assertEquals(List.of("page", TestMap.CONTROLLER, TestMap.SERVICE, TestMap.REPO, TestMap.POSTGRES),
                ((List<?>) f.get("nodes")).stream().map(n -> ((Map<?, ?>) n).get("id")).toList());
        assertEquals(List.of("page -> " + TestMap.CONTROLLER, TestMap.CONTROLLER + " -> " + TestMap.SERVICE,
                TestMap.SERVICE + " -> " + TestMap.REPO, TestMap.REPO + " -> " + TestMap.POSTGRES), edges(f));
        for (Object o : (List<?>) f.get("nodes")) {
            Map<?, ?> n = (Map<?, ?>) o;
            assertNull(n.get("share"), "no numbers before a level");
            assertNull(n.get("band"));
        }
        assertNull(f.get("dotScale"), "no dots");
    }

    static Map<String, Object> method(String name, double share, double calls) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("label", "Method");
        m.put("key", "Method:app.S." + name + "()");
        m.put("class", "app.S");
        m.put("name", name);
        m.put("callsPerRequest", calls);
        m.put("totalMsPerRequest", 10.0 * calls);
        m.put("selfMsPerRequest", 1.0);
        m.put("selfShare", share);
        m.put("uses", List.of());
        return m;
    }

    @Test
    void manyStepsAreCappedAndTheRestGrouped() {
        List<Object> hs = new ArrayList<>();
        for (int i = 0; i < 15; i++) hs.add(method("m" + (char) ('a' + i), 0.01 * (i + 1), 1));
        Map<String, Object> run = new LinkedHashMap<>(Map.of("id", "r-users-010", "requests", 300, "durationSeconds", 30.0,
                "sampleRatio", 0.02, "unmatchedByKind", Map.of("CLIENT", 0.12, "INTERNAL", 0.03)));
        Map<String, Object> hot = Map.of("run", run, "hotspots", hs, "endpointSelf", Map.of("selfShare", 0.01));
        Map<String, Object> f = FlowBuilder.measured("GET /a", "stepup", 10, hot, Map.of());
        List<?> nodes = (List<?>) f.get("nodes");
        assertEquals(12, nodes.size());
        Map<?, ?> other = nodeOf(f, "other");
        assertEquals("other steps", other.get("name"));
        assertEquals("7 more steps", other.get("full"));
        assertEquals(0.28, other.get("share"), "the 7 smallest shares summed: 1% to 7%");
        assertEquals(0.12, nodeOf(f, "outside").get("share"));
        assertEquals("warn", nodeOf(f, "outside").get("band"));
        assertEquals(0.03, nodeOf(f, "unmapped").get("share"));
        assertFalse(edges(f).isEmpty());
        assertTrue(nodeOf(f, "Method:app.S.mo()") != null && nodeOf(f, "Method:app.S.ma()") == null, "the largest shares stay");
    }

    @Test
    void bandsAndTravelTimes() {
        assertEquals("neutral", FlowBuilder.band(0.099));
        assertEquals("warn", FlowBuilder.band(0.10));
        assertEquals("warn", FlowBuilder.band(0.40));
        assertEquals("bad", FlowBuilder.band(0.41));
        assertEquals(0.6, FlowBuilder.travelSeconds(0));
        assertEquals(3.0, FlowBuilder.travelSeconds(1_000_000));
        assertTrue(FlowBuilder.travelSeconds(700) > FlowBuilder.travelSeconds(2), "longer calls move slower");
    }
}
