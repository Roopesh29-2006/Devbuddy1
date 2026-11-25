package com.proofix.runner.angio;

import com.proofix.runner.angio.SpanMatcher.Span;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RunMetricsTest {

    @TempDir
    Path tmp;

    static final SpanMatcher.Catalog CATALOG = SpanMatcherTest.CATALOG;
    static final String SERVICE = "Method:shop.CheckoutService.checkout(long)";
    static final String REPO = "Method:shop.CartItemRepository.findById(..)";
    static final String PG = "Datastore:POSTGRESQL";

    static Span root(String trace, long start, long end) {
        return new Span(trace, trace + "-r", null, 2, start, end, "POST", "/checkout", null, null, null, null, null);
    }

    static Span method(String trace, String id, String parent, long start, long end, String cls, String name) {
        return new Span(trace, id, parent, 1, start, end, null, null, null, cls, name, null, null);
    }

    static Span db(String trace, String id, String parent, long start, long end, String system) {
        return new Span(trace, id, parent, 3, start, end, null, null, null, null, null, null, system);
    }

    static double sumOfShares(RunMetrics.Result r) {
        double s = r.share(r.endpointSelfNanos()) + r.share(r.unmatchedSelfNanos());
        for (RunMetrics.NodeStat n : r.nodes().values()) s += r.share(n.selfNanos());
        return s;
    }

    @Test
    void selfAndTotalTimeOnNestedSpans() {
        // root 0..100; service 10..90; repo 20..50 with db 25..45; unknown internal 60..70
        List<Span> spans = List.of(root("t", 0, 100),
                method("t", "svc", "t-r", 10, 90, "shop.CheckoutService", "checkout"),
                method("t", "repo", "svc", 20, 50, "shop.CartItemRepository", "findById"),
                db("t", "db", "repo", 25, 45, "postgresql"),
                method("t", "x", "svc", 60, 70, "shop.Unknown", "run"));
        RunMetrics.Result r = RunMetrics.compute(spans, CATALOG, 0);
        assertEquals(1, r.tracedRequests());
        assertEquals(100, r.serverNanos());
        assertEquals(20, r.endpointSelfNanos());
        RunMetrics.NodeStat svc = r.nodes().get(SERVICE);
        assertEquals(80, svc.totalNanos());
        assertEquals(40, svc.selfNanos(), "80 minus repo 30 minus unknown 10");
        assertEquals(30, r.nodes().get(REPO).totalNanos());
        assertEquals(10, r.nodes().get(REPO).selfNanos());
        assertEquals(20, r.nodes().get(PG).selfNanos());
        assertEquals(SpanMatcher.Target.DATASTORE, r.nodes().get(PG).target());
        assertEquals(10L, r.unmatchedSelfNanosByKind().get("INTERNAL"));
        assertEquals(1L, r.unmatchedSpansByKind().get("INTERNAL"));
        assertEquals(1.0, sumOfShares(r), 1e-9);
    }

    @Test
    void theNPlusOneFixtureSharesSumToAboutHundredPercent() {
        List<Span> spans = new ArrayList<>();
        for (int t = 0; t < 20; t++) {
            String tr = "t" + t;
            long base = t * 10_000L;
            spans.add(root(tr, base, base + 6_000));
            spans.add(method(tr, tr + "s", tr + "-r", base + 100, base + 5_900, "shop.CheckoutService", "checkout"));
            for (int i = 0; i < 50; i++) {
                long a = base + 200 + i * 110;
                spans.add(method(tr, tr + "f" + i, tr + "s", a, a + 100, "shop.CartItemRepository", "findById"));
                spans.add(db(tr, tr + "d" + i, tr + "f" + i, a + 10, a + 90, i % 10 == 0 ? "cassandra" : "postgresql"));
            }
        }
        RunMetrics.Result r = RunMetrics.compute(spans, CATALOG, 0);
        assertEquals(20, r.tracedRequests());
        assertEquals(1000, r.nodes().get(REPO).spans());
        assertEquals(50.0, (double) r.nodes().get(REPO).spans() / r.tracedRequests());
        assertEquals(900, r.nodes().get(PG).spans());
        assertEquals(100L, r.unmatchedSpansByKind().get("CLIENT"), "unknown db system, by kind");
        assertEquals(1.0, sumOfShares(r), 0.005);
        assertTrue(r.share(r.nodes().get(PG).selfNanos()) > r.share(r.nodes().get(SERVICE).selfNanos()));
    }

    @Test
    void overlappingChildrenNeverMakeSelfNegative() {
        Span parent = method("t", "p", null, 0, 100, "a.B", "c");
        List<Span> kids = List.of(db("t", "1", "p", 10, 60, "h2"), db("t", "2", "p", 40, 90, "h2"), db("t", "3", "p", 80, 150, "h2"));
        assertEquals(10, RunMetrics.selfNanos(parent, kids), "union 10..100 clipped to the parent");
        assertEquals(0, RunMetrics.selfNanos(parent, List.of(db("t", "1", "p", -50, 500, "h2"))));
        assertEquals(100, RunMetrics.selfNanos(parent, List.of(db("t", "1", "p", 200, 300, "h2"))), "outside the parent");
    }

    @Test
    void orphansAndForeignTracesAndOldRootsAreHandled() {
        List<Span> spans = List.of(root("t", 1_000, 1_100),
                db("t", "lost", "no-such-parent", 1_010, 1_020, "postgresql"),
                root("old", 500, 600), // before the window
                db("old", "d", "old-r", 510, 520, "postgresql"),
                db("other", "d", "x", 1_010, 1_020, "postgresql")); // a trace without the endpoint
        RunMetrics.Result r = RunMetrics.compute(spans, CATALOG, 1_000);
        assertEquals(1, r.tracedRequests());
        assertEquals(1, r.orphanSpans());
        assertEquals(10L, r.unmatchedSelfNanosByKind().get("CLIENT"), "the orphan counts as unmatched");
        assertTrue(r.nodes().isEmpty());
        assertEquals(100, r.endpointSelfNanos());
    }

    @Test
    void readsATraceFileInTwoPasses() throws Exception {
        String srv = "{\"traceId\":\"a1\",\"spanId\":\"r\",\"kind\":2,\"startTimeUnixNano\":\"1000\",\"endTimeUnixNano\":\"2000\","
                + "\"attributes\":[{\"key\":\"http.request.method\",\"value\":{\"stringValue\":\"POST\"}},"
                + "{\"key\":\"http.route\",\"value\":{\"stringValue\":\"/checkout\"}}]}";
        String d = "{\"traceId\":\"a1\",\"spanId\":\"d\",\"parentSpanId\":\"r\",\"kind\":3,\"startTimeUnixNano\":\"1100\","
                + "\"endTimeUnixNano\":\"1900\",\"attributes\":[{\"key\":\"db.system\",\"value\":{\"stringValue\":\"h2\"}}]}";
        Path f = tmp.resolve("traces.jsonl");
        // the child comes on an earlier line than its root, as the batch exporter may write
        Files.writeString(f, "{\"resourceSpans\":[{\"scopeSpans\":[{\"spans\":[" + d + "]}]}]}\nnot json\n"
                + "{\"resourceSpans\":[{\"scopeSpans\":[{\"spans\":[" + srv + "]}]}]}\n");
        RunMetrics.Result r = RunMetrics.measure(f, CATALOG, 0);
        assertEquals(1, r.tracedRequests());
        assertEquals(1, r.badLines());
        assertEquals(800, r.nodes().get("Datastore:H2").selfNanos());
        assertEquals(200, r.endpointSelfNanos());
    }
}
