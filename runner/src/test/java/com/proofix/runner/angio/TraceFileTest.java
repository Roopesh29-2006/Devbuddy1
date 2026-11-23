package com.proofix.runner.angio;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * sample-traces.jsonl: checkout A (11 DB calls, split over two lines, one of them in the
 * logging-otlp shape), checkout B (12 DB calls via db.system.name, plus an HTTP CLIENT span that
 * is not a DB call), a checkout from before the run (5), GET /products (3) and one broken line.
 */
class TraceFileTest {

    static final Path SAMPLE = Path.of("src/test/resources/angio/sample-traces.jsonl");
    static final long T0 = 1795446000000000000L;

    @TempDir
    Path tmp;

    @Test
    void countsDbCallsPerCheckoutInTheWindow() throws Exception {
        TraceFile.Measure m = TraceFile.measure(SAMPLE, "POST", "/checkout", T0);
        assertEquals(2, m.tracedRequests());
        assertEquals(11.5, m.dbCallsAvg());
        assertEquals(11, m.dbCallsMin());
        assertEquals(12, m.dbCallsMax());
        assertEquals(1, m.badLines());
        assertEquals(50_000_000, m.serverLatency().avgNanos());
        assertEquals(60_000_000, m.serverLatency().maxNanos());
    }

    @Test
    void theWindowStartDecides() throws Exception {
        TraceFile.Measure all = TraceFile.measure(SAMPLE, "post", "/checkout", 0);
        assertEquals(3, all.tracedRequests());
        assertEquals(5, all.dbCallsMin());
    }

    @Test
    void otherEndpointsAreSeparate() throws Exception {
        TraceFile.Measure m = TraceFile.measure(SAMPLE, "GET", "/products", T0);
        assertEquals(1, m.tracedRequests());
        assertEquals(3.0, m.dbCallsAvg());
        assertEquals(0, TraceFile.measure(SAMPLE, "GET", "/checkout", T0).tracedRequests());
    }

    @Test
    void emptyFileMeasuresNothing() throws Exception {
        Path f = Files.writeString(tmp.resolve("t.jsonl"), "");
        TraceFile.Measure m = TraceFile.measure(f, "POST", "/checkout", 0);
        assertEquals(0, m.tracedRequests());
        assertEquals(0.0, m.dbCallsAvg());
        assertEquals(0, m.dbCallsMin());
    }

    @Test
    void missingFileIsAnError() {
        assertThrows(AngioException.class, () -> TraceFile.measure(tmp.resolve("none.jsonl"), "POST", "/x", 0));
    }

    @Test
    void routeFallsBackToUrlPath() throws Exception {
        String line = "{\"resourceSpans\":[{\"scopeSpans\":[{\"spans\":[{\"traceId\":\"t1\",\"kind\":\"SPAN_KIND_SERVER\","
                + "\"startTimeUnixNano\":\"10\",\"endTimeUnixNano\":\"30\",\"attributes\":["
                + "{\"key\":\"http.method\",\"value\":{\"stringValue\":\"POST\"}},"
                + "{\"key\":\"http.target\",\"value\":{\"stringValue\":\"/checkout\"}}]},"
                + "{\"traceId\":\"t1\",\"kind\":3,\"attributes\":[{\"key\":\"db.system\",\"value\":{\"stringValue\":\"h2\"}}]}]}]}]}\n";
        Path f = Files.writeString(tmp.resolve("t.jsonl"), line);
        TraceFile.Measure m = TraceFile.measure(f, "POST", "/checkout", 0);
        assertEquals(1, m.tracedRequests());
        assertEquals(1.0, m.dbCallsAvg());
        assertEquals(20, m.serverLatency().avgNanos());
    }
}
