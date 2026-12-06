package com.proofix.agent.tools;

import com.proofix.agent.TestMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The four read-only tools against a small map written with the runner's GraphStore/RunStore. */
class ReadToolsTest {

    @TempDir
    Path tmp;

    private Path graph;
    private Map<String, AgentTool> tools;

    @BeforeEach
    void setUp() throws Exception {
        graph = TestMap.writeWithRun(tmp.resolve("map.rl"));
        tools = new java.util.LinkedHashMap<>();
        for (AgentTool t : ReadTools.all(graph)) tools.put(t.name(), t);
    }

    private Map<String, Object> call(String tool, Map<String, Object> args) {
        return tools.get(tool).invoke(args);
    }

    @Test
    void listPages() {
        assertEquals(Map.of(
                "pages", List.of(
                        Map.of("page", "GET /cart", "id", TestMap.CART, "handledBy", "CartController.view"),
                        Map.of("page", "POST /checkout", "id", TestMap.CHECKOUT, "handledBy", "CheckoutController.checkout")),
                "mapComplete", true), call("list_pages", Map.of()));
    }

    @Test
    void describePage() {
        Map<String, Object> d = call("describe_page", Map.of("page", "post /checkout"));
        assertEquals("POST /checkout", d.get("page"));
        assertEquals(TestMap.CHECKOUT, d.get("id"));
        assertEquals(List.of(
                Map.of("id", TestMap.CONTROLLER, "name", "CheckoutController.checkout", "certainty", "CERTAIN", "callsFromPage", 1),
                Map.of("id", TestMap.SERVICE, "name", "CheckoutService.checkout", "certainty", "CERTAIN", "callsFromPage", 2),
                Map.of("id", TestMap.REPO, "name", "CartItemRepository.findById", "certainty", "CERTAIN", "callsFromPage", 3)),
                d.get("steps"));
        assertEquals(List.of(Map.of("id", TestMap.POSTGRES, "name", "Postgres", "certainty", "CERTAIN")), d.get("databases"));
        assertEquals(List.of(Map.of("id", TestMap.POOL, "name", "database connection pool", "maxSize", 10L,
                "maxSizeSource", "default", "serves", List.of("Postgres"))), d.get("pools"));
        assertEquals(List.of(Map.of("id", TestMap.SETTING, "name", "PAYMENT_URL", "certainty", "CERTAIN")), d.get("settings"));
        assertEquals(List.of(), d.get("outsideServices"));
        assertEquals(true, d.get("mapComplete"));
    }

    @Test
    void aPageWithoutDatabasesHasNoPool() {
        Map<String, Object> d = call("describe_page", Map.of("page", "GET /cart"));
        assertEquals(List.of(), d.get("databases"));
        assertEquals(List.of(), d.get("pools"));
    }

    @Test
    void unknownOrMalformedPagesAreErrorsNotGuesses() {
        assertEquals(Map.of("error", "page POST /nope is not on the code map (see list_pages)"),
                call("describe_page", Map.of("page", "POST /nope")));
        assertEquals(Map.of("error", "a page looks like \"POST /accounts\" (see list_pages)"),
                call("describe_page", Map.of("page", "checkout")));
        assertEquals(Map.of("error", "page is required"), call("describe_page", Map.of()));
    }

    @Test
    void listRuns() {
        Map<String, Object> run = new java.util.LinkedHashMap<>();
        run.put("runId", TestMap.RUN);
        run.put("page", "POST /checkout");
        run.put("kind", "single test");
        run.put("startedAt", "2026-11-25T10:15:00Z");
        run.put("users", 50L);
        run.put("avgMs", 420.0);
        run.put("p95Ms", 499.0);
        run.put("rateLimited", 812L);
        run.put("tracedRequests", 329L);
        run.put("session", TestMap.RUN);
        run.put("date", "2026-11-25 10:15 (UTC)");
        run.put("fromThisChat", false);
        Map<String, Object> history = Map.of("runs", List.of(run), "historyNote", ReadTools.HISTORY_NOTE);
        assertEquals(history, call("list_runs", Map.of()));
        assertEquals(history, call("list_runs", Map.of("page", "POST /checkout")));
        assertEquals(Map.of("runs", List.of(), "note", "no saved runs for GET /cart yet"), call("list_runs", Map.of("page", "GET /cart")));
    }

    @Test
    void runHotspots() {
        Map<String, Object> h = call("run_hotspots", Map.of("runId", TestMap.RUN));
        assertEquals(TestMap.RUN, h.get("runId"));
        assertEquals("POST /checkout", h.get("page"));
        assertEquals(50L, h.get("users"));
        assertEquals(420.0, h.get("avgMs"));
        assertEquals(0L, h.get("errors"));
        assertEquals(812L, h.get("rateLimited"));
        assertEquals(0.01, h.get("unexplainedShare"));
        assertEquals(Map.of("id", TestMap.CHECKOUT, "selfMsPerRequest", 2.8, "selfShare", 0.007), h.get("pageOwnTime"));
        List<?> hot = (List<?>) h.get("hotspots");
        assertEquals(Map.of("id", TestMap.POOL, "type", "pool", "name", "waiting for a database connection",
                "callsPerRequest", 1.0, "totalMsPerRequest", 333.0, "selfMsPerRequest", 333.0, "selfShare", 0.8), hot.get(0));
        assertEquals(Map.of("id", TestMap.POSTGRES, "type", "database", "name", "Postgres", "callsPerRequest", 53.0,
                "selfMsPerRequest", 77.0, "selfShare", 0.18), hot.get(1));
        List<Object> names = new ArrayList<>();
        for (Object o : hot) names.add(((Map<?, ?>) o).get("name"));
        assertEquals(List.of("waiting for a database connection", "Postgres", "CartItemRepository.findById", "CheckoutService.checkout"), names);
        Map<?, ?> wait = (Map<?, ?>) h.get("poolWait");
        assertEquals(0.8, wait.get("selfShare"));
        assertEquals(10L, wait.get("poolMaxSizeOnMap"));
        assertEquals(List.of("Postgres"), h.get("observedDatabases"));
        assertNull(h.get("poolSize"));
    }

    @Test
    void anUnknownRunIsAnError() {
        assertEquals(Map.of("error", "no saved run 20990101-000000-000000 (see list_runs)"),
                call("run_hotspots", Map.of("runId", "20990101-000000-000000")));
    }

    @Test
    void readToolsNeverWriteTheMap() throws Exception {
        byte[] before = Files.readAllBytes(graph);
        call("list_pages", Map.of());
        call("describe_page", Map.of("page", "POST /checkout"));
        call("list_runs", Map.of());
        call("run_hotspots", Map.of("runId", TestMap.RUN));
        assertArrayEquals(before, Files.readAllBytes(graph));
    }

    @Test
    void theObserverSeesEveryCallAndResult() {
        List<String> seen = new ArrayList<>();
        AgentTool t = tools.get("list_runs");
        t.observer(new ToolObserver() {
            @Override
            public void called(String tool, Map<String, Object> args) {
                seen.add("call " + tool + " " + args);
            }

            @Override
            public void returned(String tool, Map<String, Object> result) {
                seen.add("result " + tool + " " + ((List<?>) result.get("runs")).size());
            }
        });
        t.invoke(Map.of("page", "POST /checkout"));
        assertEquals(List.of("call list_runs {page=POST /checkout}", "result list_runs 1"), seen);
    }

    @Test
    void aMissingMapIsAnErrorForTheModel() {
        AgentTool t = ReadTools.all(tmp.resolve("missing.rl")).get(0);
        Map<String, Object> r = t.invoke(Map.of());
        assertTrue(((String) r.get("error")).startsWith("the code map could not be read"), r.toString());
        assertTrue(!r.toString().contains(tmp.toString()), "no path in the message");
    }
}
